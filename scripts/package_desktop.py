#!/usr/bin/env python3
"""Build a Windows EXE, macOS DMG or portable executable JAR."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
DIST = ROOT / "dist"


def run(*args, capture=False, env=None, cwd=ROOT, timeout=600, encoding=None):
    args = [str(x) for x in args]
    print("+", subprocess.list2cmdline(args), flush=True)
    return subprocess.run(args, cwd=cwd, check=True, env=env, timeout=timeout,
                          text=True, encoding=encoding, stdout=subprocess.PIPE if capture else None).stdout


def export_package_icons(output, platform, gtk_prefix=None):
    """Render from canonical SVG in this build's private staging directory."""
    env = dict(os.environ)
    if sys.platform == "win32":
        prefix = Path(gtk_prefix).resolve()
        directory = str(prefix / "bin")
        previous = env.get("CAIROCFFI_DLL_DIRECTORIES")
        env["CAIROCFFI_DLL_DIRECTORIES"] = directory + (os.pathsep + previous if previous else "")
        env["PATH"] = directory + os.pathsep + env.get("PATH", "")
    elif sys.platform == "darwin":
        cairo = Path(run("brew", "--prefix", "cairo", capture=True).strip()) / "lib"
        previous = env.get("DYLD_FALLBACK_LIBRARY_PATH")
        env["DYLD_FALLBACK_LIBRARY_PATH"] = str(cairo) + (os.pathsep + previous if previous else "")
    run(sys.executable, ROOT / "scripts/export_icons.py", "--output", output, "--native", platform, env=env)
    icon = {
        "windows": output / "native/Sencentra.ico",
        "macos": output / "native/Sencentra.icns",
    }[platform]
    if not icon.is_file() or icon.stat().st_size == 0:
        raise RuntimeError("Application icon export failed: " + str(icon))
    return icon


def java_tool(name):
    home = os.environ.get("JAVA_HOME")
    if not home:
        raise RuntimeError("Set JAVA_HOME to a JDK 25 installation")
    tool = Path(home) / "bin" / (name + (".exe" if os.name == "nt" else ""))
    if not tool.is_file():
        raise RuntimeError("Missing JDK tool: " + str(tool))
    return tool


def merge(src, dst):
    if src.is_dir():
        shutil.copytree(src, dst, dirs_exist_ok=True, ignore_dangling_symlinks=True)


def resources(prefix, gtk):
    for name in ("glib-2.0/schemas", "icons/Adwaita", "icons/hicolor", "mime", "gtk-4.0", "themes"):
        merge(prefix / "share" / name, gtk / "share" / name)


def loader_modules(prefix, gtk):
    result = []
    lib = prefix / "lib"
    for src in lib.glob("gdk-pixbuf-2.0/*/loaders/*"):
        if src.is_file() and src.suffix in (".dll", ".so", ".dylib"):
            dst = gtk / src.relative_to(prefix)
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
            result.append((src, dst))
    return result


def cache_template(query, modules, gtk, env=None):
    if not modules:
        return
    if not query or not Path(query).is_file():
        raise RuntimeError("gdk-pixbuf-query-loaders is missing")
    output = run(query, *(src for src, _ in modules), capture=True, env=env)
    by_name = {src.name: dst.relative_to(gtk).as_posix() for src, dst in modules}
    result = []
    for line in output.splitlines():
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
    (gtk / "loaders.cache.in").write_text(template, encoding="utf-8")


def verify_pe64(executable):
    with executable.open("rb") as stream:
        if stream.read(2) != b"MZ":
            raise RuntimeError("Not a Windows executable: " + str(executable))
        stream.seek(0x3c)
        offset = int.from_bytes(stream.read(4), "little")
        stream.seek(offset)
        if stream.read(4) != b"PE\x00\x00" or stream.read(2) != b"\x64\x86":
            raise RuntimeError("Not a Windows x64 executable: " + str(executable))


