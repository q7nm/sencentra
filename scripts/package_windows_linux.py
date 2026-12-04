#!/usr/bin/env python3
"""Build a self-contained Windows x64 NSIS installer from Linux."""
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
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from package_desktop import ROOT, export_package_icons, verify_jar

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


def run(*args, env=None, capture=False, cwd=ROOT, timeout=1800):
    args = [str(x) for x in args]
    print("+", subprocess.list2cmdline(args), flush=True)
    return subprocess.run(args, cwd=cwd, env=env, check=True, timeout=timeout,
                          text=True, stdout=subprocess.PIPE if capture else None).stdout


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


def unpack_windows_gtk(work, cache, keyring):
    index = fetch(REPO + "ucrt64.db", cache / "ucrt64.db")
    db = work / "msys-db"
    db.mkdir()
    run("bsdtar", "-xf", index, "-C", db)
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
            run("bsdtar", "-xf", archive, "-C", stage)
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


def merge(source, target):
    if source.is_dir():
        shutil.copytree(source, target, dirs_exist_ok=True, ignore_dangling_symlinks=True)


def winpath(path, env):
    value = run("winepath", "-w", Path(path).resolve(), env=env, capture=True).strip()
    if not value:
        raise RuntimeError("winepath returned an empty path")
    return value


def wine_run(exe, args, env, capture=False, timeout=180):
    if not exe.is_file():
        raise RuntimeError("Missing Windows tool: " + str(exe))
    return run("wine", exe, *args, env=env, capture=capture, timeout=timeout)


def prepare_gtk(prefix, gtk, notices, env):
    target = gtk / "bin"
    target.mkdir(parents=True)
    for dll in (prefix / "bin").glob("*.dll"):
        shutil.copy2(dll, target / dll.name)
    if not (target / "libgtk-4-1.dll").is_file():
        raise RuntimeError("Missing Windows GTK4 DLL")
    if not (target / "libadwaita-1-0.dll").is_file():
        raise RuntimeError("Missing Windows Libadwaita DLL")
    for name in ("glib-2.0/schemas", "icons/Adwaita", "icons/hicolor", "mime", "gtk-4.0", "themes"):
        merge(prefix / "share" / name, gtk / "share" / name)
    merge(prefix / "etc/fonts", gtk / "etc/fonts")
    merge(prefix / "lib/girepository-1.0", gtk / "lib/girepository-1.0")
    merge(prefix / "share/licenses", notices / "msys2")
    modules = []
    for source in sorted((prefix / "lib").glob("gdk-pixbuf-2.0/*/loaders/*.dll")):
        dest = gtk / source.relative_to(prefix)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, dest)
        modules.append(dest)
    tools_env = dict(env, WINEPATH=winpath(target, env))
    schemas = gtk / "share/glib-2.0/schemas"
    if schemas.is_dir():
        wine_run(prefix / "bin/glib-compile-schemas.exe", [winpath(schemas, env)], tools_env)
        if not (schemas / "gschemas.compiled").is_file():
            raise RuntimeError("Missing compiled GSettings schemas")
    mime = gtk / "share/mime"
    if mime.is_dir():
        wine_run(prefix / "bin/update-mime-database.exe", [winpath(mime, env)], tools_env)
    if modules:
        output = wine_run(prefix / "bin/gdk-pixbuf-query-loaders.exe",
                          [winpath(module, env) for module in modules], tools_env, capture=True)
        by_name = {module.name.lower(): module.relative_to(gtk).as_posix() for module in modules}
        lines = []
        for line in output.splitlines():
            if line.startswith('"') and line.endswith('"'):
                path = line[1:-1].replace("\\\\", "/").replace("\\", "/")
                name = path.rsplit("/", 1)[-1].lower()
                if name in by_name:
                    line = '"@SENCENTRA_GTK@/' + by_name[name] + '"'
            if not line.startswith("#"):
                lines.append(line)
        template = "\n".join(lines) + "\n"
        if template.count("@SENCENTRA_GTK@") != len(modules):
            raise RuntimeError("Incomplete Windows GdkPixbuf loader cache")
        (gtk / "loaders.cache.in").write_text(template, encoding="utf-8")


