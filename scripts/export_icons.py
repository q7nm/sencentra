#!/usr/bin/env python3
import argparse
import io
from pathlib import Path
import shutil

import cairosvg
from PIL import Image

APP_ID = "io.github.q7nm.sencentra"
ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "data/icons/hicolor"
COLOR = SOURCE / "scalable/apps" / f"{APP_ID}.svg"
SYMBOLIC = SOURCE / "symbolic/apps" / f"{APP_ID}-symbolic.svg"
COLOR_SIZES = (16, 24, 32, 48, 64, 128, 256, 512, 1024)
TRAY_SIZES = (16, 20, 22, 24, 32, 48, 64)


def render(svg, size):
    data = cairosvg.svg2png(bytestring=svg, output_width=size, output_height=size)
    with Image.open(io.BytesIO(data)) as image:
        return image.convert("RGBA")


def export_native(color, output, target=None):
    native = output / "native"
    native.mkdir(parents=True, exist_ok=True)
    if target in (None, "windows"):
        ico_sizes = [(n, n) for n in (16, 24, 32, 48, 64, 128, 256)]
        ico_frames = [render(color, n) for n, _ in ico_sizes]
        ico_frames[-1].save(native / "Sencentra.ico", sizes=ico_sizes, append_images=ico_frames[:-1],
                            bitmap_format="bmp")
    if target in (None, "macos"):
        render(color, 1024).save(native / "Sencentra.icns")


def main():
    parser = argparse.ArgumentParser(description="Export Sencentra desktop and tray icons")
    parser.add_argument("--output", type=Path, default=ROOT / "target/icons")
    parser.add_argument("--native", choices=("windows", "macos"), help="Export only the installer icon")
    args = parser.parse_args()
    output = args.output
    color = COLOR.read_bytes()
    if args.native:
        export_native(color, output, args.native)
        return
    symbolic = SYMBOLIC.read_bytes()
    hicolor = output / "hicolor"
    for source in (COLOR, SYMBOLIC):
        destination = hicolor / source.relative_to(SOURCE)
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
    for size in COLOR_SIZES:
        destination = hicolor / f"{size}x{size}/apps" / f"{APP_ID}.png"
        destination.parent.mkdir(parents=True, exist_ok=True)
        render(color, size).save(destination)
    export_native(color, output)
    for name, fill in (("dark", b"#2e3436"), ("light", b"#ffffff")):
        tray = output / "tray" / name
        tray.mkdir(parents=True, exist_ok=True)
        svg = symbolic.replace(b"#2e3436", fill)
        (tray / "Sencentra.svg").write_bytes(svg)
        for size in TRAY_SIZES:
            render(svg, size).save(tray / f"Sencentra-{size}.png")
    print(f"Sencentra icons exported to {output}")


if __name__ == "__main__":
    main()
