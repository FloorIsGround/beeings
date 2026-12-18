#!/usr/bin/env bash
# Collects all downloadable Beeings release JARs across every Stonecutter target,
# verifies packaged metadata/licenses/hygiene, and writes SHA256SUMS.txt and RELEASE-MANIFEST.md.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${ROOT_DIR}/build/release"
MOD_VERSION_OVERRIDE=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --version)
            MOD_VERSION_OVERRIDE="$2"
            shift 2
            ;;
        --out)
            OUT_DIR="$2"
            shift 2
            ;;
        -h|--help)
            cat <<'EOF'
Usage: tools/collect-release-jars.sh [--version <mod.version>] [--out <output-dir>]

Collects the release JAR for every target declared in settings.gradle.kts into
build/release/ (excluding -sources, -dev, and loadtest JARs), verifies JAR
contents with `jar tf`, and generates SHA256SUMS.txt and RELEASE-MANIFEST.md.
EOF
            exit 0
            ;;
        *)
            echo "Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

# Locate `jar` binary (prefer JAVA_HOME/bin/jar so Gradle Exec tasks always find it).
if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/jar" ]]; then
    JAR_BIN="${JAVA_HOME}/bin/jar"
elif command -v jar >/dev/null 2>&1; then
    JAR_BIN="$(command -v jar)"
else
    echo "Error: 'jar' command not found. Set JAVA_HOME or add JDK bin/ to PATH." >&2
    exit 1
fi

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        echo "Error: neither 'sha256sum' nor 'shasum' is available." >&2
        exit 1
    fi
}

format_size() {
    local bytes="$1"
    awk -v b="$bytes" 'BEGIN {
        if (b >= 1048576) printf "%.2f MiB", b / 1048576
        else if (b >= 1024) printf "%.1f KiB", b / 1024
        else printf "%d B", b
    }'
}

PROPS_FILE="${ROOT_DIR}/stonecutter.properties.toml"
SETTINGS_FILE="${ROOT_DIR}/settings.gradle.kts"

MOD_ID="$(sed -nE 's/^mod\.id[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$PROPS_FILE" | head -n1)"
MOD_VERSION="${MOD_VERSION_OVERRIDE:-$(sed -nE 's/^mod\.version[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$PROPS_FILE" | head -n1)}"

if [[ -z "$MOD_ID" || -z "$MOD_VERSION" ]]; then
    echo "Error: could not read mod.id or mod.version from ${PROPS_FILE}" >&2
    exit 1
fi

