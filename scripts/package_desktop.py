#!/usr/bin/env python3
"""Native desktop distribution. Run on the target OS, after mvn clean package."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
WORK = ROOT / "target" / "desktop-package"
DIST = ROOT / "dist"
INPUT = WORK / "input"
GTK = INPUT / "gtk"
NOTICE = INPUT / "notices"


def run(*args, capture=False, env=None, timeout=600):
    args = [str(x) for x in args]
    print("+", subprocess.list2cmdline(args), flush=True)
    return subprocess.run(args, cwd=ROOT, check=True, env=env, timeout=timeout,
                          text=True, stdout=subprocess.PIPE if capture else None).stdout


def export_package_icons(output, platform):
    """Render from canonical SVG in this build's private staging directory."""
    env = dict(os.environ)
    if sys.platform == "win32":
        # CairoSVG uses cairocffi; Windows Python needs an explicit DLL search directory.
        prefix = Path(env["SENCENTRA_GTK_PREFIX"]).resolve()
        directory = str(prefix / "bin")
        previous = env.get("CAIROCFFI_DLL_DIRECTORIES")
        env["CAIROCFFI_DLL_DIRECTORIES"] = directory + (os.pathsep + previous if previous else "")
        env["PATH"] = directory + os.pathsep + env.get("PATH", "")
    elif sys.platform == "darwin":
        # Homebrew's Cairo may live outside the system library search path on ARM.
        cairo = Path(run("brew", "--prefix", "cairo", capture=True).strip()) / "lib"
        previous = env.get("DYLD_FALLBACK_LIBRARY_PATH")
        env["DYLD_FALLBACK_LIBRARY_PATH"] = str(cairo) + (os.pathsep + previous if previous else "")
    run(sys.executable, ROOT / "scripts/export_icons.py", "--output", output, env=env)
    icon = {
        "linux": output / "hicolor/256x256/apps/io.github.q7nm.sencentra.png",
        "windows": output / "native/Sencentra.ico",
        "macos": output / "native/Sencentra.icns",
    }[platform]
    if not icon.is_file() or icon.stat().st_size == 0:
        raise RuntimeError("Application icon export failed: " + str(icon))
    return icon


def java_tool(name):
    return Path(os.environ["JAVA_HOME"]) / "bin" / (name + (".exe" if os.name == "nt" else ""))


def merge(src, dst):
    if src.is_dir():
        shutil.copytree(src, dst, dirs_exist_ok=True, ignore_dangling_symlinks=True)


def resources(prefix):
    for name in ("glib-2.0/schemas", "icons/Adwaita", "icons/hicolor", "mime", "gtk-4.0", "themes"):
        merge(prefix / "share" / name, GTK / "share" / name)


def loader_modules(prefix):
    result = []
    lib = prefix / "lib"
    for src in lib.glob("gdk-pixbuf-2.0/*/loaders/*"):
        if src.is_file() and src.suffix in (".dll", ".so", ".dylib"):
            dst = GTK / src.relative_to(prefix)
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
            result.append((src, dst))
    return result


def cache_template(query, modules, env=None):
    if not modules:
        return
    if not query or not Path(query).is_file():
        raise RuntimeError("gdk-pixbuf-query-loaders is missing")
    output = run(query, *(src for src, _ in modules), capture=True, env=env)
    by_name = {src.name: dst.relative_to(GTK).as_posix() for src, dst in modules}
    result = []
    for line in output.splitlines():
        # A cache entry starts with the quoted module filename. Other quoted
        # lines describe its formats, not paths.
        if line.startswith('"') and line.endswith('"'):
            value = line[1:-1].replace("\\\\", "/").replace("\\", "/")
            name = value.rsplit("/", 1)[-1]
            if name in by_name:
                line = '"@SENCENTRA_GTK@/' + by_name[name] + '"'
        if not line.startswith("#"):
            result.append(line)
    template = "\n".join(result) + "\n"
    if template.count("@SENCENTRA_GTK@") != len(modules):
        raise RuntimeError("Incomplete GdkPixbuf cache")
    (GTK / "loaders.cache.in").write_text(template, encoding="utf-8")


