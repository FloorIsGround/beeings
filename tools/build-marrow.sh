#!/usr/bin/env bash
# Builds, tests, fuses, and inspects the Blood/Marrow Beeings .clot package.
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
mkdir -p "$STAGING/assets/beeings/models"
cp "$MODELS_DIR/BeeLLM-2.0-12M-Mood.gguf" "$STAGING/assets/beeings/models/BeeLLM-2.0-12M-Mood.gguf"
cp "$MODELS_DIR/BeeLLM-2.0-1M-Mood.gguf" "$STAGING/assets/beeings/models/BeeLLM-2.0-1M-Mood.gguf"
cp "$MODELS_DIR/BeeLLM-LICENSE.txt" "$STAGING/assets/beeings/models/BeeLLM-LICENSE.txt"
cp "$MODELS_DIR/NOTICE.txt" "$STAGING/assets/beeings/models/NOTICE.txt"
cp "$ROOT_DIR/LICENSE" "$STAGING/assets/beeings/LICENSE_beeings"

OUT_DIR="$ROOT_DIR/build/release"
OUT_CLOT="$OUT_DIR/beeings-marrow-0.1.0+26.4.1.clot"
mkdir -p "$OUT_DIR"

"$MARROW_BIN" check "$ROOT_DIR/marrow"

TEST_ARGS=(test "$ROOT_DIR/marrow" --db "$STAGING/blood-db")
if [[ -n "${MARROW_SDK}" ]]; then
    TEST_ARGS+=(--sdk "$MARROW_SDK")
fi
"$MARROW_BIN" "${TEST_ARGS[@]}"

FUSE_ARGS=(fuse "$ROOT_DIR/marrow" -o "$OUT_CLOT" --mc 26.4.1 --compile --assets-dir "$STAGING")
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
