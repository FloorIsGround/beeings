#!/usr/bin/env bash
# Beeings load-test driver: runs the scenario matrix against a headless dedicated server
# and collects results + JFR profiles into an output cohort directory.
#
# Usage:
#   [LOADER=fabric|neoforge|forge] ./loadtest/run-all.sh [options] [quick | compare | only <scenario> ...]
#
# Modes:
#   quick   = fast 200-bee smoke (base/stub/12m; default warmup=100, window=200 -> build/loadtest/quick/<loader>)
#   compare = cross-loader set: 200 and 1000 bees, mod off / stub / 12m (default warmup=400, window=1200)
#   only    = rerun just the named scenarios from the full matrix
#   (none)  = full scenario matrix
#
# Options:
#   --loader <name>     fabric | neoforge | forge (or LOADER env var; default fabric)
#   --out-dir <path>    write results to an explicit directory (or RESULTS_DIR env var)
#   --cohort <tag>      write results to loadtest/results/<loader>-<tag>
#   --resume            skip scenarios whose <name>.json already exists with reason=="done"
#   --interleave        rotate condition order (base/stub/12m) across repeats in compare mode
#   --fast              use shorter compare/full preset (warmup=150, window=300)
#   --warmup <ticks>    override warmup ticks explicitly
#   --window <ticks>    override measurement window ticks explicitly
#   --repeats <n>       repeat count in compare mode (or REPEATS env var; default 1)
#   --bees "<list>"     space-separated bee counts in compare mode (or COMPARE_BEES; default "200 1000")
#   --gradle            force per-scenario ./gradlew launch instead of direct prepared JVM launcher
#   -h, --help          show this help
#
# Integrity guarantees:
#   - Each scenario gets an isolated run directory (run/loadtest/<loader>/<name>).
#   - Failures (non-zero exit, missing results.json, or reason != "done") are never swallowed;
#     the script exits non-zero if any scenario fails.
#   - Stale JSON files are never silently reused unless --resume is passed explicitly.
#   - Stdin is redirected from /dev/null so background/CI runs never stall on SIGTTIN.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Gradle itself must run on Java 25+ (Stonecutter); the toolchain still compiles the mod for Java 21.
export JAVA_HOME="${JAVA_HOME:-$HOME/.jdks/jdk-25.0.5.1+2}"

LOADER="${LOADER:-fabric}"
OUT_DIR="${RESULTS_DIR:-}"
COHORT=""
RESUME=0
INTERLEAVE=0
FAST=0
USE_GRADLE=0
WARMUP_OVERRIDE=""
WINDOW_OVERRIDE=""
REPEATS="${REPEATS:-1}"
COMPARE_BEES="${COMPARE_BEES:-200 1000}"

MODE=""
ONLY_LIST=()

