#!/usr/bin/env python3
"""Summarise hot methods from a BeeChat load-test JFR recording.

Usage: python3 loadtest/analyze-jfr.py <recording.jfr> [thread-name ...]

Parses `jfr print --events jdk.ExecutionSample` output and reports, per thread:
  - top leaf frames (where the samples landed)
  - top BeeChat/dev.beechat frames (the deepest BeeChat frame in each stack)

Defaults to the "Server thread" and "BeeChat server brain" threads.
"""
import collections
import pathlib
import re
import shutil
import subprocess
import sys

JFR = shutil.which("jfr") or str(pathlib.Path.home() / ".jdks/temurin-21.0.13/bin/jfr")

THREAD_RE = re.compile(r'sampledThread = "(.*?)"')
IN_STACK = object()


def frame_of(line):
    frame = line.strip()
    if frame.startswith("at "):
        frame = frame[3:]
    for cut in (" line:", "(", "SourceFile"):
        idx = frame.find(cut)
        if idx > 0:
            frame = frame[:idx]
    return frame.strip()


def parse(path, threads):
    out = subprocess.run([JFR, "print", "--events", "jdk.ExecutionSample", str(path)],
                         capture_output=True, text=True, check=True).stdout
    samples = collections.defaultdict(list)
    current_thread = None
    stack = None
    for line in out.splitlines():
        stripped = line.strip()
        if stripped.startswith("jdk.ExecutionSample {"):
            current_thread = None
            stack = None
        elif stripped.startswith("sampledThread = ") and current_thread is None:
            match = THREAD_RE.search(stripped)
            current_thread = match.group(1) if match else None
            if current_thread is not None and threads and not any(
                    t in current_thread for t in threads):
                current_thread = None
        elif stripped.startswith("stackTrace = [") and stack is None:
            stack = []
        elif stack is not None and stripped == "]":
            if current_thread is not None and stack:
                samples[current_thread].append(stack)
            stack = None
        elif stack is not None and stripped:
            stack.append(frame_of(stripped))
    return samples


def top_leaf_frames(samples):
    counter = collections.Counter()
    for stack in samples:
        if stack:
            counter[stack[0]] += 1
    return counter


def top_beechat_frames(samples):
    counter = collections.Counter()
    for stack in samples:
        for frame in stack:
            if "beechat" in frame:
                counter[frame] += 1
                break
    return counter


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    path = sys.argv[1]
    threads = sys.argv[2:] or ["Server thread", "BeeChat server brain"]
    samples = parse(path, threads)
    total = sum(len(v) for v in samples.values())
    matched = ", ".join(samples) or "no matching threads"
    print(f"{path}: {total} execution samples on {matched}\n")
    for thread, stacks in samples.items():
        print(f"## thread {thread} ({len(stacks)} samples)")
        if not stacks:
            continue
        print("\nTop leaf frames (where samples landed):")
        for frame, count in top_leaf_frames(stacks).most_common(15):
            print(f"  {count / len(stacks) * 100:5.1f}%  {count:5d}  {frame}")
        print("\nTop BeeChat frames (deepest dev.beechat frame per stack):")
        for frame, count in top_beechat_frames(stacks).most_common(12):
            print(f"  {count / len(stacks) * 100:5.1f}%  {count:5d}  {frame}")
        print()
    return 0


if __name__ == "__main__":
    sys.exit(main())
