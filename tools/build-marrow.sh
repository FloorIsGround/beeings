#!/usr/bin/env bash
# Builds, checks (strict-wiring + sandbox), tests (pure unit + golden parity), fuses, and inspects
# the Blood/Marrow Beeings .clot package.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MARROW_BIN="${MARROW_BIN:-marrow}"
BLOOD_BIN="${BLOOD_BIN:-blood}"
MARROW_SDK="${MARROW_SDK:-}"
BLOOD_CC="${BLOOD_CC:-clang-blood}"
export BLOOD_CC
export BEEINGS_REPO_ROOT="${BEEINGS_REPO_ROOT:-$ROOT_DIR}"
if [[ -n "${MARROW_SDK}" ]]; then
    export MARROW_SDK
fi

MOD_VERSION="$(sed -nE 's/^[[:space:]]*version:[[:space:]]*"([^"]+)".*/\1/p' "$ROOT_DIR/marrow/marrow.blood" | head -n1)"
MC_VERSION="$(sed -nE 's/^[[:space:]]*mc:[[:space:]]*\["([^"]+)".*/\1/p' "$ROOT_DIR/marrow/marrow.blood" | head -n1)"

STAGING="$(mktemp -d "${TMPDIR:-/tmp}/beeings-marrow-assets.XXXXXX")"
trap 'rm -rf "$STAGING"' EXIT

# Resolve BLOOD_BIN into PATH as `blood` for marrow's internal blood invocations.
BLOOD_RESOLVED="$(command -v -- "$BLOOD_BIN" || true)"
if [[ -z "$BLOOD_RESOLVED" && -x "$BLOOD_BIN" ]]; then
    BLOOD_RESOLVED="$BLOOD_BIN"
fi
if [[ -n "$BLOOD_RESOLVED" ]]; then
    BLOOD_DIR="$(cd "$(dirname -- "$BLOOD_RESOLVED")" && pwd)"
    BLOOD_ABS="$BLOOD_DIR/$(basename -- "$BLOOD_RESOLVED")"
    if [[ "$(basename -- "$BLOOD_ABS")" != "blood" ]]; then
        mkdir -p "$STAGING/bin"
        ln -sf "$BLOOD_ABS" "$STAGING/bin/blood"
        export PATH="$STAGING/bin:$PATH"
    else
        export PATH="$BLOOD_DIR:$PATH"
    fi
fi

MODELS_DIR="$ROOT_DIR/src/main/resources/beeings/models"
mkdir -p "$STAGING/assets/beeings/data"
cp "$MODELS_DIR/BeeLLM-2.0-12M-Mood.gguf" "$STAGING/assets/beeings/data/beellm-2.0-12m-mood.bin"
cp "$MODELS_DIR/BeeLLM-2.0-1M-Mood.gguf" "$STAGING/assets/beeings/data/beellm-2.0-1m-mood.bin"
cp "$MODELS_DIR/BeeLLM-LICENSE.txt" "$STAGING/assets/beeings/data/beellm-license.txt"
cp "$MODELS_DIR/NOTICE.txt" "$STAGING/assets/beeings/data/notice.txt"

OUT_DIR="$ROOT_DIR/build/release"
OUT_CLOT="$OUT_DIR/beeings-marrow-${MOD_VERSION}+${MC_VERSION}.clot"
mkdir -p "$OUT_DIR"

"$MARROW_BIN" check "$ROOT_DIR/marrow" --strict-wiring --sandbox --blood --db "$STAGING/check-db"

TEST_ARGS=(test "$ROOT_DIR/marrow" --db "$STAGING/blood-db")
if [[ -n "${MARROW_SDK}" ]]; then
    TEST_ARGS+=(--sdk "$MARROW_SDK")
fi
"$MARROW_BIN" "${TEST_ARGS[@]}"

# Run the sibling host-FS golden-parity + real-1M-model SimHost suite (`marrow-tests/`).
SDK_ROOT="${MARROW_SDK:-${XDG_DATA_HOME:-$HOME/.local/share}/marrow/sdk}"
if [[ -d "$ROOT_DIR/marrow-tests" && -d "$SDK_ROOT/packages" ]]; then
    WS="$STAGING/golden-ws"
    mkdir -p "$WS"
    cp -R "$SDK_ROOT/packages" "$WS/packages"
    cp -R "$ROOT_DIR/marrow" "$WS/beeings"
    sed -i 's|unloaded: \["marrow.blood"\]|unloaded: ["beeings/marrow.blood"]|' "$WS/beeings/package.blood"
    cp -R "$ROOT_DIR/marrow-tests" "$WS/beeings_golden_tests"
    python3 - "$SDK_ROOT/workspace.blood" "$WS/workspace.blood" <<'PY'
import pathlib, re, sys
src = pathlib.Path(sys.argv[1]).read_text()
members = [
    m for m in re.findall(r'"([^"]+)"', src)
    if m.startswith(("packages/core/", "packages/engine/", "packages/game/")) or m == "packages/sdk"
]
members += ["beeings", "beeings_golden_tests"]
lines = ["Workspace {", "    members: ["] + [f'        "{m}",' for m in members] + ["    ]", "}"]
pathlib.Path(sys.argv[2]).write_text("\n".join(lines) + "\n")
PY
    (cd "$WS" && blood test beeings_golden_tests --db "$STAGING/golden-db")
fi

FUSE_ARGS=(fuse "$ROOT_DIR/marrow" -o "$OUT_CLOT" --mc "$MC_VERSION" --compile --release --assets-dir "$STAGING")
if [[ -n "${MARROW_SDK}" ]]; then
    FUSE_ARGS+=(--sdk "$MARROW_SDK")
fi
"$MARROW_BIN" "${FUSE_ARGS[@]}"

"$MARROW_BIN" inspect "$OUT_CLOT"

if [[ -f "$OUT_CLOT" ]]; then
    echo "marrow artifact: $OUT_CLOT"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$OUT_CLOT"
    fi
fi
