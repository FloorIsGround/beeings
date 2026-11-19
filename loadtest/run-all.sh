#!/usr/bin/env bash
# Beeings load-test driver: runs the whole scenario matrix against a headless dedicated
# server and collects results + JFR profiles into loadtest/results/.
#
# Usage: [LOADER=fabric|neoforge|forge] ./loadtest/run-all.sh [quick | compare | only <scenario> ...]
#   quick   = short warmup/window, only the 200-bee core scenarios (smoke the harness)
#   compare = the cross-loader set: 200 and 1000 bees, mod off / stub / 12m model.
#             COMPARE_BEES="200" limits bee counts; REPEATS=3 adds -r2, -r3 runs (existing results are kept).
#   only    = rerun just the named scenarios from the full matrix (keeps other results)
# LOADER picks the 1.21.11 target (default fabric); results go to loadtest/results/<loader>/.
#
# Each scenario:
#   - wipes run/loadtest and writes server.properties / eula / config/beeings.json
#   - ./gradlew :1.21.11-<loader>:runServerLoadTest with -Ploadtest.name / -Ploadtest.args
#   - the in-process harness (dev.beeings.loadtest) stops the server itself and
#     writes run/loadtest/results.json, copied to loadtest/results/<name>.json
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Gradle itself must run on Java 25+ (Stonecutter); the toolchain still compiles the mod for Java 21.
export JAVA_HOME="${JAVA_HOME:-$HOME/.jdks/jdk-25.0.5.1+2}"
RUN="$ROOT/run/loadtest"
LOADER="${LOADER:-fabric}"
RESULTS="$ROOT/loadtest/results/$LOADER"
QUICK="${1:-}"
ONLY=""
if [ "$QUICK" = "only" ]; then shift; ONLY=" $* "; QUICK=""; fi

mkdir -p "$RESULTS"

# name|beeings args|model|enabled|window|warmup
run_scenario() {
  local name="$1" args="$2" model="$3" enabled="$4" window="${5:-1200}" warmup="${6:-400}"
  if [ -n "$ONLY" ] && [[ "$ONLY" != *" $name "* ]]; then return; fi
  echo
  echo "=================================================================="
  echo "=== scenario $name"
  echo "=== args=$args model=$model enabled=$enabled"
  echo "=================================================================="
  rm -rf "$RUN"
  mkdir -p "$RUN/config"
  cp "$ROOT/loadtest/template/server.properties" "$RUN/server.properties"
  cp "$ROOT/loadtest/template/eula.txt" "$RUN/eula.txt"
  cat > "$RUN/config/beeings.json" <<EOF
{
  "enabled": $enabled,
  "model": "$model",
  "maxQueuedJobs": 2,
  "radius": 16.0,
  "cooldownSeconds": 6.0
}
EOF
  local full_args="$args,window=$window,warmup=$warmup"
  if timeout 600 "$ROOT/gradlew" ":1.21.11-$LOADER:runServerLoadTest" -Ploadtest.name="$name" \
      -Ploadtest.args="$full_args" --console=plain > "$RESULTS/$name.runlog" 2>&1; then
    if [ -f "$RUN/results.json" ]; then
      cp "$RUN/results.json" "$RESULTS/$name.json"
      [ -f "$RUN/loadtest.jfr" ] && cp "$RUN/loadtest.jfr" "$RESULTS/$name.jfr"
      echo "OK  $name -> loadtest/results/$LOADER/$name.json"
    else
      echo "FAIL $name: server exited without results (see loadtest/results/$LOADER/$name.runlog)"
    fi
  else
    echo "FAIL $name: gradle run failed or timed out (see loadtest/results/$LOADER/$name.runlog)"
  fi
}

if [ "$QUICK" = "quick" ]; then
  run_scenario dense200-stub-p2 "bees=200,layout=dense,players=2,model=stub,actions=0.25" stub true 400 200
  run_scenario dense200-base "bees=200,layout=dense,players=2,model=stub" stub false 400 200
  run_scenario dense200-12m "bees=200,layout=dense,players=2,model=12m" 12m true 400 200
  python3 "$ROOT/loadtest/aggregate.py" --results-dir "$RESULTS"
  exit 0
fi

if [ "$QUICK" = "compare" ]; then
  for N in ${COMPARE_BEES:-200 1000}; do
    for R in $(seq 1 "${REPEATS:-1}"); do
      S=""; [ "$R" -gt 1 ] && S="-r$R"
      for spec in "base|bees=$N,layout=dense,players=2,model=stub|stub|false" \
                  "stub-p2|bees=$N,layout=dense,players=2,model=stub,actions=0.25|stub|true" \
                  "12m|bees=$N,layout=dense,players=2,model=12m|12m|true"; do
        IFS='|' read -r kind sargs model enabled <<< "$spec"
        [ -f "$RESULTS/dense$N-$kind$S.json" ] && continue
        run_scenario "dense$N-$kind$S" "$sargs" "$model" "$enabled"
      done
    done
  done
  python3 "$ROOT/loadtest/aggregate.py" --results-dir "$RESULTS"
  exit 0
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

python3 "$ROOT/loadtest/aggregate.py" --results-dir "$RESULTS"
