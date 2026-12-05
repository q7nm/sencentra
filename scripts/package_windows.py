#!/usr/bin/env python3
"""Build the same Windows x64 installer on Windows or Linux."""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import platform
import re
import shutil
import ssl
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from package_desktop import ROOT, DIST, build_jar, export_package_icons, merge, publish, resources, run

REPO = "https://repo.msys2.org/mingw/ucrt64/"
# Official MSYS2 mirrorlist.mingw entries. Prefer the last working mirror.
MSYS2_MIRRORS = [
    REPO,
    "https://mirror.msys2.org/mingw/ucrt64/",
    "https://mirror.accum.se/mirror/msys2.org/mingw/ucrt64/",
    "https://ftp.nluug.nl/pub/os/windows/msys2/builds/mingw/ucrt64/",
    "https://mirror.selfnet.de/msys2/mingw/ucrt64/",
]
PREFIX = "mingw-w64-ucrt-x86_64-"
ROOT_PACKAGES = [PREFIX + name for name in ("gtk4", "libadwaita", "adwaita-icon-theme",
                                             "shared-mime-info", "gdk-pixbuf2", "librsvg")]
TEMURIN = ("https://api.adoptium.net/v3/assets/latest/25/hotspot"
           "?architecture=x64&image_type=jre&os=windows&vendor=eclipse")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def fetch(url, destination, expected=None):
    if expected and not re.fullmatch(r"[a-fA-F0-9]{64}", expected):
        raise RuntimeError("Missing or invalid upstream SHA-256")
    if expected and destination.is_file() and sha256(destination) == expected.lower():
        print("Cached:", destination.name, flush=True)
        return destination
    if urllib.parse.urlsplit(url).scheme != "https":
        raise RuntimeError("HTTPS download required")
    destination.parent.mkdir(parents=True, exist_ok=True)
    is_msys2 = url.startswith(REPO)
    mirrors = list(MSYS2_MIRRORS) if is_msys2 else [None] * 4
    attempts = len(mirrors)
    for attempt, mirror in enumerate(mirrors, 1):
        source = mirror + url[len(REPO):] if mirror else url
        print(f"Download [{attempt}/{attempts}]: {source}", flush=True)
        partial = None
        try:
            with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as tmp:
                partial = Path(tmp.name)
                request = urllib.request.Request(source, headers={"User-Agent": "Sencentra-Windows-builder/1"})
                with urllib.request.urlopen(request, timeout=30 if is_msys2 else 60) as response:
                    if urllib.parse.urlsplit(response.geturl()).scheme != "https":
                        raise RuntimeError("Non-HTTPS redirect")
                    shutil.copyfileobj(response, tmp)
                    length = response.headers.get("Content-Length")
                    if length is not None and tmp.tell() != int(length):
                        raise http.client.IncompleteRead(b"", int(length) - tmp.tell())
            if expected and sha256(partial) != expected.lower():
                raise RuntimeError("SHA-256 mismatch: " + destination.name)
            partial.replace(destination)
            if mirror:
                MSYS2_MIRRORS.remove(mirror)
                MSYS2_MIRRORS.insert(0, mirror)
            return destination
        except (urllib.error.URLError, TimeoutError, ConnectionError, http.client.IncompleteRead) as exc:
            retryable = (408, 429, 500, 502, 503, 504)
            if is_msys2:
                retryable += (404, 410)
            if isinstance(exc, urllib.error.HTTPError) and exc.code not in retryable:
                raise
            if isinstance(exc, urllib.error.URLError) and isinstance(exc.reason, ssl.SSLCertVerificationError):
                raise
            if attempt == attempts:
                raise RuntimeError(f"Download failed after {attempts} attempts: {url}") from exc
            delay = 1 if is_msys2 else 2 ** attempt
            print(f"Download failed: {exc}; "
                  f"{'trying next mirror' if is_msys2 else 'retrying'} in {delay}s", flush=True)
        finally:
            if partial is not None:
                partial.unlink(missing_ok=True)
        time.sleep(delay)


def fields(text):
    result = {}
    key = None
    for line in text.splitlines():
        if line.startswith("%") and line.endswith("%"):
            key = line[1:-1]
            result[key] = []
        elif not line:
            key = None
        elif key is not None:
            result[key].append(line)
    return result


