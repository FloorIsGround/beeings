#!/usr/bin/env bash
# Packs Beeings into MarrowMC/registry source + assets layers (`marrow pack`), verifies that the
# unpacked archives fuse cleanly via the exact MarrowMC/registry CI pipeline, and emits a
# ready-to-submit `mods/beeings.json` entry under `build/release/marrow-pack/`.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MARROW_BIN="${MARROW_BIN:-marrow}"
BLOOD_BIN="${BLOOD_BIN:-blood}"
MARROW_SDK="${MARROW_SDK:-}"
BLOOD_CC="${BLOOD_CC:-clang-blood}"
export BLOOD_CC
if [[ -n "${MARROW_SDK}" ]]; then
    export MARROW_SDK
fi

MOD_VERSION="$(sed -nE 's/^[[:space:]]*version:[[:space:]]*"([^"]+)".*/\1/p' "$ROOT_DIR/marrow/marrow.blood" | head -n1)"
MC_VERSION="$(sed -nE 's/^[[:space:]]*mc:[[:space:]]*\["([^"]+)".*/\1/p' "$ROOT_DIR/marrow/marrow.blood" | head -n1)"
RELEASE_TAG="${BEEINGS_MARROW_TAG:-marrow-v${MOD_VERSION}}"
REPO_SLUG="${BEEINGS_GITHUB_REPO:-FloorIsGround/beeings}"
OUT_DIR="${BEEINGS_PACK_OUT:-$ROOT_DIR/build/release/marrow-pack}"

STAGING="$(mktemp -d "${TMPDIR:-/tmp}/beeings-marrow-pack.XXXXXX")"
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

# Stage a clean mod directory combining Blood sources, root license/notice files, icon, and
# GGUF models under Marrow's sanctioned binary-data asset path (`assets/beeings/data/*.bin`).
MOD_STAGE="$STAGING/beeings"
cp -R "$ROOT_DIR/marrow" "$MOD_STAGE"
cp "$ROOT_DIR/LICENSE" "$MOD_STAGE/LICENSE"
cp "$ROOT_DIR/src/main/resources/beeings/models/BeeLLM-LICENSE.txt" "$MOD_STAGE/LICENSE_BeeLLM.txt"
cp "$ROOT_DIR/src/main/resources/beeings/models/NOTICE.txt" "$MOD_STAGE/NOTICE.txt"

MODELS_DIR="$ROOT_DIR/src/main/resources/beeings/models"
mkdir -p "$MOD_STAGE/assets/beeings/data"
cp "$MODELS_DIR/BeeLLM-2.0-12M-Mood.gguf" "$MOD_STAGE/assets/beeings/data/beellm-2.0-12m-mood.bin"
cp "$MODELS_DIR/BeeLLM-2.0-1M-Mood.gguf" "$MOD_STAGE/assets/beeings/data/beellm-2.0-1m-mood.bin"
cp "$MODELS_DIR/BeeLLM-LICENSE.txt" "$MOD_STAGE/assets/beeings/data/beellm-license.txt"
cp "$MODELS_DIR/NOTICE.txt" "$MOD_STAGE/assets/beeings/data/notice.txt"

"$MARROW_BIN" check "$MOD_STAGE" --strict-wiring --sandbox --blood --db "$STAGING/check-db"

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

PACK_JSON="$OUT_DIR/marrow-pack.json"
"$MARROW_BIN" pack "$MOD_STAGE" -o "$OUT_DIR" --json > "$PACK_JSON"
cat "$PACK_JSON"

# Round-trip verify the exact MarrowMC/registry CI fuse path: unpack code + assets, move assets/
# into a sibling --assets-dir, and fuse with --compile --release --no-export-content.
VERIFY_SRC="$STAGING/verify-src"
VERIFY_ASSETS="$STAGING/verify-assets"
mkdir -p "$VERIFY_SRC" "$VERIFY_ASSETS"
unzip -q "$OUT_DIR/beeings-${MOD_VERSION}.marrow" -d "$VERIFY_SRC"
for z in "$OUT_DIR"/beeings-assets-*.zip; do
    unzip -q "$z" -d "$VERIFY_SRC"
done
if [[ -d "$VERIFY_SRC/assets" ]]; then
    mv "$VERIFY_SRC/assets" "$VERIFY_ASSETS/assets"
fi

VERIFY_CLOT="$STAGING/verify.clot"
FUSE_ARGS=(fuse --compile "$VERIFY_SRC" --mc "$MC_VERSION" --db "$STAGING/blood-db" --release --no-export-content --assets-dir "$VERIFY_ASSETS" -o "$VERIFY_CLOT")
if [[ -n "${MARROW_SDK}" ]]; then
    FUSE_ARGS+=(--sdk "$MARROW_SDK")
fi
"$MARROW_BIN" "${FUSE_ARGS[@]}"
"$MARROW_BIN" inspect "$VERIFY_CLOT"

# Emit a ready-to-submit MarrowMC/registry mods/beeings.json entry.
python3 - "$PACK_JSON" "$OUT_DIR/beeings-registry-entry.json" "$MOD_VERSION" "$MC_VERSION" "$RELEASE_TAG" "$REPO_SLUG" <<'PY'
import datetime, json, pathlib, sys

pack_path, out_path, version, mc, tag, repo = sys.argv[1:7]
pack = json.loads(pathlib.Path(pack_path).read_text())
if not pack.get("ok"):
    raise SystemExit(f"marrow pack failed: {pack}")

base_url = f"https://github.com/{repo}/releases/download/{tag}"
layers = []
for layer in pack["layers"]:
    layers.append({
        "kind": layer["kind"],
        "blake3": layer["blake3"],
        "size": layer["size"],
        "urls": [f"{base_url}/{layer['file']}"],
    })

entry = {
    "schema": 1,
    "id": "beeings",
    "name": "Beeings",
    "summary": "Bees with moods, reactions, and tiny floating speech bubbles powered by an on-device pure-Blood BeeLLM.",
    "category": "gameplay",
    "categories": ["gameplay", "social", "visuals"],
    "owners": [repo.split("/")[0]],
    "author": repo.split("/")[0],
    "official": False,
    "license": "MIT AND Apache-2.0",
    "side": "both",
    "repo": f"https://github.com/{repo}",
    "cover": None,
    "needs_pc_access": False,
    "versions": [
        {
            "version": version,
            "mc": mc,
            "released": datetime.date.today().isoformat(),
            "caps": ["Assets", "Net", "Render", "Save", "WorldRead", "WorldWrite"],
            "needs_pc_access": False,
            "layers": layers,
        }
    ],
}

pathlib.Path(out_path).write_text(json.dumps(entry, indent=2) + "\n")
print(f"registry entry: {out_path}")
PY
