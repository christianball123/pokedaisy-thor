#!/usr/bin/env python3
"""Prints PokeDaisy's newest release tag from `git ls-remote --tags` output on stdin.

CHANNEL=beta (default) takes betas too; CHANNEL=stable only full releases.
v1.7.0-beta.2 < v1.7.0 < v1.7.0.1 < v1.7.1-beta.1.
"""
import os
import re
import sys

channel = os.environ.get("CHANNEL", "beta")
best = None
for line in sys.stdin:
    m = re.search(r"refs/tags/(v(\d+(?:\.\d+)*)(?:-beta\.(\d+))?)$", line.strip())
    if not m:
        continue
    tag, nums, beta = m.group(1), m.group(2), m.group(3)
    if beta and channel != "beta":
        continue
    key = (tuple(int(n) for n in nums.split(".")) + (0,) * 4)[:4] + ((0, int(beta)) if beta else (1, 0))
    if best is None or key > best[0]:
        best = (key, tag)
if not best:
    sys.exit("no release tags found")
print(best[1])