def dep_name(dependency):
    return re.split(r"[<>=]", dependency, maxsplit=1)[0]


def resolve_packages(db, roots):
    packages = {}
    providers = {}
    for desc in sorted(db.glob("*/desc")):
        data = fields(desc.read_text(encoding="utf-8"))
        name = data["NAME"][0]
        if name in packages:
            raise RuntimeError("Duplicate MSYS2 package: " + name)
        packages[name] = data
        for provide in data.get("PROVIDES", []):
            providers.setdefault(dep_name(provide), []).append(name)
    order = []
    visited = set()

    def visit(dependency):
        requested = dep_name(dependency)
        name = requested
        if name not in packages:
            alternatives = sorted(set(providers.get(name, [])))
            if len(alternatives) != 1:
                raise RuntimeError(f"Unresolved/ambiguous MSYS2 dependency {dependency}: {alternatives}")
            name = alternatives[0]
        if not name.startswith(PREFIX):
            raise RuntimeError("Unexpected non-UCRT64 dependency: " + name)
        constraint = dependency[len(requested):]
        if requested == name and constraint.startswith("="):
            if packages[name]["VERSION"][0] != constraint[1:]:
                raise RuntimeError(f"Inconsistent repository version: {dependency}")
        if requested == name and constraint and shutil.which("vercmp"):
            operator, required_version = re.fullmatch(r"(<=|>=|=|<|>)(.+)", constraint).groups()
            comparison = int(run("vercmp", packages[name]["VERSION"][0], required_version,
                                 capture=True).strip())
            if not {"<": comparison < 0, "<=": comparison <= 0, "=": comparison == 0,
                    ">": comparison > 0, ">=": comparison >= 0}[operator]:
                raise RuntimeError(f"Inconsistent repository version: {dependency}")
        if name in visited:
            return
        visited.add(name)
        for required in packages[name].get("DEPENDS", []):
            visit(required)
        order.append(packages[name])

    for root in roots:
        visit(root)
    return order


def unpack_windows_gtk(work, cache, keyring, tar):
    index = fetch(REPO + "ucrt64.db", cache / "ucrt64.db")
    db = work / "msys-db"
    db.mkdir()
    run(tar, "-xf", index, "-C", db)
    packages = resolve_packages(db, ROOT_PACKAGES)
    prefix = work / "msys" / "ucrt64"
    prefix.mkdir(parents=True)
    manifest = []
    for data in packages:
        name, version = data["NAME"][0], data["VERSION"][0]
        filename, digest = data["FILENAME"][0], data["SHA256SUM"][0]
        if Path(filename).name != filename or not filename.startswith(name + "-"):
            raise RuntimeError("Invalid MSYS2 archive filename")
        url = REPO + urllib.parse.quote(filename)
        archive = fetch(url, cache / "packages" / filename, digest)
        if keyring:
            sig = fetch(url + ".sig", cache / "packages" / (filename + ".sig"))
            run("gpgv", "--keyring", keyring, sig, archive)
        with tempfile.TemporaryDirectory(dir=work) as temporary:
            stage = Path(temporary)
            run(tar, "-xf", archive, "-C", stage)
            if (stage / "ucrt64").is_dir():
                shutil.copytree(stage / "ucrt64", prefix, dirs_exist_ok=True, symlinks=True)
            elif any(path.name not in (".PKGINFO", ".BUILDINFO", ".MTREE", ".INSTALL", "usr")
                     for path in stage.iterdir()):
                raise RuntimeError("Unexpected package outside UCRT64 prefix: " + name)
        manifest.append(f"{name} {version} {digest} {url}")
    return prefix, "\n".join(manifest) + "\n"