# Parse all `match("<mc>", "<loader1>", ...)` declarations from settings.gradle.kts.
mapfile -t TARGETS < <(awk '
    /^[[:space:]]*match\(/ {
        line = $0
        n = 0
        while (match(line, /"[^"]+"/)) {
            token = substr(line, RSTART + 1, RLENGTH - 2)
            tokens[++n] = token
            line = substr(line, RSTART + RLENGTH)
        }
        if (n >= 2) {
            mc = tokens[1]
            for (i = 2; i <= n; i++) {
                print mc " " tokens[i]
            }
        }
    }
' "$SETTINGS_FILE")

if [[ ${#TARGETS[@]} -eq 0 ]]; then
    echo "Error: no Stonecutter targets found in ${SETTINGS_FILE}" >&2
    exit 1
fi

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

verify_jar() {
    local jar_path="$1"
    local loader="$2"
    local contents
    contents="$("$JAR_BIN" tf "$jar_path")"

    local missing=()
    for required in \
        "LICENSE_beeings" \
        "assets/beeings/icon.png" \
        "beeings/models/BeeLLM-LICENSE.txt" \
        "beeings/models/NOTICE.txt"; do
        if ! grep -Fxq "$required" <<<"$contents"; then
            missing+=("$required")
        fi
    done

    if ! grep -Eq '^beeings/models/.*\.gguf$' <<<"$contents"; then
        missing+=("beeings/models/*.gguf")
    fi

    case "$loader" in
        fabric)
            grep -Fxq "fabric.mod.json" <<<"$contents" || missing+=("fabric.mod.json")
            if grep -Eq '^META-INF/(neoforge\.)?mods\.toml$' <<<"$contents"; then
                echo "Error: Fabric JAR contains Forge/NeoForge metadata: ${jar_path}" >&2
                return 1
            fi
            ;;
        neoforge)
            grep -Fxq "META-INF/neoforge.mods.toml" <<<"$contents" || missing+=("META-INF/neoforge.mods.toml")
            if grep -Eq '^(fabric\.mod\.json|META-INF/mods\.toml)$' <<<"$contents"; then
                echo "Error: NeoForge JAR contains wrong loader metadata: ${jar_path}" >&2
                return 1
            fi
            ;;
        forge)
            grep -Fxq "META-INF/mods.toml" <<<"$contents" || missing+=("META-INF/mods.toml")
            if grep -Eq '^(fabric\.mod\.json|META-INF/neoforge\.mods\.toml)$' <<<"$contents"; then
                echo "Error: Forge JAR contains wrong loader metadata: ${jar_path}" >&2
                return 1
            fi
            ;;
        *)
            echo "Error: unsupported loader '${loader}'" >&2
            return 1
            ;;
    esac

    if [[ ${#missing[@]} -gt 0 ]]; then
        echo "Error: ${jar_path} is missing required entries: ${missing[*]}" >&2
        return 1
    fi

    if grep -Eiq 'loadtest' <<<"$contents"; then
        echo "Error: ${jar_path} contains leaked loadtest entries!" >&2
        grep -Ei 'loadtest' <<<"$contents" >&2
        return 1
    fi
}

MANIFEST_FILE="${OUT_DIR}/RELEASE-MANIFEST.md"
{
    echo "# Beeings ${MOD_VERSION} Release Artifacts"
    echo
    echo "| Minecraft | Loader | File | Size | SHA-256 |"
    echo "| --- | --- | --- | ---: | --- |"
} > "$MANIFEST_FILE"

collected_files=()

for entry in "${TARGETS[@]}"; do
    read -r mc loader <<<"$entry"
    target="${mc}-${loader}"
    libs_dir="${ROOT_DIR}/versions/${target}/build/libs"
    jar_name="${MOD_ID}-${loader}-${MOD_VERSION}+${mc}.jar"
    src_jar="${libs_dir}/${jar_name}"

    if [[ ! -f "$src_jar" ]]; then
        echo "Error: missing release JAR for target ${target}: ${src_jar}" >&2
        echo "Run './gradlew build' first." >&2
        exit 1
    fi

    # Guard against classifier or test JARs ever matching.
    case "$jar_name" in
        *-sources.jar|*-dev.jar|*-dev-shadow.jar|*-javadoc.jar|*loadtest*)
            echo "Error: refused non-release JAR filename: ${jar_name}" >&2
            exit 1
            ;;
    esac

    verify_jar "$src_jar" "$loader"

    cp "$src_jar" "${OUT_DIR}/${jar_name}"
    collected_files+=("$jar_name")

    size_bytes="$(wc -c < "${OUT_DIR}/${jar_name}" | tr -d ' ')"
    size_human="$(format_size "$size_bytes")"
    sha="$(sha256_file "${OUT_DIR}/${jar_name}")"

    printf '| %s | %s | `%s` | %s | `%s` |\n' \
        "$mc" "$loader" "$jar_name" "$size_human" "$sha" >> "$MANIFEST_FILE"
done

{
    echo
    echo "Total release JARs: **${#collected_files[@]}**."
    echo
    echo "Verify integrity with:"
    echo '```bash'
    echo "sha256sum -c SHA256SUMS.txt"
    echo '```'
} >> "$MANIFEST_FILE"

# Write deterministic, sorted SHA256SUMS.txt using relative filenames.
SUMS_FILE="${OUT_DIR}/SHA256SUMS.txt"
: > "$SUMS_FILE"
while IFS= read -r fname; do
    sha="$(sha256_file "${OUT_DIR}/${fname}")"
    printf '%s  %s\n' "$sha" "$fname" >> "$SUMS_FILE"
done < <(printf '%s\n' "${collected_files[@]}" | LC_ALL=C sort)

echo "Collected and verified ${#collected_files[@]} release JARs in ${OUT_DIR}:"
cat "$SUMS_FILE"