def verify_runtime(home):
    release = (home / "release").read_text(encoding="utf-8")
    if not re.search(r'^JAVA_VERSION="25(?:[.+"]|$)', release, re.M):
        raise RuntimeError("Bundled runtime must be Java 25")
    if not (home / "bin/java.exe").is_file() or not (home / "bin/javaw.exe").is_file():
        raise RuntimeError("Bundled Windows runtime has no launchers")
    for executable in (home / "bin/java.exe", home / "bin/javaw.exe"):
        with executable.open("rb") as stream:
            if stream.read(2) != b"MZ":
                raise RuntimeError("Not a Windows executable: " + str(executable))
            stream.seek(0x3c)
            offset = int.from_bytes(stream.read(4), "little")
            stream.seek(offset)
            if stream.read(4) != b"PE\x00\x00" or stream.read(2) != b"\x64\x86":
                raise RuntimeError("Not a Windows x64 executable: " + str(executable))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=Path.home() / ".cache/sencentra-windows-cross")
    parser.add_argument("--gtk-prefix", type=Path, help="Reuse an already extracted MSYS2 UCRT64 prefix")
    parser.add_argument("--java-home", type=Path, help="Reuse an extracted Windows x64 Java 25 runtime")
    parser.add_argument("--msys2-keyring", type=Path, help="Trusted MSYS2 GPG keyring for package signatures")
    parser.add_argument("--skip-wine-smoke", action="store_true",
                        help="Skip runtime smoke only (still generate GTK caches under Wine)")
    args = parser.parse_args()
    if platform.system() != "Linux" or platform.machine().lower() not in ("x86_64", "amd64"):
        parser.error("Linux x86_64 required")
    if os.geteuid() == 0:
        parser.error("Run as a regular user, not root")
    required = ["mvn", "git", "wine", "winepath", "x86_64-w64-mingw32-gcc",
                "x86_64-w64-mingw32-windres"]
    if not args.gtk_prefix:
        required.append("bsdtar")
    if args.msys2_keyring:
        required.append("gpgv")
    if args.gtk_prefix and args.msys2_keyring:
        parser.error("--msys2-keyring applies only to downloaded packages")
    makensis = next((name for name in ("makensis", "x86_64-w64-mingw32-makensis")
                     if shutil.which(name)), None)
    if not makensis:
        required.append("makensis")
    missing = [name for name in required if not shutil.which(name)]
    if missing:
        parser.error("Missing tools: " + ", ".join(missing))
    cache = args.cache.expanduser().resolve()
    cache.mkdir(parents=True, exist_ok=True)
    if cache.is_relative_to(ROOT / "target"):
        parser.error("Cache must be outside target/ (Maven clean deletes target)")
    with tempfile.TemporaryDirectory(prefix="sencentra-windows-build-", dir=cache) as directory:
        build_windows(args, cache, makensis, Path(directory))


