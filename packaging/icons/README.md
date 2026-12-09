# Sencentra icon assets

The two SVG sources in `data/icons/hicolor/` are the canonical artwork. Maven includes only the icon SVGs from `data/` at their original `icons/hicolor/` classpath locations. The desktop packaging check compares the embedded SVGs to their source bytes. The full-color icon uses a 128×128 canvas with a rounded purple surface, a subtle network mesh, and a continuous teal S-shaped route with four mint nodes, rounded bends and a darker lower edge. The 16×16 symbolic version retains the four nodes and S-shaped route in a single themeable foreground color, with no background, secondary mesh or depth. The color SVG is a manually reconstructed vector adaptation of the owner's approved AI-assisted raster concept; the symbolic SVG is the owner's approved monochrome artwork. Trademark clearance and formal GNOME template comparison have not been completed.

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

The GTK application ID and upstream repository both use the Sencentra name. See `../linux/README.md` for the upstream MetaInfo and desktop entry installation contract. No Flatpak manifest or submission is created by this change. Flathub's current AI policy requires disclosure of AI-generated material in the app, prohibits AI-generated/assisted manifests and prohibits AI agents from preparing submission PRs and their messages. The owner must independently review the artwork and broader project provenance and prepare any future manifest and submission personally. Approval is not guaranteed. Also review name/icon conflicts, sandbox permissions, AppStream metadata, release readiness and licensing before publication.

References:
- https://developer.gnome.org/hig/guidelines/app-icons.html
- https://developer.gnome.org/hig/guidelines/ui-icons.html
- https://docs.flatpak.org/en/latest/conventions.html
- https://docs.flathub.org/docs/for-app-authors/requirements

## Verification

The owner approved the color concept and symbolic artwork on 2026-12-09. The color concept was reconstructed as editable SVG geometry with a transparent exterior; it is not a pixel-identical raster reproduction.

The current export script was verified locally using CairoSVG 2.8.2 and Pillow 12.3.0. All 23 PNGs have the expected square dimensions, RGBA mode and transparent corners. All seven ICO frames and eight ICNS size entries were decoded. The `--native windows` and `--native macos` outputs are byte-identical to their full-export equivalents. Exported canonical SVGs match their sources; the white tray SVG matches the approved white version. Color and monochrome previews were inspected. Maven packaging, native shell integration and Flathub validation have not been run for this revision.
