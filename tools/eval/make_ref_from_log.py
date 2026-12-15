#!/usr/bin/env python3
"""Build a reference transcript from a Livesub log (Qwen / Gemini+Qwen mode).

Qwen livetranslate streams the source transcript as "[Qwen] 原文：<delta>" lines.
Concatenating the deltas logged while the test recording was running gives a
reference for the recording. It is a cloud model's transcript, not a human one,
so treat error rates computed against it as "difference vs Qwen".

usage: make_ref_from_log.py LOG > ref.txt
"""
import re
import sys
from datetime import datetime, timedelta

LINE = re.compile(r"^(\d\d:\d\d:\d\d\.\d\d\d) \[Qwen\] 原文：(.*)$")
START = re.compile(r"^(\d\d:\d\d:\d\d\.\d\d\d) \[录音\] 开始保存测试录音")
SAVED = re.compile(r"^(\d\d:\d\d:\d\d\.\d\d\d) \[录音\] 测试录音已(满|保存)")
# Qwen confirms text about 1–3 s after it was spoken, so keep a little tail.
TAIL = timedelta(seconds=3)


def t(s):
    return datetime.strptime(s, "%H:%M:%S.%f")


def main(path):
    start = end = None
    parts = []
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\n")
            if m := START.match(line):
                start = t(m[1])
            elif (m := SAVED.match(line)) and end is None:
                end = t(m[1]) + TAIL
            elif (m := LINE.match(line)) and start is not None:
                if end is not None and t(m[1]) > end:
                    continue
                parts.append(m[2])
    if start is None:
        sys.exit("no test-recording start found in log")
    sys.stdout.write("".join(parts).strip() + "\n")


if __name__ == "__main__":
    main(sys.argv[1])
