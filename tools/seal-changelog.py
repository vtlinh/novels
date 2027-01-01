#!/usr/bin/env python3
"""Stamp unreleased changelog rows with the published versionName.

Blank-version rows in android/changelog/notes.tsv ship under whatever
versionName the next APK is stamped with. After a version ships, those rows
have to be sealed to that version or the following build will swallow them.
This fills every blank version column with the versionName given, or else
the one the app's own updater would be offered now.
"""
from __future__ import annotations

import json
import pathlib
import sys
import urllib.request

from changelog import fill

ROOT = pathlib.Path(__file__).resolve().parents[1]
CHANGELOG = ROOT / "android/changelog/notes.tsv"
MANIFEST = "https://truyenfull.vtlinh87.workers.dev/app/version.json"


def published_version() -> str:
    request = urllib.request.Request(MANIFEST, headers={"User-Agent": "seal-changelog"})
    with urllib.request.urlopen(request, timeout=30) as r:
        return json.load(r)["versionName"]


def main() -> None:
    version = sys.argv[1] if len(sys.argv) > 1 else published_version()
    text = CHANGELOG.read_text()
    sealed = fill(text, version)
    CHANGELOG.write_text(sealed)
    n = sum(a != b for a, b in zip(text.splitlines(), sealed.splitlines()))
    print(f"sealed {n} row(s) as {version} in {CHANGELOG.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