def windows_gtk(prefix, gtk, notice):
    pacman = prefix.parent / "usr/bin/pacman.exe"
    pactree = prefix.parent / "usr/bin/pactree.exe"
    if prefix.name.lower() != "ucrt64" or not pacman.is_file() or not pactree.is_file():
        raise RuntimeError("Set SENCENTRA_GTK_PREFIX to an MSYS2 UCRT64 installation with pacman-contrib")
    package_prefix = "mingw-w64-ucrt-x86_64-"
    roots = [package_prefix + name for name in ("gtk4", "libadwaita", "adwaita-icon-theme",
                                              "shared-mime-info", "gdk-pixbuf2", "librsvg")]
    env = clean_env("windows")
    env["LC_ALL"] = "C"
    packages = set()
    for package in roots:
        output = run(pactree, "-u", package, capture=True, env=env, encoding="utf-8")
        for line in output.splitlines():
            if not line.strip():
                continue
            if "[unresolvable]" in line:
                raise RuntimeError("Unresolved UCRT64 package dependency: " + line)
            packages.add(line.split()[0])
    if not set(roots).issubset(packages) or any(
            not re.fullmatch(package_prefix + r"[A-Za-z0-9@._+-]+", name) for name in packages):
        raise RuntimeError("Unexpected or unresolved UCRT64 package dependencies")
    packages = sorted(packages)
    manifest = run(pacman, "-Q", *packages, capture=True, env=env, encoding="utf-8")
    files = run(pacman, "-Qlq", *packages, capture=True, env=env, encoding="utf-8")
    (notice / "msys2-packages.txt").write_text(manifest, encoding="utf-8")
    data_dirs = tuple(Path(name) for name in (
        "lib/girepository-1.0", "share/glib-2.0/schemas", "share/icons/Adwaita",
        "share/icons/hicolor", "share/mime", "share/gtk-4.0", "share/themes",
        "share/locale", "etc/fonts",
    ))
    modules = []
    for name in sorted(set(files.splitlines())):
        if not name.startswith("/ucrt64/") or name.endswith("/"):
            continue
        relative = Path(name.removeprefix("/ucrt64/"))
        if relative.is_absolute() or relative.drive or ".." in relative.parts:
            raise RuntimeError("Invalid UCRT64 package path: " + name)
        is_dll = relative.parent == Path("bin") and relative.suffix.lower() == ".dll"
        is_loader = relative.match("lib/gdk-pixbuf-2.0/*/loaders/*.dll")
        if relative.is_relative_to("share/licenses"):
            target = notice / "msys2" / relative.relative_to("share/licenses")
        elif is_dll or is_loader or any(relative.is_relative_to(path) for path in data_dirs):
            target = gtk / relative
        else:
            continue
        source = prefix / relative
        if not source.is_file() or not source.resolve(strict=True).is_relative_to(prefix):
            raise RuntimeError("Missing or external UCRT64 package file: " + name)
        if is_dll or is_loader:
            verify_pe64(source)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        if is_loader:
            modules.append((source, target))
    for name in ("libgtk-4-1.dll", "libadwaita-1-0.dll"):
        if not (gtk / "bin" / name).is_file():
            raise RuntimeError("Missing Windows library: " + name)
    if not any("svg" in source.name.lower() for source, _ in modules):
        raise RuntimeError("Missing Windows SVG pixbuf loader")
    env["PATH"] = str(gtk / "bin") + os.pathsep + env["PATH"]
    schemas = gtk / "share/glib-2.0/schemas"
    mime = gtk / "share/mime"
    for path in (schemas / "gschemas.compiled", mime / "mime.cache"):
        path.unlink(missing_ok=True)
    run(prefix / "bin/glib-compile-schemas.exe", "--strict", schemas, env=env)
    run(prefix / "bin/update-mime-database.exe", mime, env=env)
    cache_template(prefix / "bin/gdk-pixbuf-query-loaders.exe", modules, gtk, env)
    for path in (schemas / "gschemas.compiled", mime / "mime.cache", gtk / "loaders.cache.in"):
        if not path.is_file() or path.stat().st_size == 0:
            raise RuntimeError("Missing GTK resource cache: " + str(path))


def brew_prefix(formula):
    return Path(run("brew", "--prefix", formula, capture=True).strip()).resolve()