def windows_gtk():
    prefix = Path(os.environ["SENCENTRA_GTK_PREFIX"]).resolve()
    target = GTK / "bin"
    target.mkdir(parents=True)
    for dll in (prefix / "bin").glob("*.dll"):
        shutil.copy2(dll, target / dll.name)
    if not (target / "libgtk-4-1.dll").exists():
        raise RuntimeError("MSYS2 UCRT64 GTK not found")
    if not (target / "libadwaita-1-0.dll").exists():
        raise RuntimeError("MSYS2 UCRT64 Libadwaita not found")
    resources(prefix)
    merge(prefix / "etc/fonts", GTK / "etc/fonts")
    modules = loader_modules(prefix)
    env = dict(os.environ, PATH=str(prefix / "bin") + os.pathsep + os.environ["PATH"])
    cache_template(prefix / "bin" / "gdk-pixbuf-query-loaders.exe", modules, env)
    compiler = prefix / "bin" / "glib-compile-schemas.exe"
    if (GTK / "share/glib-2.0/schemas").is_dir():
        run(compiler, GTK / "share/glib-2.0/schemas", env=env)
    merge(prefix / "share/licenses", NOTICE / "msys2")
    # Keep package versions and corresponding upstream source repository.
    pacman = prefix.parent / "usr/bin/pacman.exe"
    if pacman.exists():
        (NOTICE / "msys2-packages.txt").write_text(run(pacman, "-Q", capture=True), encoding="utf-8")


def brew_prefix(formula):
    return Path(run("brew", "--prefix", formula, capture=True).strip()).resolve()


def mac_gtk():
    roots = ("gtk4", "libadwaita", "adwaita-icon-theme", "shared-mime-info")
    formulas = set(roots)
    for formula in roots:
        formulas.update(run("brew", "deps", "--formula", formula, capture=True).splitlines())
    prefixes = {name: brew_prefix(name) for name in sorted(formulas)}
    lib = GTK / "lib"
    lib.mkdir(parents=True)
    queue = []
    canonical = {}
    modules = []

    def add(source):
        source = Path(source)
        real = source.resolve(strict=True)
        dst = lib / real.name
        if real.name in canonical and canonical[real.name] != real:
            raise RuntimeError("Conflicting macOS libraries: " + real.name)
        if real.name not in canonical:
            canonical[real.name] = real
            shutil.copy2(real, dst)
            dst.chmod(dst.stat().st_mode | stat.S_IWUSR)
            queue.append(dst)
        alias = lib / source.name
        if alias != dst and not alias.exists():
            alias.symlink_to(dst.name)
        return dst

    for name, prefix in prefixes.items():
        resources(prefix)
        merge(prefix / "etc/fonts", GTK / "etc/fonts")
        for file in (prefix / "lib").glob("*.dylib"):
            add(file)
        for src, dst in loader_modules(prefix):
            dst.chmod(dst.stat().st_mode | stat.S_IWUSR)
            modules.append((src, dst))
            queue.append(dst)
        license_dir = NOTICE / "homebrew" / name.replace("/", "_")
        for pattern in ("LICENSE*", "COPYING*", "COPYRIGHT*", "INSTALL_RECEIPT.json"):
            for file in prefix.glob(pattern):
                if file.is_file():
                    license_dir.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(file, license_dir / file.name)
    if not list(lib.glob("libgtk-4*.dylib")):
        raise RuntimeError("Homebrew GTK not found")
    if not list(lib.glob("libadwaita-1*.dylib")):
        raise RuntimeError("Homebrew Libadwaita not found")
    cache_template(prefixes["gdk-pixbuf"] / "bin/gdk-pixbuf-query-loaders", modules)
    if (GTK / "share/glib-2.0/schemas").is_dir():
        run(prefixes["glib"] / "bin/glib-compile-schemas", GTK / "share/glib-2.0/schemas")
    # Every linked non-system dylib is copied and its install name rewritten
    # to a path relative to the importing library, never the CI Homebrew prefix.
    system_prefixes = ("/usr/lib/", "/System/Library/", "/Library/Apple/System/Library/")
    index = 0
    while index < len(queue):
        file = queue[index]
        index += 1
        deps = run("otool", "-L", file, capture=True).splitlines()[1:]
        ident = run("otool", "-D", file, capture=True).splitlines()[1:]
        own_id = ident[0].strip() if ident else None
        changes = []
        if own_id:
            changes += ["-id", "@rpath/" + file.name]
        for line in deps:
            dep = line.strip().split(" (compatibility version", 1)[0]
            if dep == own_id or dep.startswith(system_prefixes):
                continue
            if dep.startswith("/") and Path(dep).is_file():
                dest = add(Path(dep))
            else:
                dest = lib / Path(dep).name
                if not dest.exists():
                    raise RuntimeError(f"Unresolved macOS dependency {dep} in {file.name}")
                dest = dest.resolve()
            relative = os.path.relpath(dest, file.parent)
            changes += ["-change", dep, "@loader_path/" + relative]
        if changes:
            run("install_name_tool", *changes, file)
        run("codesign", "--force", "--sign", "-", file)
    # Reject accidental absolute Homebrew dependencies before creating the DMG.
    for file in queue:
        for line in run("otool", "-L", file, capture=True).splitlines()[1:]:
            dep = line.strip().split(" (compatibility version", 1)[0]
            if dep.startswith("/") and not dep.startswith(system_prefixes):
                raise RuntimeError(f"External dependency remains: {dep}")
    merge(Path(run("brew", "--prefix", capture=True).strip()) / "etc/fonts", GTK / "etc/fonts")
    (NOTICE / "homebrew-packages.txt").write_text(
        run("brew", "list", "--versions", *sorted(formulas), capture=True), encoding="utf-8")