def install_java(work, cache, supplied):
    if supplied:
        home = supplied.resolve(strict=True)
        if not (home / "bin/java.exe").is_file() or not (home / "bin/javaw.exe").is_file():
            raise RuntimeError("--java-home must contain Windows java.exe and javaw.exe")
        return home, "User-supplied Windows Java runtime\n"
    metadata = fetch(TEMURIN, cache / "temurin-25.json")
    assets = json.loads(metadata.read_text(encoding="utf-8"))
    choices = [item["binary"]["package"] for item in assets
               if item["binary"]["package"]["name"].endswith(".zip")]
    if not choices:
        raise RuntimeError("No Windows x64 Temurin 25 JRE ZIP found")
    package = choices[0]
    name = package["name"]
    if Path(name).name != name:
        raise RuntimeError("Invalid Temurin archive name")
    archive = fetch(package["link"], cache / "java" / name, package["checksum"])
    target = work / "java"
    target.mkdir()
    with zipfile.ZipFile(archive) as source:
        source.extractall(target)
    candidates = [p.parent.parent for p in target.glob("*/bin/javaw.exe")
                  if (p.parent / "java.exe").is_file()]
    if len(candidates) != 1:
        raise RuntimeError("Unexpected Windows JRE layout")
    return candidates[0], f"{name} {package['checksum']} {package['link']}\n"


def prepare_gtk(prefix, gtk, notices):
    target = gtk / "bin"
    target.mkdir(parents=True)
    for dll in (prefix / "bin").glob("*.dll"):
        verify_pe64(dll)
        shutil.copy2(dll, target / dll.name)
    for name in ("libgtk-4-1.dll", "libadwaita-1-0.dll"):
        if not (target / name).is_file():
            raise RuntimeError("Missing Windows library: " + name)
    resources(prefix, gtk)
    merge(prefix / "etc/fonts", gtk / "etc/fonts")
    merge(prefix / "lib/girepository-1.0", gtk / "lib/girepository-1.0")
    merge(prefix / "share/licenses", notices / "msys2")
    loaders = Path("lib/gdk-pixbuf-2.0/2.10.0/loaders")
    modules = sorted((prefix / loaders).glob("*.dll"))
    if not any("svg" in module.name.lower() for module in modules):
        raise RuntimeError("Missing Windows SVG pixbuf loader")
    (gtk / loaders).mkdir(parents=True)
    for module in modules:
        verify_pe64(module)
        shutil.copy2(module, gtk / loaders / module.name)
    for relative in ("share/glib-2.0/schemas/gschemas.compiled", "share/mime/mime.cache"):
        path = gtk / relative
        if not path.parent.is_dir():
            raise RuntimeError("Missing GTK resources: " + str(path.parent))
        path.unlink(missing_ok=True)
    for tool in ("glib-compile-schemas.exe", "update-mime-database.exe", "gdk-pixbuf-query-loaders.exe"):
        source = prefix / "bin" / tool
        verify_pe64(source)
        shutil.copy2(source, target / tool)


def verify_pe64(executable):
    with executable.open("rb") as stream:
        if stream.read(2) != b"MZ":
            raise RuntimeError("Not a Windows executable: " + str(executable))
        stream.seek(0x3c)
        offset = int.from_bytes(stream.read(4), "little")
        stream.seek(offset)
        if stream.read(4) != b"PE\x00\x00" or stream.read(2) != b"\x64\x86":
            raise RuntimeError("Not a Windows x64 executable: " + str(executable))


def verify_runtime(home):
    release = (home / "release").read_text(encoding="utf-8")
    if not re.search(r'^JAVA_VERSION="25(?:[.+"]|$)', release, re.M):
        raise RuntimeError("Bundled runtime must be Java 25")
    for name in ("java.exe", "javaw.exe"):
        verify_pe64(home / "bin" / name)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=Path.home() / ".cache/sencentra-windows")
    parser.add_argument("--gtk-prefix", type=Path, help="Reuse a verified MSYS2 UCRT64 prefix")
    parser.add_argument("--java-home", type=Path, help="Reuse a verified Windows x64 Java 25 runtime")
    parser.add_argument("--msys2-keyring", type=Path, help="Trusted MSYS2 GPG keyring for package signatures")
    args = parser.parse_args(argv)
    if platform.system() not in ("Windows", "Linux") or platform.machine().lower() not in ("x86_64", "amd64"):
        parser.error("Windows or Linux x64 required")
    native = sys.platform == "win32"
    if not native and os.geteuid() == 0:
        parser.error("Run as a regular user, not root")
    if native and not args.gtk_prefix and os.environ.get("SENCENTRA_GTK_PREFIX"):
        args.gtk_prefix = Path(os.environ["SENCENTRA_GTK_PREFIX"])
    if args.gtk_prefix and args.msys2_keyring:
        parser.error("--msys2-keyring applies only to downloaded packages")
    compiler_prefix = "" if native else "x86_64-w64-mingw32-"
    gcc, windres = (compiler_prefix + name for name in ("gcc", "windres"))
    required = ["git", gcc, windres, "makensis"]
    tar = shutil.which("bsdtar") or (shutil.which("tar.exe") if native else None)
    if not args.gtk_prefix and not tar:
        parser.error("Install bsdtar (or provide --gtk-prefix)")
    if args.msys2_keyring:
        required.append("gpgv")
    missing = [name for name in required if not shutil.which(name)]
    if missing:
        parser.error("Missing tools: " + ", ".join(missing))
    if "x86_64-w64-mingw32" not in run(gcc, "-dumpmachine", capture=True):
        parser.error("An x64 MinGW compiler is required")
    cache = args.cache.expanduser().resolve()
    if cache.is_relative_to(ROOT / "target"):
        parser.error("Cache must be outside target/")
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="sencentra-windows-build-", dir=cache) as directory:
        build_windows(args, cache, Path(directory), gcc, windres, tar)