def mac_gtk(gtk, notice):
    roots = ("gtk4", "libadwaita", "adwaita-icon-theme", "shared-mime-info")
    formulas = set(roots)
    for formula in roots:
        formulas.update(run("brew", "deps", "--formula", formula, capture=True).splitlines())
    prefixes = {name: brew_prefix(name) for name in sorted(formulas)}
    lib = gtk / "lib"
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
        resources(prefix, gtk)
        merge(prefix / "etc/fonts", gtk / "etc/fonts")
        for file in (prefix / "lib").glob("*.dylib"):
            add(file)
        for src, dst in loader_modules(prefix, gtk):
            dst.chmod(dst.stat().st_mode | stat.S_IWUSR)
            modules.append((src, dst))
            queue.append(dst)
        license_dir = notice / "homebrew" / name.replace("/", "_")
        for pattern in ("LICENSE*", "COPYING*", "COPYRIGHT*", "INSTALL_RECEIPT.json"):
            for file in prefix.glob(pattern):
                if file.is_file():
                    license_dir.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(file, license_dir / file.name)
    if not list(lib.glob("libgtk-4*.dylib")):
        raise RuntimeError("Homebrew GTK not found")
    if not list(lib.glob("libadwaita-1*.dylib")):
        raise RuntimeError("Homebrew Libadwaita not found")
    cache_template(prefixes["gdk-pixbuf"] / "bin/gdk-pixbuf-query-loaders", modules, gtk)
    if (gtk / "share/glib-2.0/schemas").is_dir():
        run(prefixes["glib"] / "bin/glib-compile-schemas", gtk / "share/glib-2.0/schemas")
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
    for file in queue:
        for line in run("otool", "-L", file, capture=True).splitlines()[1:]:
            dep = line.strip().split(" (compatibility version", 1)[0]
            if dep.startswith("/") and not dep.startswith(system_prefixes):
                raise RuntimeError(f"External dependency remains: {dep}")
    merge(Path(run("brew", "--prefix", capture=True).strip()) / "etc/fonts", gtk / "etc/fonts")
    (notice / "homebrew-packages.txt").write_text(
        run("brew", "list", "--versions", *sorted(formulas), capture=True), encoding="utf-8")


