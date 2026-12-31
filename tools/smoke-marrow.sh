#!/usr/bin/env bash
# Runs the Blood/Marrow port in a real, headless Minecraft 26.4.1 client and checks what the bees do.
#
# Needs a PrismLauncher installation with a Minecraft 26.4.1 instance. It is only read: the client runs in its own
# temporary game directory. No window opens and no sound plays.
#
# Environment:
#   MARROW_PRISM_DIR        PrismLauncher data directory (default: the Flatpak one)
#   MARROW_DLL              Marrow native runtime for the driver (optional)
#   MARROW_AGENT_JAR        Marrow Java agent for the driver (optional)
#   MARROW_VK_ICD           Vulkan driver manifest (default: the first AMD, Intel, or software driver found)
#   BEEINGS_SKIP_BUILD=1    test the existing .clot instead of building it
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MARROW_BIN="${MARROW_BIN:-marrow}"
PRISM_DIR="${MARROW_PRISM_DIR:-$HOME/.var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher}"
MOD_VERSION="$(sed -nE 's/^[[:space:]]*version:[[:space:]]*"([^"]+)".*/\1/p' "$ROOT_DIR/marrow/marrow.blood" | head -n1)"
MC_VERSION="$(sed -nE 's/^[[:space:]]*mc:[[:space:]]*\["([^"]+)".*/\1/p' "$ROOT_DIR/marrow/marrow.blood" | head -n1)"
CLOT="$ROOT_DIR/build/release/beeings-marrow-${MOD_VERSION}+${MC_VERSION}.clot"
SCENARIO="$ROOT_DIR/tools/marrow-e2e-scenario.json"
OUT_DIR="$ROOT_DIR/build/smoke/marrow"

if [[ "${BEEINGS_SKIP_BUILD:-0}" != 1 ]]; then
    "$ROOT_DIR/tools/build-marrow.sh"
fi
[[ -f "$CLOT" ]] || { echo "smoke: missing $CLOT" >&2; exit 1; }
[[ -d "$PRISM_DIR" ]] || { echo "smoke: no PrismLauncher at $PRISM_DIR (set MARROW_PRISM_DIR)" >&2; exit 1; }

# SDL's offscreen video driver crashes inside NVIDIA's EGL library, so prefer any other Vulkan driver.
ICD="${MARROW_VK_ICD:-}"
if [[ -z "$ICD" ]]; then
    for candidate in radeon intel lvp; do
        manifest="/usr/share/vulkan/icd.d/${candidate}_icd.json"
        case "$candidate" in
            radeon) vendor=0x1002 ;;
            intel) vendor=0x8086 ;;
            *) vendor= ;;
        esac
        if [[ -f "$manifest" ]] && { [[ -z "$vendor" ]] || grep -qsx "$vendor" /sys/class/drm/card*/device/vendor; }; then
            ICD="$manifest"
            break
        fi
    done
fi

mkdir -p "$OUT_DIR"
rm -f "$OUT_DIR"/*.png "$OUT_DIR"/report.json "$OUT_DIR"/mod-logs.json "$OUT_DIR"/driver.log
RUN_TMP="$(mktemp -d "${TMPDIR:-/tmp}/beeings-smoke.XXXXXX")"
POLLER=
cleanup() {
    [[ -z "$POLLER" ]] || kill "$POLLER" 2>/dev/null || true
    rm -rf "$RUN_TMP"
}
trap cleanup EXIT

DRIVER=("$MARROW_BIN" mc-driver --mc 26.4.1 --prism "$PRISM_DIR" --clot "$CLOT" --scenario "$SCENARIO"
    --out-dir "$OUT_DIR" --headless --strict-logs --timeout-sec 120)
[[ -z "${MARROW_DLL:-}" ]] || DRIVER+=(--dll "$MARROW_DLL")
[[ -z "${MARROW_AGENT_JAR:-}" ]] || DRIVER+=(--agent-jar "$MARROW_AGENT_JAR")

# The driver checks mod logs but does not keep them, so this copies them while the client runs.
python3 "$ROOT_DIR/tools/smoke_marrow_check.py" record "$RUN_TMP" "$OUT_DIR/mod-logs.json" &
POLLER=$!

status=0
env TMPDIR="$RUN_TMP" TMP="$RUN_TMP" TEMP="$RUN_TMP" \
    SDL_VIDEO_DRIVER=offscreen ALSOFT_DRIVERS=null ${ICD:+VK_DRIVER_FILES="$ICD"} \
    "${DRIVER[@]}" >"$OUT_DIR/driver.log" 2>&1 || status=$?
if [[ $status -ne 0 ]]; then
    tail -n 40 "$OUT_DIR/driver.log" >&2
    echo "smoke: mc-driver failed with exit code $status (see $OUT_DIR/driver.log)" >&2
    exit "$status"
fi
python3 "$ROOT_DIR/tools/smoke_marrow_check.py" verify "$OUT_DIR"
