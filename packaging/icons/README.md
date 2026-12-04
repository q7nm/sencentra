# Sencentra icon assets

The two SVG sources in `data/icons/hicolor/` are the canonical artwork. Maven includes only the icon SVGs from `data/` at their original `icons/hicolor/` classpath locations. The desktop packaging check compares the embedded SVGs to their source bytes. The full-color icon uses a 128×128 canvas, solid surfaces, a four-pixel lower profile, two teal relay paths and an amber sencentra; the 16×16 symbolic version retains the exact five-point sencentra silhouette from the color source with uniform scaling and two identical 1.5px rounded relay strokes rotated 180 degrees, without background, secondary nodes or depth. The artwork is an AI-assisted vector adaptation of the owner's selected concept, not a traced raster image. Trademark clearance and formal GNOME template comparison have not been completed.

## Export

On Linux, use a Python environment with CairoSVG (requires native Cairo) and Pillow:
```sh
python3 -m venv .venv-icons
. .venv-icons/bin/activate
python -m pip install CairoSVG==2.8.2 Pillow==12.3.0
python scripts/export_icons.py
```
The output defaults to `target/icons`; override with `--output DIR`. The script exports nine transparent color PNG sizes (16–1024), copies both source SVGs into the hicolor hierarchy, creates Windows ICO and macOS ICNS containers, and exports dark and white monochrome tray SVGs and PNGs (16, 20, 22, 24, 32, 48, 64). Tray/dark is a dark foreground for light backgrounds, tray/light is white foreground for dark backgrounds. For a themed GTK symbolic icon use the canonical symbolic SVG and let GTK recolor it. Native package builds now regenerate these assets from the SVG automatically. jpackage receives a PNG, ICO or ICNS; the Linux-to-Windows builder embeds the ICO through MinGW windres and uses it for NSIS installer/uninstaller icons. macOS also includes an ICNS for the child JVM and the DMG volume resource. These are build-time dependencies only; there are no additional Maven or end-user Python dependencies. Native shell/taskbar behavior still needs testing on Windows and macOS. A native tray backend and unread indicator remain separate work.

## Future Linux desktop / Flatpak integration

Use the canonical GTK application ID `io.github.q7nm.sencentra`:
- Install the color SVG at `/app/share/icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg`.
- Install the symbolic SVG at `/app/share/icons/hicolor/symbolic/apps/io.github.q7nm.sencentra-symbolic.svg`.
- Optionally install the generated 256×256 PNG at `/app/share/icons/hicolor/256x256/apps/io.github.q7nm.sencentra.png`.
- Match the final app ID in the GTK application, desktop filename, desktop Icon key (without extension), AppStream MetaInfo ID/filename, icon names and Flatpak ID.

The GTK application ID now uses the Sencentra name; the upstream repository retains its previous name until the repository rename. See `../linux/README.md` for the upstream MetaInfo and desktop entry installation contract. No Flatpak manifest or submission is created by this change. Flathub's current AI policy requires disclosure of AI-generated material in the app, prohibits AI-generated/assisted manifests and prohibits AI agents from preparing submission PRs and their messages. The owner must independently review the artwork and broader project provenance and prepare any future manifest and submission personally. Approval is not guaranteed. Also review name/icon conflicts, sandbox permissions, AppStream metadata, release readiness and licensing before publication.

References:
- https://developer.gnome.org/hig/guidelines/app-icons.html
- https://developer.gnome.org/hig/guidelines/ui-icons.html
- https://docs.flatpak.org/en/latest/conventions.html
- https://docs.flathub.org/docs/for-app-authors/requirements

## Verification

The revised symbolic artwork was approved by the owner; both monochrome variants were rendered and checked for dimensions and corner transparency at all seven tray sizes (14 PNGs).

The source variants were rendered and visually inspected at 256, 128, 64, 32 and 16 px and as light/dark tray previews. Exported 23 PNGs were checked for RGBA, square dimensions and transparent corners; ICO and ICNS frame directories were read using Pillow. Native shell integration and Flathub validation have not been run.