def clean_env(platform):
    env = dict(os.environ)
    for key in ("LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "DYLD_FALLBACK_LIBRARY_PATH",
                "GTK_PATH", "GTK_DATA_PREFIX", "GTK_EXE_PREFIX", "GI_TYPELIB_PATH",
                "GDK_PIXBUF_MODULE_FILE", "GDK_PIXBUF_MODULEDIR", "GSETTINGS_SCHEMA_DIR",
                "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        env.pop(key, None)
    if platform == "macos":
        env["PATH"] = "/usr/bin:/bin:/usr/sbin:/sbin"
    elif platform == "windows":
        system = Path(env.get("SystemRoot", r"C:\Windows"))
        env["PATH"] = os.pathsep.join(map(str, (system / "System32", system)))
        for key in ("GIO_EXTRA_MODULES", "GIO_MODULE_DIR", "XDG_DATA_DIRS",
                    "XDG_CONFIG_DIRS", "FONTCONFIG_PATH", "FONTCONFIG_FILE"):
            env.pop(key, None)
    return env


def verify_jar(jar):
    with zipfile.ZipFile(jar) as archive:
        manifest = archive.read("META-INF/MANIFEST.MF").decode()
        if "DistributionLauncher" not in manifest:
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


def build_jar(work):
    java = java_tool("java")
    version = run(java, "--version", capture=True)
    if not re.search(r"^(?:openjdk|java) 25(?:[.+\s]|$)", version, re.M):
        raise RuntimeError("JDK 25 is required")
    maven = shutil.which("mvn.cmd" if os.name == "nt" else "mvn")
    if not maven:
        raise RuntimeError("Maven is not on PATH")
    build = work / "maven"
    run(maven, "-B", "-ntp", "-Dsencentra.build.directory=" + str(build),
        "package", "-DskipTests", timeout=1800)
    jars = list(build.glob("sencentra-*.jar"))
    if len(jars) != 1:
        raise RuntimeError("Expected one packaged Sencentra JAR")
    jar = jars[0]
    verify_jar(jar)
    output = run(java, "-jar", jar, "--help", capture=True, env=clean_env("jar"), timeout=90)
    if "Sencentra" not in output or "--help" not in output:
        raise RuntimeError("Executable JAR help check failed")
    return jar


def publish(source, destination):
    if not source.is_file() or source.stat().st_size == 0:
        raise RuntimeError("Package was not produced: " + str(source))
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".publish-", dir=destination.parent) as directory:
        staged = Path(directory) / destination.name
        shutil.copy2(source, staged)
        with staged.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        checksum = staged.with_name(staged.name + ".sha256")
        checksum.write_text(f"{digest}  {destination.name}\n", encoding="ascii")
        os.replace(staged, destination)
        os.replace(checksum, destination.with_name(destination.name + ".sha256"))
    print("Package:", destination)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--platform", choices=("jar", "windows", "macos", "linux"),
                        help="Default: Windows EXE, macOS DMG, JAR on other hosts; linux is a JAR alias")
    parser.add_argument("--arch", choices=("x64", "aarch64"), help="Native architecture (default: host)")
    parser.add_argument("--jar-only", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    actual = {"win32": "windows", "darwin": "macos"}.get(sys.platform, "jar")
    if args.jar_only and args.platform not in (None, "jar", "linux"):
        parser.error("--jar-only conflicts with a native platform")
    target = "jar" if args.jar_only or args.platform == "linux" else args.platform or actual
    if target == "jar":
        return target, None
    if target != actual:
        parser.error("Build native installers on the target OS")
    machine = platform.machine().lower()
    arch = {"x86_64": "x64", "amd64": "x64", "arm64": "aarch64", "aarch64": "aarch64"}.get(machine)
    if arch is None or (args.arch and args.arch != arch):
        parser.error("Unsupported or mismatched host architecture: " + machine)
    if target == "windows" and arch != "x64":
        parser.error("Windows packaging requires x64")
    return target, arch


def main(argv=None):
    target, arch = parse_args(argv)
    sha = run("git", "rev-parse", "HEAD", capture=True).strip()
    dirty = bool(run("git", "status", "--porcelain", capture=True).strip())
    with tempfile.TemporaryDirectory(prefix="sencentra-package-") as directory:
        work = Path(directory)
        source = build_jar(work)
        version = source.stem.removeprefix("sencentra-")
        name = f"Sencentra-{version}-{sha[:12]}" + ("-dirty" if dirty else "")
        if target == "jar":
            publish(source, DIST / (name + ".jar"))
        else:
            package_native(work, source, target, arch, version, sha, dirty, name)


def package_native(work, source, target, arch, version, sha, dirty, name):
    input_dir = work / "input"
    gtk = input_dir / "gtk"
    notice = input_dir / "notices"
    notice.mkdir(parents=True)
    shutil.copy2(source, input_dir / "Sencentra.jar")
    shutil.copy2(ROOT / "LICENSE", notice / "Sencentra-LICENSE.txt")
    shutil.copy2(ROOT / "packaging/README.md", notice / "README.md")
    number = int(os.environ.get("GITHUB_RUN_NUMBER", "1"))
    package_version = f"1.{number // 65536}.{number % 65536}"
    (notice / "BUILD.txt").write_text(f"Sencentra {version}\nCommit: {sha}\nDirty: {dirty}\n"
        f"Platform: {target}/{arch}\nPackage version: {package_version}\n"
        f"Source: https://github.com/q7nm/sencentra/tree/{sha}\n", encoding="utf-8")
    prefix = None
    if target == "windows":
        prefix = Path(os.environ.get("SENCENTRA_GTK_PREFIX", r"C:\msys64\ucrt64")).resolve(strict=True)
        windows_gtk(prefix, gtk, notice)
    else:
        mac_gtk(gtk, notice)

    icon = export_package_icons(work / "icons", target, prefix)
    if target == "macos":
        shutil.copy2(icon, input_dir / "Sencentra.icns")
    image_root = work / "image"
    image_root.mkdir()
    # Keep explicit runtime modules and native Java launchers for DistributionLauncher.
    # --bind-services is incompatible with linking jdk.jlink from a runtime image without JMODs.
    modules = ",".join((
        "java.se", "jdk.unsupported", "jdk.crypto.ec", "jdk.crypto.cryptoki",
        "jdk.localedata", "jdk.charsets", "jdk.zipfs", "jdk.accessibility",
        "jdk.management", "jdk.net", "jdk.security.auth", "jdk.security.jgss",
        "jdk.unsupported.desktop",
    ))
    runtime = work / "runtime"
    run(java_tool("jlink"), "--add-modules", modules, "--output", runtime,
        "--strip-debug", "--no-header-files", "--no-man-pages")
    child_java = runtime / "bin" / ("java.exe" if target == "windows" else "java")
    if not child_java.is_file():
        raise RuntimeError("Bundled runtime has no Java launcher")
    if target == "windows":
        verify_pe64(child_java)
        verify_pe64(runtime / "bin/javaw.exe")
    run(child_java, "--version")
    command = [java_tool("jpackage"), "--type", "app-image", "--name", "Sencentra",
        "--app-version", package_version, "--vendor", "Sencentra",
        "--input", input_dir, "--main-jar", "Sencentra.jar",
        "--main-class", "io.github.q7nm.sencentra.packaging.DistributionLauncher",
        "--dest", image_root, "--runtime-image", runtime,
        "--icon", icon, "--java-options", "-Dsencentra.bundle.root=$APPDIR"]
    if target == "macos":
        command += ["--mac-package-name", "Sencentra", "--mac-package-identifier", "io.github.q7nm.sencentra"]
    else:
        cli = work / "cli.properties"
        cli.write_text("win-console=true\narguments=--cli\nwin-shortcut=false\nwin-menu=false\n",
                       encoding="ascii")
        command += ["--add-launcher", "Sencentra-cli=" + str(cli)]
    run(*command)

    if target == "windows":
        relocated = work / "relocated image"
        image_root.rename(relocated)
        image_root = relocated
    image = image_root / ("Sencentra.app" if target == "macos" else "Sencentra")
    if target == "macos":
        executable = image / "Contents/MacOS/Sencentra"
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
    else:
        executable = image / "Sencentra.exe"
        verify_pe64(executable)
        verify_pe64(image / "Sencentra-cli.exe")

    env = clean_env(target)
    marker = work / "native-check.ok"
    env["SENCENTRA_PACKAGE_CHECK_MARKER"] = str(marker)
    check_cwd = image if target == "windows" else ROOT
    run(executable, "--package-check", env=env, cwd=check_cwd, timeout=120)
    if not marker.is_file():
        raise RuntimeError("Native package smoke check did not complete")
    marker.unlink()
    run(executable, "--package-gui-check", env=env, cwd=check_cwd, timeout=90)
    if not marker.is_file():
        raise RuntimeError("Native GTK button smoke check did not complete")
    if target == "windows":
        output = run(image / "Sencentra-cli.exe", "--help", capture=True, env=env, cwd=image, timeout=90)
        if "Sencentra" not in output or "--help" not in output:
            raise RuntimeError("Packaged Windows CLI help check failed")
    kind = "exe" if target == "windows" else "dmg"
    installer = work / "installer"
    installer.mkdir()
    command = [java_tool("jpackage"), "--type", kind, "--name", "Sencentra",
               "--app-image", image, "--dest", installer]
    if target == "windows":
        command += ["--win-per-user-install", "--win-menu", "--win-shortcut",
                    "--win-upgrade-uuid", "9ea812d3-83eb-4bc8-94db-c1f099fa94b6"]
    else:
        resources = work / "installer-resources"
        resources.mkdir()
        shutil.copy2(icon, resources / "Sencentra-volume.icns")
        command += ["--resource-dir", resources]
    run(*command)
    outputs = list(installer.glob("*." + kind))
    if len(outputs) != 1:
        raise RuntimeError("Expected one installer")
    suffix = "-jpackage" if target == "windows" else ""
    publish(outputs[0], DIST / f"{name}-{target}-{arch}{suffix}.{kind}")


if __name__ == "__main__":
    main()
