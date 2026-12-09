import os
from pathlib import Path
import shutil
import subprocess
import sys


def output(*args):
    return subprocess.check_output(args, text=True).splitlines()


def run(*args):
    subprocess.run(args, check=True)


gtk, notices = map(Path, sys.argv[1:])
lib = gtk / "lib"
lib.mkdir()
roots = ("gtk4", "libadwaita", "adwaita-icon-theme", "shared-mime-info", "gdk-pixbuf", "librsvg")
formulas = sorted(set(roots).union(*(output("brew", "deps", "--formula", root) for root in roots)))
prefixes = {formula: Path(output("brew", "--prefix", formula)[0]).resolve() for formula in formulas}
originals = {}
aliases = {}


def copy_library(source, target):
    real = source.resolve(strict=True)
    target.parent.mkdir(parents=True, exist_ok=True)
    previous = originals.setdefault(target, real)
    if previous != real:
        raise ValueError(f"Conflicting Mach-O objects: {previous} and {real}")
    if not target.exists():
        shutil.copy2(real, target)
        target.chmod(target.stat().st_mode | 0o200)
    return target


for formula, prefix in prefixes.items():
    for directory in ("share/glib-2.0/schemas", "share/icons", "share/mime", "share/themes",
                      "share/locale", "share/gtk-4.0", "etc/fonts"):
        source = prefix / directory
        if source.is_dir():
            shutil.copytree(source, gtk / directory, dirs_exist_ok=True)
    for artifact in (prefix / "lib").glob("*.dylib"):
        real = artifact.resolve(strict=True)
        target = copy_library(real, lib / real.name)
        alias = lib / artifact.name
        if alias != target:
            previous = aliases.setdefault(alias, target)
            if previous != target:
                raise ValueError(f"Conflicting dylib alias: {alias}")
    for module in (prefix / "lib/gdk-pixbuf-2.0").glob("*/loaders/*"):
        if module.is_file() and module.suffix in (".so", ".dylib"):
            copy_library(module, gtk / module.relative_to(prefix))
    for file in prefix.iterdir():
        if file.is_file() and file.name.startswith(("LICENSE", "COPYING", "COPYRIGHT", "INSTALL_RECEIPT")):
            directory = notices / "homebrew" / formula.replace("/", "_")
            directory.mkdir(parents=True, exist_ok=True)
            shutil.copy2(file, directory / file.name)

for alias, target in aliases.items():
    if alias.exists():
        raise ValueError(f"Dylib alias overlaps a bundled library: {alias}")
    alias.symlink_to(target.name)

system = ("/usr/lib/", "/System/Library/", "/Library/Apple/System/Library/")
rpaths = {}
for target in originals:
    settings = output("otool", "-l", target)
    rpaths[target] = [settings[i + 2].strip().removeprefix("path ").split(" (offset ", 1)[0]
                      for i, line in enumerate(settings) if line.strip() == "cmd LC_RPATH"]

for target, original in originals.items():
    identity = output("otool", "-D", target)[1:]
    own_id = identity[0].strip() if identity else None
    changes = ["-id", "@rpath/" + target.name] if own_id else []
    for line in output("otool", "-L", target)[1:]:
        dep = line.strip().split(" (compatibility version", 1)[0]
        if dep == own_id or dep.startswith(system):
            continue
        if dep.startswith("@loader_path/"):
            candidate = original.parent / dep.removeprefix("@loader_path/")
            sibling = target.parent / dep.removeprefix("@loader_path/")
            dest = next((path for path, obj in originals.items() if obj == candidate.resolve()), sibling)
        elif dep.startswith("@executable_path/"):
            dest = lib / Path(dep).name
        elif dep.startswith("@rpath/"):
            dest = lib / dep.removeprefix("@rpath/")
        elif dep.startswith("/"):
            candidate = Path(dep).resolve()
            dest = next((path for path, obj in originals.items() if obj == candidate), lib / candidate.name)
        else:
            raise ValueError(f"Unsupported Mach-O dependency {dep} in {original}")
        if not dest.is_file() or not dest.resolve().is_relative_to(gtk.resolve()):
            raise ValueError(f"Unresolved Mach-O dependency {dep} in {original}")
        relative = "@loader_path/" + os.path.relpath(dest, target.parent)
        if relative != dep:
            changes.extend(("-change", dep, relative))
    for path in dict.fromkeys(rpaths[target]):
        changes.extend(("-delete_rpath", path))
    if changes:
        run("install_name_tool", *changes, target)
    run("codesign", "--force", "--sign", "-", target)

for required in ("libgtk-4.dylib", "libadwaita-1.dylib", "libintl.8.dylib"):
    if not (lib / required).is_file():
        raise ValueError(f"Missing native library: {required}")
(notices / "homebrew-packages.txt").write_text(
    "\n".join(output("brew", "list", "--versions", *formulas)) + "\n", encoding="utf-8")