def build_windows(args, cache, work, gcc, windres, tar):
    jar = build_jar(work)
    sha = run("git", "rev-parse", "HEAD", capture=True).strip()
    dirty = bool(run("git", "status", "--porcelain", capture=True).strip())
    version = jar.stem.removeprefix("sencentra-")
    name = f"Sencentra-{version}-{sha[:12]}" + ("-dirty" if dirty else "") + "-windows-x64"
    bundle = work / "bundle"
    notices = bundle / "notices"
    notices.mkdir(parents=True)
    runtime, java_info = install_java(work, cache, args.java_home)
    verify_runtime(runtime)
    shutil.copytree(runtime, bundle / "runtime")
    if args.gtk_prefix:
        prefix = args.gtk_prefix.resolve(strict=True)
        manifest = "User-supplied MSYS2 UCRT64 prefix\n"
        pacman = prefix.parent / "usr/bin/pacman.exe"
        if sys.platform == "win32" and pacman.is_file():
            manifest += run(pacman, "-Q", capture=True)
    else:
        keyring = args.msys2_keyring.resolve(strict=True) if args.msys2_keyring else None
        prefix, manifest = unpack_windows_gtk(work, cache, keyring, tar)
    prepare_gtk(prefix, bundle / "gtk", notices)
    shutil.copy2(jar, bundle / "Sencentra.jar")
    shutil.copy2(ROOT / "LICENSE", notices / "Sencentra-LICENSE.txt")
    shutil.copy2(ROOT / "packaging/README.md", notices / "README.md")
    (notices / "msys2-packages.txt").write_text(manifest, encoding="utf-8")
    (notices / "java-runtime.txt").write_text(java_info, encoding="utf-8")
    (notices / "BUILD.txt").write_text(
        f"Sencentra {version}\nCommit: {sha}\nDirty: {dirty}\nPlatform: windows/x64\n"
        f"Source: https://github.com/q7nm/sencentra/tree/{sha}\n", encoding="utf-8")
    icon = export_package_icons(work / "icons", "windows", prefix)
    resource = icon.parent / "sencentra-icon.rc"
    resource.write_text('1 ICON "Sencentra.ico"\n', encoding="ascii")
    resource_object = icon.parent / "sencentra-icon.o"
    run(windres, "-i", resource.name, "-O", "coff", "-o", resource_object.name, cwd=icon.parent)
    launcher = bundle / "Sencentra.exe"
    run(gcc, "-municode", "-mwindows", "-Os", "-s", "-static-libgcc",
        ROOT / "packaging/windows/launcher.c", resource_object, "-o", launcher)
    verify_pe64(launcher)
    candidate = work / (name + ".exe")
    flag = "/" if sys.platform == "win32" else "-"
    run("makensis", flag + "V2", flag + "DBUNDLE=" + str(bundle), flag + "DOUTPUT=" + str(candidate),
        flag + "DAPP_ICON=" + str(icon), ROOT / "packaging/windows/installer.nsi", timeout=1800)
    publish(candidate, DIST / candidate.name)


if __name__ == "__main__":
    main()
