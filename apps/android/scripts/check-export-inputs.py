#!/usr/bin/env python3
"""Reject changes to the fixed user APK's production compilation inputs."""

import hashlib
import sys
from pathlib import Path


def production_input(name):
    return (
        name == "AndroidManifest.xml"
        or (name.startswith("src/") and name.endswith(".java"))
        or name.startswith("res/")
    )


def check(root, manifest):
    expected = {}
    for line in manifest.read_text().splitlines():
        digest, name = line.split("  ", 1)
        if production_input(name):
            if name in expected:
                raise ValueError("Duplicate fixed production input: " + name)
            expected[name] = digest
    actual = {
        path.relative_to(root).as_posix()
        for path in (root / "src").rglob("*.java")
        if path.is_file()
    }
    actual.update(
        path.relative_to(root).as_posix()
        for path in (root / "res").rglob("*")
        if path.is_file()
    )
    if (root / "AndroidManifest.xml").is_file():
        actual.add("AndroidManifest.xml")
    added, missing = actual - expected.keys(), expected.keys() - actual
    if added or missing:
        raise ValueError(
            "Fixed production input set differs; added="
            + repr(sorted(added))
            + "; missing="
            + repr(sorted(missing))
        )
    for name, digest in sorted(expected.items()):
        if hashlib.sha256((root / name).read_bytes()).hexdigest() != digest:
            raise ValueError("Fixed 0.10 production input changed: " + name)
    print(f"PASS: {len(actual)} fixed production input paths and hashes match")


if __name__ == "__main__":
    try:
        check(Path(sys.argv[1]), Path(sys.argv[2]))
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