usage() {
  sed -n '2,35p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --loader)      LOADER="$2"; shift 2 ;;
    --out-dir)     OUT_DIR="$2"; shift 2 ;;
    --cohort)      COHORT="$2"; shift 2 ;;
    --resume)      RESUME=1; shift ;;
    --interleave)  INTERLEAVE=1; shift ;;
    --fast)        FAST=1; shift ;;
    --warmup)      WARMUP_OVERRIDE="$2"; shift 2 ;;
    --window)      WINDOW_OVERRIDE="$2"; shift 2 ;;
    --repeats)     REPEATS="$2"; shift 2 ;;
    --bees)        COMPARE_BEES="$2"; shift 2 ;;
    --gradle)      USE_GRADLE=1; shift ;;
    -h|--help)     usage; exit 0 ;;
    quick|compare) MODE="$1"; shift ;;
    only)
      MODE="only"
      shift
      while [ $# -gt 0 ] && [[ "$1" != --* ]]; do
        ONLY_LIST+=("$1")
        shift
      done
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

ONLY=""
if [ "$MODE" = "only" ]; then
  if [ "${#ONLY_LIST[@]}" -eq 0 ]; then
    echo "Error: 'only' requires at least one scenario name" >&2
    exit 2
  fi
  ONLY=" ${ONLY_LIST[*]} "
fi

if [ -n "$OUT_DIR" ]; then
  RESULTS="$OUT_DIR"
elif [ -n "$COHORT" ]; then
  RESULTS="$ROOT/loadtest/results/$LOADER-$COHORT"
elif [ "$MODE" = "quick" ]; then
  # Keep quick smoke outputs isolated from tracked 60 s results in loadtest/results/<loader>/.
  RESULTS="$ROOT/build/loadtest/quick/$LOADER"
else
  RESULTS="$ROOT/loadtest/results/$LOADER"
fi

mkdir -p "$RESULTS"
if [ "$MODE" = "quick" ] && [ "$RESUME" -eq 0 ]; then
  rm -f "$RESULTS"/*.json "$RESULTS"/*.runlog "$RESULTS"/*.jfr
fi

GIT_COMMIT="$(git -C "$ROOT" rev-parse --short=12 HEAD 2>/dev/null || echo unknown)"
if [ "$GIT_COMMIT" != "unknown" ] && [ -n "$(git -C "$ROOT" status --porcelain 2>/dev/null || true)" ]; then
  GIT_COMMIT="${GIT_COMMIT}-dirty"
fi

DEFAULT_WINDOW=1200
DEFAULT_WARMUP=400
if [ "$FAST" -eq 1 ]; then
  DEFAULT_WINDOW=300
  DEFAULT_WARMUP=150
fi

# Build once and prepare a direct JVM launcher (when supported by the loader) so multi-scenario
# runs avoid paying 12-subproject Gradle configuration on every scenario.
LAUNCHER="$ROOT/versions/1.21.11-$LOADER/build/loadtest/launch.sh"
if [ "$USE_GRADLE" -eq 0 ]; then
  echo "Preparing :1.21.11-$LOADER load-test launcher..."
  if ! "$ROOT/gradlew" ":1.21.11-$LOADER:prepareLoadtestLaunch" --console=plain </dev/null > "$RESULTS/_prepare.runlog" 2>&1; then
    echo "FAIL prepareLoadtestLaunch (see $RESULTS/_prepare.runlog)" >&2
    exit 1
  fi
fi

is_completed_json() {
  local json_file="$1"
  [ -f "$json_file" ] || return 1
  python3 - "$json_file" <<'PY'
import json, sys
try:
    data = json.load(open(sys.argv[1]))
    ok = data.get("reason") == "done" and (data.get("mspt") or {}).get("samples", 0) > 0
    sys.exit(0 if ok else 1)
except Exception:
    sys.exit(1)
PY
}

FAILED_SCENARIOS=()
RAN_SCENARIOS=0

# name | beeings args | model | enabled | window | warmup
run_scenario() {
  local name="$1" args="$2" model="$3" enabled="$4"
  local window="${5:-$DEFAULT_WINDOW}" warmup="${6:-$DEFAULT_WARMUP}"
  [ -n "$WINDOW_OVERRIDE" ] && window="$WINDOW_OVERRIDE"
  [ -n "$WARMUP_OVERRIDE" ] && warmup="$WARMUP_OVERRIDE"
  if [ -n "$ONLY" ] && [[ "$ONLY" != *" $name "* ]]; then return 0; fi

  if [ "$RESUME" -eq 1 ] && is_completed_json "$RESULTS/$name.json"; then
    echo "SKIP $name (--resume; completed result exists at $RESULTS/$name.json)"
    return 0
  fi

  local scenario_run="$ROOT/run/loadtest/$LOADER/$name"
  echo
  echo "=================================================================="
  echo "=== scenario $name (loader=$LOADER, warmup=$warmup, window=$window)"
  echo "=== args=$args model=$model enabled=$enabled"
  echo "=================================================================="
  rm -rf "$scenario_run"
  mkdir -p "$scenario_run/config"
  cp "$ROOT/loadtest/template/server.properties" "$scenario_run/server.properties"
  cp "$ROOT/loadtest/template/eula.txt" "$scenario_run/eula.txt"
  cat > "$scenario_run/config/beeings.json" <<EOF
{
  "enabled": $enabled,
  "model": "$model",
  "maxQueuedJobs": 2,
  "radius": 16.0,
  "cooldownSeconds": 6.0
}
EOF
  local config_hash
  config_hash="$(sha256sum "$scenario_run/config/beeings.json" | awk '{print $1}')"
  local full_args="$args,window=$window,warmup=$warmup"
  RAN_SCENARIOS=$((RAN_SCENARIOS + 1))

  local rc=0
  if [ "$USE_GRADLE" -eq 0 ] && [ -x "$LAUNCHER" ]; then
    timeout 600 "$LAUNCHER" "$scenario_run" \
      "-Dbeeings.loadtest.name=$name" \
      "-Dbeeings.loadtest.args=$full_args" \
      "-Dbeeings.loadtest.loader=$LOADER" \
      "-Dbeeings.loadtest.mcVersion=1.21.11" \
      "-Dbeeings.loadtest.gitCommit=$GIT_COMMIT" \
      "-Dbeeings.loadtest.configHash=$config_hash" \
      "-Dbeeings.scout=" \
      </dev/null > "$RESULTS/$name.runlog" 2>&1 || rc=$?
  else
    timeout 600 "$ROOT/gradlew" ":1.21.11-$LOADER:runServerLoadTest" --offline \
      -Ploadtest.runDir="$scenario_run" \
      -Ploadtest.name="$name" \
      -Ploadtest.args="$full_args" \
      -Ploadtest.gitCommit="$GIT_COMMIT" \
      -Ploadtest.configHash="$config_hash" \
      --console=plain </dev/null > "$RESULTS/$name.runlog" 2>&1 || rc=$?
  fi

  if [ "$rc" -eq 0 ] && [ -f "$scenario_run/results.json" ]; then
    cp "$scenario_run/results.json" "$RESULTS/$name.json"
    [ -f "$scenario_run/loadtest.jfr" ] && cp "$scenario_run/loadtest.jfr" "$RESULTS/$name.jfr"
    if is_completed_json "$RESULTS/$name.json"; then
      echo "OK  $name -> $RESULTS/$name.json"
    else
      echo "FAIL $name: results.json did not complete cleanly (see $RESULTS/$name.json and $RESULTS/$name.runlog)" >&2
      FAILED_SCENARIOS+=("$name")
    fi
  elif [ "$rc" -eq 0 ]; then
    echo "FAIL $name: server exited 0 without results.json (see $RESULTS/$name.runlog)" >&2
    FAILED_SCENARIOS+=("$name")
  else
    echo "FAIL $name: run failed or timed out with exit code $rc (see $RESULTS/$name.runlog)" >&2
    FAILED_SCENARIOS+=("$name")
  fi
}

finish_suite() {
  if [ -n "$(find "$RESULTS" -maxdepth 1 -name '*.json' -print -quit 2>/dev/null)" ]; then
    python3 "$ROOT/loadtest/aggregate.py" --results-dir "$RESULTS" || true
  fi
  if [ "${#FAILED_SCENARIOS[@]}" -gt 0 ]; then
    echo >&2
    echo "LOADTEST FAILED (${#FAILED_SCENARIOS[@]} failed scenario(s)): ${FAILED_SCENARIOS[*]}" >&2
    exit 1
  fi
  exit 0
}

if [ "$MODE" = "quick" ]; then
  quick_window="${WINDOW_OVERRIDE:-200}"
  quick_warmup="${WARMUP_OVERRIDE:-100}"
  run_scenario dense200-base    "bees=200,layout=dense,players=2,model=stub"              stub false "$quick_window" "$quick_warmup"
  run_scenario dense200-stub-p2 "bees=200,layout=dense,players=2,model=stub,actions=0.25" stub true  "$quick_window" "$quick_warmup"
  run_scenario dense200-12m     "bees=200,layout=dense,players=2,model=12m"               12m  true  "$quick_window" "$quick_warmup"
  finish_suite
fi

if [ "$MODE" = "compare" ]; then
  for N in $COMPARE_BEES; do
    specs=(
      "base|bees=$N,layout=dense,players=2,model=stub|stub|false"
      "stub-p2|bees=$N,layout=dense,players=2,model=stub,actions=0.25|stub|true"
      "12m|bees=$N,layout=dense,players=2,model=12m|12m|true"
    )
    for R in $(seq 1 "$REPEATS"); do
      S=""; [ "$R" -gt 1 ] && S="-r$R"
      offset=0
      if [ "$INTERLEAVE" -eq 1 ]; then
        offset=$(((R - 1) % ${#specs[@]}))
      fi
      for idx in 0 1 2; do
        spec="${specs[$(((idx + offset) % ${#specs[@]}))]}"
        IFS='|' read -r kind sargs model enabled <<< "$spec"
        run_scenario "dense$N-$kind$S" "$sargs" "$model" "$enabled"
      done
    done
  done
  finish_suite
fi

# ---- main sweep: dense farm, 2 fake players, stub model (game-side cost) ----
for N in 0 50 200 500 1000; do
  run_scenario "dense$N-stub-p2" "bees=$N,layout=dense,players=2,model=stub,actions=0.25" stub true
  run_scenario "dense$N-base" "bees=$N,layout=dense,players=2,model=stub" stub false
done

# ---- layout: spread meadow vs the dense farm ----
for N in 200 1000; do
  run_scenario "spread$N-stub-p2" "bees=$N,layout=spread,players=2,model=stub,actions=0.25" stub true
  run_scenario "spread$N-base" "bees=$N,layout=spread,players=2,model=stub" stub false
done

# ---- no players nearby (spawn chunks keep bees loaded and ticking) ----
run_scenario dense200-stub-p0 "bees=200,layout=dense,players=0,model=stub,actions=0.25" stub true
run_scenario dense200-base-p0 "bees=200,layout=dense,players=0,model=stub" stub false

# ---- inference model cost: 1m / 12m vs stub (stub data above) ----
run_scenario dense200-1m "bees=200,layout=dense,players=2,model=1m" 1m true
run_scenario dense200-12m "bees=200,layout=dense,players=2,model=12m" 12m true
run_scenario dense1000-12m "bees=1000,layout=dense,players=2,model=12m" 12m true

# ---- one rain-start transition (event storm against the 12m queue) ----
# Roofless layout: the dense farm's glass roof keeps rain off the bees, so it never fires RAIN.
run_scenario spread200-12m-rain "bees=200,layout=spread,players=2,model=12m,rain=1" 12m true

# ---- repeats for variance on the key scenarios ----
run_scenario dense200-stub-p2-r2 "bees=200,layout=dense,players=2,model=stub,actions=0.25" stub true
run_scenario dense200-stub-p2-r3 "bees=200,layout=dense,players=2,model=stub,actions=0.25" stub true
run_scenario dense1000-stub-p2-r2 "bees=1000,layout=dense,players=2,model=stub,actions=0.25" stub true
run_scenario dense1000-stub-p2-r3 "bees=1000,layout=dense,players=2,model=stub,actions=0.25" stub true

# ---- JFR profiling runs (same scenarios, recording on) ----
run_scenario dense1000-stub-p2-prof "bees=1000,layout=dense,players=2,model=stub,actions=0.25,jfr=1" stub true
run_scenario dense200-12m-prof "bees=200,layout=dense,players=2,model=12m,jfr=1" 12m true
run_scenario dense1000-base-prof "bees=1000,layout=dense,players=2,model=stub,jfr=1" stub false

finish_suite
