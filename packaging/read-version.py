#!/usr/bin/env python3
"""Read Sencentra's canonical version from the Maven project descriptor."""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_POM = Path(__file__).resolve().parents[1] / "pom.xml"
NAMESPACE = {"m": "http://maven.apache.org/POM/4.0.0"}
SEMVER = re.compile(
    r"(?P<core>(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*))"
    r"(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?"
)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--pom", type=Path, default=DEFAULT_POM, help="Path to the Maven project descriptor.")
    version_format = parser.add_mutually_exclusive_group()
    version_format.add_argument(
        "--installer",
        action="store_true",
        help="Print the numeric MAJOR.MINOR.PATCH version for non-macOS jpackage installers.",
    )
    version_format.add_argument(
        "--macos-installer",
        action="store_true",
        help="Print a macOS-compatible jpackage version with a positive major component.",
    )
    args = parser.parse_args()

    try:
        root = ET.parse(args.pom).getroot()
    except (ET.ParseError, OSError) as error:
        print(f"Cannot read project version from {args.pom}: {error}", file=sys.stderr)
        return 1

    version = root.findtext("m:version", namespaces=NAMESPACE)
    if not version or not SEMVER.fullmatch(version):
        print(
            "pom.xml must declare a SemVer project version in its top-level <version> element.",
            file=sys.stderr,
        )
        return 1

    if args.installer or args.macos_installer:
        version = SEMVER.fullmatch(version).group("core")
        if args.macos_installer:
            major, minor, patch = (int(part) for part in version.split("."))
            version = f"{major + 1}.{minor}.{patch}"

    print(version)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
