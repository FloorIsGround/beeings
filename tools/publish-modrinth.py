#!/usr/bin/env python3
"""Uploads all collected Beeings release JARs in build/release/ to Modrinth.

Zero external dependencies (Python 3 stdlib only). Idempotent: skips any
version_number already present on the Modrinth project.
"""
import argparse
import json
import os
import pathlib
import re
import sys
import urllib.error
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
API_BASE = "https://api.modrinth.com/v2"
DEFAULT_PROJECT_ID = "tjeuoGRw"
FABRIC_API_PROJECT_ID = "P7dR8mSH"
LOADER_LABELS = {"fabric": "Fabric", "neoforge": "NeoForge", "forge": "Forge"}


def read_props():
    text = (ROOT / "stonecutter.properties.toml").read_text(encoding="utf-8")
    mod_id = re.search(r'^mod\.id\s*=\s*"([^"]+)"', text, re.M).group(1)
    mod_version = re.search(r'^mod\.version\s*=\s*"([^"]+)"', text, re.M).group(1)
    return mod_id, mod_version


def read_targets():
    text = (ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
    targets = []
    for line in text.splitlines():
        if re.match(r"^\s*match\(", line):
            tokens = re.findall(r'"([^"]+)"', line)
            if len(tokens) >= 2:
                mc = tokens[0]
                for loader in tokens[1:]:
                    targets.append((mc, loader))
    return targets


def read_changelog(version):
    path = ROOT / "CHANGELOG.md"
    if not path.is_file():
        return f"Beeings {version}"
    lines = path.read_text(encoding="utf-8").splitlines()
    out = []
    printing = False
    header_re = re.compile(r"^## \[" + re.escape(version) + r"\]")
    for line in lines:
        if header_re.match(line):
            printing = True
            continue
        if printing and line.startswith("## ["):
            break
        if printing:
            out.append(line)
    text = "\n".join(out).strip()
    return text or f"Beeings {version}"


def version_type_for(version):
    low = version.lower()
    if "alpha" in low:
        return "alpha"
    if "beta" in low or "rc" in low:
        return "beta"
    return "release"


def encode_multipart(json_part, filename, file_bytes):
    boundary = "----BeeingsModrinth" + uuid.uuid4().hex
    parts = [
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="data"\r\n'
        f"Content-Type: application/json\r\n\r\n".encode("utf-8"),
        json.dumps(json_part).encode("utf-8"),
        f"\r\n--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
        f"Content-Type: application/java-archive\r\n\r\n".encode("utf-8"),
        file_bytes,
        f"\r\n--{boundary}--\r\n".encode("utf-8"),
    ]
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def api_json(method, url, token, user_agent, data=None, content_type=None):
    headers = {"Authorization": token, "User-Agent": user_agent}
    if content_type:
        headers["Content-Type"] = content_type
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        err = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"Modrinth API {method} {url} failed ({e.code}): {err}") from None


def main():
    parser = argparse.ArgumentParser(description="Upload Beeings release JARs to Modrinth.")
    parser.add_argument("--project-id", default=os.environ.get("MODRINTH_PROJECT_ID", DEFAULT_PROJECT_ID))
    parser.add_argument("--release-dir", default=str(ROOT / "build" / "release"))
    parser.add_argument("--version", default=None, help="Override mod.version from stonecutter.properties.toml")
    parser.add_argument("--token-file", default=None, help="Read Modrinth PAT from file instead of MODRINTH_TOKEN env")
    parser.add_argument("--dry-run", action="store_true", help="Print planned uploads without calling Modrinth")
    args = parser.parse_args()

    mod_id, prop_version = read_props()
    version = args.version or prop_version
    targets = read_targets()
    if not targets:
        sys.exit("Error: no targets found in settings.gradle.kts")

    release_dir = pathlib.Path(args.release_dir)
    changelog = read_changelog(version)
    vtype = version_type_for(version)
    user_agent = f"FloorIsGround/{mod_id}/{version} (https://github.com/FloorIsGround/beeings)"

    if args.token_file:
        token = pathlib.Path(args.token_file).read_text(encoding="utf-8").strip()
    else:
        token = os.environ.get("MODRINTH_TOKEN", "").strip()

    if not token and not args.dry_run:
        sys.exit("Error: set MODRINTH_TOKEN or pass --token-file")

    existing = set()
    if not args.dry_run:
        _, versions = api_json("GET", f"{API_BASE}/project/{args.project_id}/version", token, user_agent)
        existing = {v["version_number"] for v in (versions or [])}

    uploaded = 0
    skipped = 0
    for mc, loader in targets:
        jar_name = f"{mod_id}-{loader}-{version}+{mc}.jar"
        jar_path = release_dir / jar_name
        if not jar_path.is_file():
            sys.exit(f"Error: missing release JAR {jar_path} (run ./gradlew collectReleaseJars first)")

        version_number = f"{version}+{mc}-{loader}"
        loader_label = LOADER_LABELS.get(loader, loader)
        deps = [{"project_id": FABRIC_API_PROJECT_ID, "dependency_type": "required"}] if loader == "fabric" else []
        payload = {
            "project_id": args.project_id,
            "name": f"Beeings {version} ({loader_label} {mc})",
            "version_number": version_number,
            "changelog": changelog,
            "dependencies": deps,
            "game_versions": [mc],
            "version_type": vtype,
            "loaders": [loader],
            "featured": True,
            "status": "listed",
            "file_parts": ["file"],
            "primary_file": "file",
        }

        if version_number in existing:
            print(f"SKIP {version_number} (already on Modrinth)")
            skipped += 1
            continue

        if args.dry_run:
            print(f"DRY-RUN {version_number} <- {jar_name} (deps={len(deps)})")
            continue

        body, content_type = encode_multipart(payload, jar_name, jar_path.read_bytes())
        _, created = api_json("POST", f"{API_BASE}/version", token, user_agent, data=body, content_type=content_type)
        print(f"OK   {version_number} -> https://modrinth.com/mod/{args.project_id}/version/{created['id']}")
        uploaded += 1

    print(f"Done: uploaded={uploaded}, skipped={skipped}, total={len(targets)}")


if __name__ == "__main__":
    main()
