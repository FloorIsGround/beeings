#!/usr/bin/env python3
"""Summarise hot methods from a BeeChat load-test JFR recording.

Usage: python3 loadtest/analyze-jfr.py <recording.jfr> [thread-name ...]

Parses `jfr print --events jdk.ExecutionSample` output and reports, per thread:
  - top leaf frames (where the samples landed)
  - top BeeChat/dev.beechat frames (where BeeChat work starts in each stack)

Defaults to the "Server thread" and "BeeChat server brain" threads.
"""
import collections
import pathlib
import re
import shutil
import subprocess
import sys

JFR = shutil.which("jfr") or str(pathlib.Path.home() / ".jdks/temurin-21.0.13/bin/jfr")


def parse(path, threads):
    out = subprocess.run([JFR, "print", "--events", "jdk.ExecutionSample", str(path)],
                         capture_output=True, text=True, check=True).stdout
    samples = collections.defaultdict(list)
    current_thread = None
    stack = None
    for line in out.splitlines():
        line = line.rstrip()
        if line.startswith("jdk.ExecutionSample {"):
            current_thread = None
            stack = None
        elif line.lstrip().startswith("thread = ") and current_thread is None:
            match = re.search(r'thread = "(.*?)"', line)
            current_thread = match.group(1) if match else None
            if current_thread is not None and threads and not any(
                    t in current_thread for t in threads):
                current_thread = None
        elif line.lstrip().startswith("stackTrace = [") and stack is None:
            stack = []
        elif stack is not None and line.startswith("      at "):
            stack.append(line.strip()[3:])
        elif stack is not None and line == "      ]":
            if current_thread is not None and stack:
                samples[current_thread].append(stack)
            stack = None
    return samples


def top_frames(samples, depth=None):
    counter = collections.Counter()
    for stack in samples:
        if not stack:
            continue
        leaf = stack[0].split("(")[0]
        counter[leaf] += 1
    return counter


def top_beechat(samples):
    counter = collections.Counter()
    for stack in samples:
        for frame in stack:
            if "beechat" in frame:
                counter[frame.split("(")[0]] += 1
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
    print(f"{path}: {total} execution samples on {', '.join(samples) or 'no matching threads'}\n")
    for thread, stacks in samples.items():
        print(f"## thread {thread} ({len(stacks)} samples)")
        print("\nTop leaf frames (where samples landed):")
        for frame, count in top_frames(stacks).most_common(15):
            print(f"  {count / len(stacks) * 100:5.1f}%  {count:5d}  {frame}")
        print("\nTop BeeChat frames (deepest dev.beechat frame per stack):")
        for frame, count in top_beechat(stacks).most_common(12):
            print(f"  {count / len(stacks) * 100:5.1f}%  {count:5d}  {frame}")
        print()
    return 0


if __name__ == "__main__":
    sys.exit(main())
