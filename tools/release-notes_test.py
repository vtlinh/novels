#!/usr/bin/env python3
"""Offline checks for tools/changelog.py, which release-notes.py and
seal-changelog.py share."""
import pathlib

from changelog import fill

src = "# c\n\n\tNew thing\n\tOther\n1.33.21\tOld\n"
filled = fill(src, "1.33.22")
assert filled == "# c\n\n1.33.22\tNew thing\n1.33.22\tOther\n1.33.21\tOld\n", filled

# rows that have a version are left alone
assert fill(filled, "9.9.9") == filled

# the real file: every blank row takes the version, and nothing else changes
root = pathlib.Path(__file__).resolve().parents[1]
notes = (root / "android/changelog/notes.tsv").read_text()
filled = fill(notes, "9.9.9")
blank = [l for l in notes.splitlines() if l.startswith("\t")]
assert filled.count("9.9.9\t") == len(blank)
assert not any(l.startswith("\t") for l in filled.splitlines())

print("ok")
