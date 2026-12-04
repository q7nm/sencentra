#!/usr/bin/env python3
"""Opt-in Linux desktop registration for running Sencentra from a source checkout."""

import argparse
import os
from pathlib import Path
import shutil
import sys

ROOT = Path(__file__).resolve().parents[1]
APP_ID = "io.github.q7nm.sencentra"


def desktop_value(value):
    return str(value).replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")


def exec_arg(value):
    # Exec has a separate quoting layer; percent starts a field code.
    value = str(value).replace("%", "%%")
    value = "".join(chr(92) + ch if ch in (chr(92), '"', '$', chr(96)) else ch for ch in value)
    return desktop_value('"' + value + '"')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--replace", action="store_true", help="replace conflicting user-local files explicitly")
    args = parser.parse_args()
    if not sys.platform.startswith("linux"):
        parser.error("this helper is for Linux only")
    maven = shutil.which("mvn")
    if not maven:
        parser.error("mvn must be available on PATH")
    data = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share")
    if not data.is_absolute():
        parser.error("XDG_DATA_HOME must be absolute")
    source = ROOT / "data"
    desktop = (source / (APP_ID + ".desktop")).read_text(encoding="utf-8")
    desktop = desktop.replace("Exec=sencentra\n", f"Exec={exec_arg(maven)} compile exec:exec@gtk\n")
    desktop += f"Path={desktop_value(ROOT)}\n"
    files = {data / "applications" / (APP_ID + ".desktop"): desktop.encode("utf-8")}
    for rel in (f"icons/hicolor/scalable/apps/{APP_ID}.svg",
                f"icons/hicolor/symbolic/apps/{APP_ID}-symbolic.svg"):
        files[data / rel] = (source / rel).read_bytes()

    # Preflight all destinations. Never silently replace a user's installed entry.
    for path, content in files.items():
        if path.is_symlink() or (path.exists() and not path.is_file()):
            parser.error(f"not a regular file: {path}")
        if path.exists() and path.read_bytes() != content and not args.replace:
            parser.error(f"conflicting file: {path}; use --replace only if intentional")
    for path, content in files.items():
        if path.exists() and path.read_bytes() == content:
            continue
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
    print(f"Registered {APP_ID} under {data}. Restart Sencentra.")
    print("The desktop launcher starts Maven in this checkout; keep it at the same path.")


if __name__ == "__main__":
    main()