def linux_gtk():
    lib = GTK / "lib"
    lib.mkdir(parents=True)
    cache = {}
    for line in run("ldconfig", "-p", capture=True).splitlines():
        match = re.match(r"\s*(\S+)\s+\(.*\)\s+=>\s+(\S+)", line)
        if match:
            cache.setdefault(match[1], Path(match[2]))
    # Keep host glibc, loader and graphics-driver ABI; do not bundle a second
    # C library or GPU drivers. The portable archive is not a universal binary.
    host = re.compile(r"^(ld-linux|lib(c|m|pthread|dl|rt|resolv|util|anl|gcc_s|stdc\+\+|GL|GLX|EGL|GLESv[12]|GLdispatch|drm|gbm|vulkan)\.so)")
    queue = []
    copied = set()

    def add(name, source):
        if host.match(name) or name in copied:
            return
        copied.add(name)
        dst = lib / name
        shutil.copy2(source.resolve(strict=True), dst)
        queue.append(dst)

    for name in ("libgtk-4.so.1", "libadwaita-1.so.0", "libnotify.so.4", "libglib-2.0.so.0",
                 "libgobject-2.0.so.0", "libgio-2.0.so.0", "libgdk_pixbuf-2.0.so.0"):
        if name not in cache:
            raise RuntimeError("Missing Linux library " + name)
        add(name, cache[name])
    resources(Path("/usr"))
    modules = []
    for directory in Path("/usr/lib").glob("*/gdk-pixbuf-2.0/*/loaders"):
        for src in directory.glob("*.so"):
            dst = GTK / "lib/gdk-pixbuf-2.0" / directory.parent.name / "loaders" / src.name
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
            modules.append((src, dst))
            queue.append(dst)
    query = shutil.which("gdk-pixbuf-query-loaders")
    if query is None:
        query = next(iter(Path("/usr/lib").glob("*/gdk-pixbuf-2.0/gdk-pixbuf-query-loaders")), None)
    cache_template(query, modules)
    for file in queue:
        for line in run("ldd", file, capture=True).splitlines():
            if "=> not found" in line:
                raise RuntimeError(f"Unresolved library: {line}")
            match = re.match(r"\s*(\S+)\s+=>\s+(/\S+)", line)
            if match:
                add(match[1], Path(match[2]))
    if (GTK / "share/glib-2.0/schemas").is_dir():
        run("glib-compile-schemas", GTK / "share/glib-2.0/schemas")
    # Collect copyright files for packages owning the bundled ELF libraries.
    packages = set()
    for name in copied:
        source = cache.get(name)
        if source is None:
            continue
        for path in (source, source.resolve()):
            try:
                owner = run("dpkg-query", "-S", path, capture=True).splitlines()[0].split(": ", 1)[0]
                packages.add(owner)
                break
            except subprocess.CalledProcessError:
                continue
    for package in sorted(packages):
        name = package.split(":")[0]
        copyright_file = Path("/usr/share/doc") / name / "copyright"
        if copyright_file.is_file():
            dest = NOTICE / "debian" / name
            dest.mkdir(parents=True, exist_ok=True)
            shutil.copy2(copyright_file, dest / "copyright")
    if packages:
        (NOTICE / "debian-packages.txt").write_text(
            run("dpkg-query", "-W", *sorted(packages), capture=True), encoding="utf-8")


