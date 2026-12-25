#!/usr/bin/env python3
"""Helper of smoke-marrow.sh: records the mod's in-game logs, then checks them and the screenshots."""
import json
import pathlib
import re
import struct
import sys
import time
import urllib.request
import zlib

# Bubble text colours from marrow/reply.blood, high and low intensity. Neutral text is plain white, which clouds and
# wings have too, so its grey outline is counted instead.
MOODS = {
    "neutral": (0x4C4C4C,),
    "happy": (0xFFDB73, 0xFFEBB0),
    "loving": (0xFF8FC7, 0xFFC4E1),
    "angry": (0xFF8E80, 0xFFAA85),
    "sad": (0x8FCBFF, 0xBFDEFA),
    "curious": (0x8AE3C9, 0xC3EDDF),
    "scared": (0xD4A6FF, 0xE5D3FB),
    "sleepy": (0xABB5FF, 0xCFD4F6),
}
ANY = tuple(MOODS)
# What each screenshot must show, as moods of which at least one bubble is in view.
SHOTS = {
    "01_bees_ambient.png": ANY,
    "02_flower_offered.png": ("happy", "loving"),
    "03_f1_bubbles_visible.png": ("happy", "loving"),
    "04_angry_reaction.png": ("angry",),
}
MIN_BUBBLE_PIXELS = 80
# Minecraft's live lightmap LUT shifts full-bright world text by +/-1..2 per channel (e.g. #FFAA85 -> #FEAA86).
COLOR_TOLERANCE = 3
EXPECTED_LOGS = (
    r"^beeings loaded model 12m$",
    r"^beeings initialized$",
    r"^beeings first CreatureArrived reply \(\w+\): ",
    r"^beeings first FlowerOffered reply \((happy|loving)\): \S",
    r"^beeings first Hurt reply \(angry\): \S",
)


def record(run_dir, out_file):
    """Polls the driver's log endpoint until the client is gone, keeping every entry once."""
    entries = {}
    seen_client = False
    while True:
        time.sleep(0.25)
        controls = [p for p in pathlib.Path(run_dir).rglob("control.json") if p.parent.name == ".marrow"]
        if not controls:
            continue
        try:
            control = json.loads(controls[0].read_text())
            request = urllib.request.Request(
                f"http://127.0.0.1:{control['port']}/logs?since=0",
                headers={"Authorization": f"Bearer {control['token']}"},
            )
            with urllib.request.urlopen(request, timeout=5) as response:
                batch = json.load(response)["entries"]
        except (OSError, ValueError, KeyError):
            if seen_client:
                return
            continue
        seen_client = True
        new = [e for e in batch if e["seq"] not in entries]
        if new:
            entries.update((e["seq"], e) for e in new)
            pathlib.Path(out_file).write_text(json.dumps([entries[k] for k in sorted(entries)], indent=1))


def read_png(path):
    """Decodes an 8-bit RGB or RGBA PNG into rows of bytes."""
    data = path.read_bytes()
    pos, idat = 8, b""
    while pos < len(data):
        size, kind = struct.unpack(">I4s", data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + size]
        if kind == b"IHDR":
            width, height, depth, color, _, _, interlace = struct.unpack(">IIBBBBB", body)
            if depth != 8 or color not in (2, 6) or interlace:
                raise ValueError(f"{path.name}: unsupported PNG format")
            step = 3 if color == 2 else 4
        elif kind == b"IDAT":
            idat += body
        pos += size + 12
    raw, stride = zlib.decompress(idat), width * step
    rows, prev = [], bytearray(stride)
    for y in range(height):
        start = y * (stride + 1)
        mode, row = raw[start], bytearray(raw[start + 1:start + 1 + stride])
        for i in range(stride if mode else 0):
            left = row[i - step] if i >= step else 0
            up = prev[i]
            if mode == 1:
                guess = left
            elif mode == 2:
                guess = up
            elif mode == 3:
                guess = (left + up) // 2
            else:
                corner = prev[i - step] if i >= step else 0
                p = left + up - corner
                guess = min((abs(p - left), 0, left), (abs(p - up), 1, up), (abs(p - corner), 2, corner))[2]
            row[i] = (row[i] + guess) & 255
        rows.append(row)
        prev = row
    return rows, step


def bubble_pixels(path):
    """Counts pixels matching each mood's bubble colour within Minecraft's live lightmap tolerance."""
    rows, step = read_png(path)
    targets = []
    for mood, colors in MOODS.items():
        for color in colors:
            targets.append(((color >> 16) & 255, (color >> 8) & 255, color & 255, mood))
    counts = dict.fromkeys(MOODS, 0)
    tol = COLOR_TOLERANCE
    for row in rows:
        for i in range(0, len(row), step):
            r, g, b = row[i], row[i + 1], row[i + 2]
            for tr, tg, tb, mood in targets:
                if abs(r - tr) <= tol and abs(g - tg) <= tol and abs(b - tb) <= tol:
                    counts[mood] += 1
                    break
    return counts


def verify(out_dir):
    out = pathlib.Path(out_dir)
    problems = []
    logs = json.loads((out / "mod-logs.json").read_text()) if (out / "mod-logs.json").exists() else []
    messages = [e["msg"] for e in logs if e.get("mod_id") == "beeings"]
    print("Beeings logs:")
    for message in messages:
        print(f"  {message}")
    problems += [f"warning or error in the logs: {e['msg']}" for e in logs if e.get("level", 0) > 0]
    for pattern in EXPECTED_LOGS:
        if not any(re.search(pattern, m) for m in messages):
            problems.append(f"no log line matches {pattern}")
    print("Bubble pixels:")
    for name, moods in SHOTS.items():
        counts = bubble_pixels(out / name)
        print(f"  {name}: " + (", ".join(f"{m} {n}" for m, n in counts.items() if n) or "none"))
        if sum(counts[m] for m in moods) < MIN_BUBBLE_PIXELS:
            problems.append(f"{name} shows no {' or '.join(moods) if moods != ANY else 'speech'} bubble")
    for problem in problems:
        print(f"smoke: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"smoke: all checks passed. Look at the screenshots in {out}")
    return 0


if __name__ == "__main__":
    if sys.argv[1:2] == ["record"] and len(sys.argv) == 4:
        record(sys.argv[2], sys.argv[3])
    elif sys.argv[1:2] == ["verify"] and len(sys.argv) == 3:
        sys.exit(verify(sys.argv[2]))
    else:
        sys.exit(f"usage: {sys.argv[0]} record <run-dir> <out.json> | verify <out-dir>")