def build_windows(args, cache, makensis, work):
    # Render on the Linux build host, not with the Windows DLLs under Wine.
    icon = export_package_icons(work / "icons", "windows")
    resource = icon.parent / "sencentra-icon.rc"
    resource.write_text('1 ICON "Sencentra.ico"\n', encoding="ascii")
    resource_object = icon.parent / "sencentra-icon.o"
    run("x86_64-w64-mingw32-windres", "-i", resource.name, "-O", "coff",
        "-o", resource_object.name, cwd=icon.parent)
    build = work / "maven"
    run("mvn", "-B", "-Dsencentra.build.directory=" + str(build), "package", "-DskipTests")
    jars = list(build.glob("sencentra-*.jar"))
    if len(jars) != 1:
        raise RuntimeError("Expected one packaged Sencentra JAR")
    verify_jar(jars[0])
    sha = run("git", "rev-parse", "HEAD", capture=True).strip()
    dirty = bool(run("git", "status", "--porcelain", "--untracked-files=no", capture=True).strip())
    version = jars[0].stem.removeprefix("sencentra-").split("-")[0]
    name = f"Sencentra-{version}-{sha[:12]}-windows-x64" + ("-dirty" if dirty else "")
    bundle = work / "bundle"
    notices = bundle / "notices"
    notices.mkdir(parents=True)
    runtime, java_info = install_java(work, cache, args.java_home)
    verify_runtime(runtime)
    shutil.copytree(runtime, bundle / "runtime")
    if args.gtk_prefix:
        prefix, manifest = args.gtk_prefix.resolve(strict=True), "User-supplied MSYS2 UCRT64 prefix\n"
    else:
        keyring = args.msys2_keyring.resolve(strict=True) if args.msys2_keyring else None
        prefix, manifest = unpack_windows_gtk(work, cache, keyring)
    env = dict(os.environ, WINEPREFIX=str(cache / "wine"), WINEARCH="win64",
               WINEDEBUG="-all", WINEDLLOVERRIDES="mscoree,mshtml=")
    env.pop("WINEPATH", None)
    prepare_gtk(prefix, bundle / "gtk", notices, env)
    shutil.copy2(jars[0], bundle / "Sencentra.jar")
    shutil.copy2(ROOT / "LICENSE", notices / "Sencentra-LICENSE.txt")
    shutil.copy2(ROOT / "packaging/README.md", notices / "README.md")
    (notices / "msys2-packages.txt").write_text(manifest, encoding="utf-8")
    (notices / "java-runtime.txt").write_text(java_info, encoding="utf-8")
    (notices / "BUILD.txt").write_text(
        f"Sencentra {version}\nCommit: {sha}\nDirty: {dirty}\nPlatform: windows/x64 (Linux cross-build)\n"
        f"Source: https://github.com/q7nm/sencentra/tree/{sha}\n", encoding="utf-8")
    run("x86_64-w64-mingw32-gcc", "-municode", "-mwindows", "-Os", "-s", "-static-libgcc",
        ROOT / "packaging/windows/launcher.c", resource_object, "-o", bundle / "Sencentra.exe")
    if not args.skip_wine_smoke:
        marker = work / "wine-check.ok"
        smoke_env = dict(env, SENCENTRA_PACKAGE_CHECK_MARKER=winpath(marker, env))
        for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "GTK_PATH",
                    "GI_TYPELIB_PATH", "GDK_PIXBUF_MODULE_FILE", "GDK_PIXBUF_MODULEDIR",
                    "GTK_DATA_PREFIX", "GTK_EXE_PREFIX", "GSETTINGS_SCHEMA_DIR"):
            smoke_env.pop(key, None)
        wine_run(bundle / "runtime/bin/java.exe",
                 ["-Dsencentra.bundle.root=" + winpath(bundle, env), "-jar",
                  winpath(bundle / "Sencentra.jar", env), "--package-check"], smoke_env)
        if not marker.is_file():
            raise RuntimeError("Windows runtime smoke check did not complete under Wine")
    else:
        print("WARNING: Windows runtime smoke check skipped; test on Windows before distribution.")
    dist = ROOT / "dist/windows-cross"
    dist.mkdir(parents=True, exist_ok=True)
    output = dist / (name + ".exe")
    candidate = work / (name + ".exe")
    run(makensis, "-V2", "-DBUNDLE=" + str(bundle), "-DOUTPUT=" + str(candidate),
        "-DAPP_ICON=" + str(icon),
        ROOT / "packaging/windows/installer.nsi")
    if not candidate.is_file() or candidate.stat().st_size == 0:
        raise RuntimeError("Installer not produced")
    shutil.copy2(candidate, output)
    (dist / (output.name + ".sha256")).write_text(f"{sha256(output)}  {output.name}\n", encoding="ascii")
    print("Installer:", output)


if __name__ == "__main__":
    main()