def clean_env(platform):
    env = dict(os.environ)
    for key in ("LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "DYLD_FALLBACK_LIBRARY_PATH",
                "GTK_PATH", "GTK_DATA_PREFIX", "GTK_EXE_PREFIX", "GI_TYPELIB_PATH",
                "GDK_PIXBUF_MODULE_FILE", "GDK_PIXBUF_MODULEDIR", "GSETTINGS_SCHEMA_DIR",
                "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        env.pop(key, None)
    if platform == "windows":
        # No MSYS2 directories available to the installed launcher.
        system = Path(env.get("SystemRoot", "C:/Windows"))
        env["PATH"] = os.pathsep.join(map(str, (system / "System32", system)))
    elif platform == "macos":
        env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
    return env


def verify_jar(jar):
    with zipfile.ZipFile(jar) as archive:
        manifest = archive.read("META-INF/MANIFEST.MF").decode()
        if "DistributionLauncher" not in manifest:
            # Manifest continuation can split the class name.
            if "DistributionLauncher" not in manifest.replace("\r\n ", ""):
                raise RuntimeError("Executable JAR manifest missing")
        for icon in (
            "icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg",
            "icons/hicolor/symbolic/apps/io.github.q7nm.sencentra-symbolic.svg",
        ):
            if archive.read(icon) != (ROOT / "data" / icon).read_bytes():
                raise RuntimeError("Embedded icon does not match source: " + icon)
        deps = [n for n in archive.namelist() if n.startswith("META-INF/sencentra-libs/") and n.endswith(".jar")]
        for required in ("gtk-", "bcprov-", "sqlite-jdbc-", "jackson-databind-",
                         "netty-common-", "netty-buffer-", "netty-resolver-", "netty-transport-4.",
                         "netty-codec-base-", "netty-handler-4.", "batik-transcoder-", "batik-bridge-"):
            if not any(Path(n).name.startswith(required) for n in deps):
                raise RuntimeError("Missing embedded dependency " + required)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--platform", required=True, choices=["linux", "windows", "macos"])
    parser.add_argument("--arch", required=True, choices=["x64", "aarch64"])
    parser.add_argument("--jar-only", action="store_true")
    args = parser.parse_args()
    if args.jar_only and args.platform != "linux":
        parser.error("--jar-only is supported for Linux")
    import platform
    machine = platform.machine().lower()
    expected = {"x64": ("x86_64", "amd64"), "aarch64": ("arm64", "aarch64")}
    if machine not in expected[args.arch]:
        raise RuntimeError(f"Runner architecture mismatch: {machine}")
    actual = {"win32": "windows", "darwin": "macos", "linux": "linux"}.get(sys.platform)
    if actual != args.platform:
        raise RuntimeError("Build on the target platform")
    if WORK.exists():
        shutil.rmtree(WORK)
    if DIST.exists():
        shutil.rmtree(DIST)
    INPUT.mkdir(parents=True)
    NOTICE.mkdir()
    DIST.mkdir()
    jars = list((ROOT / "target").glob("sencentra-*.jar"))
    if len(jars) != 1:
        raise RuntimeError("Run mvn clean package first")
    source = jars[0]
    verify_jar(source)
    version = source.stem.removeprefix("sencentra-").split("-")[0]
    number = int(os.environ.get("GITHUB_RUN_NUMBER", "1"))
    package_version = f"1.{number // 65536}.{number % 65536}"
    sha = run("git", "rev-parse", "HEAD", capture=True).strip()
    name = f"Sencentra-{version}-{sha[:12]}-{args.platform}-{args.arch}"
    jar = INPUT / "Sencentra.jar"
    shutil.copy2(source, jar)
    shutil.copy2(ROOT / "LICENSE", NOTICE / "Sencentra-LICENSE.txt")
    shutil.copy2(ROOT / "packaging/README.md", NOTICE / "README.md")
    (NOTICE / "BUILD.txt").write_text(f"Sencentra {version}\nCommit: {sha}\n"
        f"Platform: {args.platform}/{args.arch}\nPackage version: {package_version}\n"
        f"Source: https://github.com/q7nm/sencentra/tree/{sha}\n", encoding="utf-8")
    if args.platform == "linux":
        shutil.copy2(jar, DIST / f"{name}.jar")
        marker = WORK / "jar-check.ok"
        run("xvfb-run", "-a", java_tool("java"), "-jar", jar, "--package-gui-check",
            env=dict(clean_env("linux"), SENCENTRA_PACKAGE_CHECK_MARKER=str(marker)), timeout=90)
        if not marker.is_file():
            raise RuntimeError("Linux JAR smoke check did not complete")
        if args.jar_only:
            finish_artifacts()
            return
        linux_gtk()
    elif args.platform == "windows":
        windows_gtk()
    else:
        mac_gtk()

    icon = export_package_icons(WORK / "icons", args.platform)
    # The GUI runs in a child JVM. Give the macOS child access to the same icon.
    if args.platform == "macos":
        shutil.copy2(icon, INPUT / "Sencentra.icns")
    image_root = WORK / "image"
    image_root.mkdir()
    # Temurin >=24 links from its runtime image (JEP 493). --bind-services
    # pulls jdk.jlink into the result, which is not supported without JMODs.
    # Link only explicit runtime modules; keep native java commands because
    # DistributionLauncher starts a child JVM using java.home/bin/java.
    modules = ",".join((
        "java.se", "jdk.unsupported", "jdk.crypto.ec", "jdk.crypto.cryptoki",
        "jdk.localedata", "jdk.charsets", "jdk.zipfs", "jdk.accessibility",
        "jdk.management", "jdk.net", "jdk.security.auth", "jdk.security.jgss",
        "jdk.unsupported.desktop",
    ))
    runtime = WORK / "runtime"
    run(java_tool("jlink"), "--add-modules", modules, "--output", runtime,
        "--strip-debug", "--no-header-files", "--no-man-pages")
    child_java = runtime / "bin" / ("java.exe" if args.platform == "windows" else "java")
    if not child_java.is_file():
        raise RuntimeError("Bundled runtime has no Java launcher")
    if args.platform == "windows" and not (runtime / "bin/javaw.exe").is_file():
        raise RuntimeError("Bundled runtime has no Windows GUI launcher")
    run(child_java, "--version")
    command = [java_tool("jpackage"), "--type", "app-image", "--name", "Sencentra",
        "--app-version", package_version, "--vendor", "Sencentra",
        "--input", INPUT, "--main-jar", "Sencentra.jar",
        "--main-class", "io.github.q7nm.sencentra.packaging.DistributionLauncher",
        "--dest", image_root, "--runtime-image", runtime,
        "--icon", icon, "--java-options", "-Dsencentra.bundle.root=$APPDIR"]
    if args.platform == "macos":
        command += ["--mac-package-name", "Sencentra", "--mac-package-identifier", "io.github.q7nm.sencentra"]
    run(*command)

    image = image_root / ("Sencentra.app" if args.platform == "macos" else "Sencentra")
    if args.platform == "macos":
        executable = image / "Contents/MacOS/Sencentra"
        # jpackage must register the icon in the actual bundle.
        import plistlib
        with (image / "Contents/Info.plist").open("rb") as stream:
            icon_name = plistlib.load(stream).get("CFBundleIconFile")
        if not isinstance(icon_name, str) or Path(icon_name).name != icon_name:
            raise RuntimeError("Missing or invalid macOS bundle icon")
        resource = image / "Contents/Resources" / icon_name
        if not resource.is_file() and not resource.suffix:
            resource = resource.with_suffix(".icns")
        if not resource.is_file() or resource.read_bytes() != icon.read_bytes():
            raise RuntimeError("macOS bundle icon does not match generated ICNS")
        run("codesign", "--force", "--deep", "--sign", "-", image)
    elif args.platform == "windows":
        executable = image / "Sencentra.exe"
    else:
        executable = image / "bin/Sencentra"

    env = clean_env(args.platform)
    marker = WORK / "native-check.ok"
    env["SENCENTRA_PACKAGE_CHECK_MARKER"] = str(marker)
    run(executable, "--package-check", env=env, timeout=120)
    if not marker.is_file():
        raise RuntimeError("Native package smoke check did not complete")
    if args.platform in ("linux", "macos"):
        marker.unlink()
        gui_command = ["xvfb-run", "-a", executable] if args.platform == "linux" else [executable]
        run(*gui_command, "--package-gui-check", env=env, timeout=90)
        if not marker.is_file():
            raise RuntimeError("Native GTK button smoke check did not complete")
    if args.platform == "linux":
        with tarfile.open(DIST / f"{name}-portable.tar.gz", "w:gz") as archive:
            archive.add(image, arcname="Sencentra")
    else:
        kind = "exe" if args.platform == "windows" else "dmg"
        installer = WORK / "installer"
        installer.mkdir()
        command = [java_tool("jpackage"), "--type", kind, "--name", "Sencentra",
                   "--app-image", image, "--dest", installer]
        if args.platform == "windows":
            command += ["--win-per-user-install", "--win-menu", "--win-shortcut",
                        "--win-upgrade-uuid", "9ea812d3-83eb-4bc8-94db-c1f099fa94b6"]
        else:
            # A prebuilt .app already contains the launcher icon. The DMG volume is separate.
            resources = WORK / "installer-resources"
            resources.mkdir()
            shutil.copy2(icon, resources / "Sencentra-volume.icns")
            command += ["--resource-dir", resources]
        run(*command)
        outputs = list(installer.glob("*." + kind))
        if len(outputs) != 1:
            raise RuntimeError("Expected one installer")
        shutil.move(outputs[0], DIST / f"{name}.{kind}")

    finish_artifacts()


def finish_artifacts():
    shutil.copy2(NOTICE / "BUILD.txt", DIST / "BUILD.txt")
    shutil.copy2(ROOT / "packaging/README.md", DIST / "README.txt")
    shutil.copy2(ROOT / "LICENSE", DIST / "LICENSE.txt")
    lines = []
    for file in sorted(DIST.iterdir()):
        if file.is_file():
            with file.open("rb") as stream:
                digest = hashlib.file_digest(stream, "sha256").hexdigest()
            lines.append(f"{digest}  {file.name}")
    (DIST / "SHA256SUMS.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
