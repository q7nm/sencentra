#!/usr/bin/env python3
"""Generate or validate Flatpak's pinned Maven source list."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
from pathlib import Path, PurePosixPath
from urllib.parse import quote, unquote, urlsplit

CENTRAL_BASE = "https://repo.maven.apache.org/maven2/"
DEPENDENCY_PLUGIN = "org.apache.maven.plugins:maven-dependency-plugin"
IGNORED_NAMES = {"_remote.repositories", "resolver-status.properties"}
IGNORED_SUFFIXES = (
    ".lastUpdated", ".sha1", ".sha256", ".sha384", ".sha512",
    ".md5", ".asc", ".part", ".part.lock", ".tmp", ".lock",
)


def project_root() -> Path:
    return Path(__file__).resolve().parents[2]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def ignored_file(path: Path) -> bool:
    name = path.name
    return (
        name in IGNORED_NAMES
        or name.startswith("maven-metadata") and name.endswith(".xml")
        or any(name.endswith(suffix) for suffix in IGNORED_SUFFIXES)
    )


def generate_entries(repository: Path) -> list[dict[str, str]]:
    if not repository.is_dir():
        raise RuntimeError(f"Maven repository does not exist: {repository}")

    entries = []
    for path in sorted(repository.rglob("*")):
        if not path.is_file() or ignored_file(path):
            continue
        if path.is_symlink():
            raise RuntimeError(f"Refusing symlink in Maven repository: {path}")

        relative = path.relative_to(repository).as_posix()
        parts = relative.split("/")
        if any(part in ("", ".", "..") for part in parts):
            raise RuntimeError(f"Invalid Maven artifact path: {relative}")

        parent = PurePosixPath(relative).parent
        destination = "maven-repository"
        if str(parent) != ".":
            destination += "/" + parent.as_posix()

        entries.append({
            "type": "file",
            "url": CENTRAL_BASE + quote(relative, safe="/-._~"),
            "sha256": sha256(path),
            "dest": destination,
        })

    entries.sort(key=lambda entry: entry["url"])
    if not entries:
        raise RuntimeError(f"No Maven artifact files found in {repository}")
    if len({entry["url"] for entry in entries}) != len(entries):
        raise RuntimeError("Duplicate artifact URLs found in Maven repository")
    return entries


def validate_entries(entries: object) -> list[dict[str, str]]:
    if not isinstance(entries, list) or not entries:
        raise RuntimeError("maven-sources.json must contain a non-empty JSON array")

    validated = []
    seen_urls = set()
    seen_destinations = set()

    for index, entry in enumerate(entries):
        if not isinstance(entry, dict) or set(entry) != {"type", "url", "sha256", "dest"}:
            raise RuntimeError(f"Entry {index + 1} must contain exactly type, url, sha256 and dest")
        if entry["type"] != "file":
            raise RuntimeError(f"Entry {index + 1}: unsupported source type {entry['type']!r}")
        if not isinstance(entry["url"], str) or not entry["url"].startswith(CENTRAL_BASE):
            raise RuntimeError(f"Entry {index + 1}: URL must use Maven Central")
        if not isinstance(entry["sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", entry["sha256"]):
            raise RuntimeError(f"Entry {index + 1}: invalid SHA-256")
        if not isinstance(entry["dest"], str) or not entry["dest"].startswith("maven-repository/"):
            raise RuntimeError(f"Entry {index + 1}: invalid destination")

        parsed = urlsplit(entry["url"])
        if parsed.query or parsed.fragment or not parsed.path.startswith("/maven2/"):
            raise RuntimeError(f"Entry {index + 1}: invalid Maven Central URL")
        relative = unquote(parsed.path[len("/maven2/"):])
        parts = relative.split("/")
        if (
            parsed.scheme != "https"
            or parsed.netloc != "repo.maven.apache.org"
            or any(part in ("", ".", "..") for part in parts)
            or ignored_file(Path(parts[-1]))
        ):
            raise RuntimeError(f"Entry {index + 1}: invalid Maven artifact path")

        parent = PurePosixPath(relative).parent
        expected_dest = "maven-repository"
        if str(parent) != ".":
            expected_dest += "/" + parent.as_posix()
        if entry["dest"] != expected_dest:
            raise RuntimeError(f"Entry {index + 1}: dest must be {expected_dest!r}")

        destination = entry["dest"] + "/" + parts[-1]
        if entry["url"] in seen_urls or destination in seen_destinations:
            raise RuntimeError(f"Entry {index + 1}: duplicate URL or destination")
        seen_urls.add(entry["url"])
        seen_destinations.add(destination)
        validated.append(entry)

    return validated


def read_manifest(path: Path) -> list[dict[str, str]]:
    try:
        return validate_entries(json.loads(path.read_text(encoding="utf-8")))
    except (OSError, json.JSONDecodeError) as error:
        raise RuntimeError(f"Cannot read {path}: {error}") from error


def write_manifest(path: Path, entries: list[dict[str, str]]) -> None:
    descriptor, temporary_name = tempfile.mkstemp(prefix=path.name + ".", dir=path.parent)
    temporary = Path(temporary_name)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as stream:
            stream.write("[\n")
            for index, entry in enumerate(entries):
                suffix = "," if index + 1 < len(entries) else ""
                stream.write("  " + json.dumps(entry, ensure_ascii=False, separators=(",", ":")) + suffix + "\n")
            stream.write("]\n")
        mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else 0o644
        os.chmod(temporary, mode)
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def dependency_plugin_version(pom: Path) -> str:
    import xml.etree.ElementTree as ET

    namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
    try:
        root = ET.parse(pom).getroot()
    except (OSError, ET.ParseError) as error:
        raise RuntimeError(f"Cannot parse {pom}: {error}") from error

    for plugin in root.findall("./m:build/m:plugins/m:plugin", namespace):
        group = plugin.findtext("m:groupId", default="org.apache.maven.plugins", namespaces=namespace)
        artifact = plugin.findtext("m:artifactId", default="", namespaces=namespace)
        if group == "org.apache.maven.plugins" and artifact == "maven-dependency-plugin":
            version = plugin.findtext("m:version", default="", namespaces=namespace).strip()
            if version and not version.startswith("$" + "{"):
                return version
            raise RuntimeError("maven-dependency-plugin must have an explicit version in pom.xml")
    raise RuntimeError("pom.xml must declare a versioned maven-dependency-plugin")


def resolve_repository(root: Path, maven: str, repository: Path) -> None:
    version = dependency_plugin_version(root / "pom.xml")
    command = [
        maven, "-B", "-ntp", "-f", str(root / "pom.xml"), "-Pdistribution",
        f"-Dmaven.repo.local={repository}",
        f"{DEPENDENCY_PLUGIN}:{version}:go-offline",
    ]
    print("Resolving Maven dependencies into a clean temporary repository...", flush=True)
    subprocess.run(command, cwd=root, check=True)


def compare_entries(current: list[dict[str, str]], generated: list[dict[str, str]]) -> bool:
    current_by_url = {entry["url"]: entry for entry in current}
    generated_by_url = {entry["url"]: entry for entry in generated}
    missing = sorted(set(generated_by_url) - set(current_by_url))
    obsolete = sorted(set(current_by_url) - set(generated_by_url))
    changed = sorted(
        url for url in set(current_by_url) & set(generated_by_url)
        if current_by_url[url] != generated_by_url[url]
    )

    if not (missing or obsolete or changed):
        print(f"maven-sources.json is up to date ({len(generated)} files).")
        return True

    print("maven-sources.json is out of date:")
    print(f"  missing entries: {len(missing)}")
    print(f"  obsolete entries: {len(obsolete)}")
    print(f"  changed entries: {len(changed)}")
    if missing:
        print("  first missing: " + missing[0])
    if obsolete:
        print("  first obsolete: " + obsolete[0])
    if changed:
        print("  first changed: " + changed[0])
    return False


def main() -> int:
    root = project_root()
    manifest = root / "packaging/linux/maven-sources.json"

    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--check", action="store_true", help="resolve dependencies and fail if the manifest is stale")
    modes.add_argument("--validate", action="store_true", help="validate the committed manifest without resolving dependencies")
    parser.add_argument("--repository", type=Path, help="use an existing Maven local repository instead of resolving a clean one")
    parser.add_argument("--maven", default=os.environ.get("MAVEN", "mvn"), help="Maven executable (default: mvn or $MAVEN)")
    args = parser.parse_args()

    try:
        if args.validate:
            if args.repository:
                parser.error("--repository cannot be combined with --validate")
            entries = read_manifest(manifest)
            print(f"maven-sources.json is valid ({len(entries)} files).")
            return 0

        try:
            current = read_manifest(manifest)
        except RuntimeError:
            if args.check:
                raise
            current = None
            print("Existing manifest is invalid; regenerating it.", file=sys.stderr)

        if args.repository:
            generated = generate_entries(args.repository.resolve())
            if args.check:
                return 0 if compare_entries(current, generated) else 1
            if current == generated:
                print(f"maven-sources.json is already up to date ({len(generated)} files).")
            else:
                write_manifest(manifest, generated)
                print(f"Updated {manifest.relative_to(root)} ({len(generated)} files).")
            return 0

        with tempfile.TemporaryDirectory(prefix="sencentra-maven-repository-") as temporary:
            repository = Path(temporary)
            resolve_repository(root, args.maven, repository)
            generated = generate_entries(repository)

        if args.check:
            return 0 if compare_entries(current, generated) else 1
        if current == generated:
            print(f"maven-sources.json is already up to date ({len(generated)} files).")
        else:
            write_manifest(manifest, generated)
            print(f"Updated {manifest.relative_to(root)} ({len(generated)} files).")
        return 0
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
