"""The one rule for android/changelog/notes.tsv: a row with a blank version
column takes the version it is given. Packaging (release-notes.py) fills a
copy for the APK, and seal-changelog.py fills the file itself."""
from __future__ import annotations


def fill(text: str, version: str) -> str:
    out = []
    for line in text.splitlines(keepends=True):
        body = line.rstrip("\n")
        ended = line[len(body) :]
        if body.startswith("#") or not body.strip() or "\t" not in body:
            out.append(line)
            continue
        ver, summary = body.split("\t", 1)
        if ver.strip() or not summary.strip():
            out.append(line)
            continue
        out.append(f"{version}\t{summary}{ended}")
    return "".join(out)
