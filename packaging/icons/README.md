# SPARK icon assets

The two SVG sources in `src/main/resources/icons/hicolor/` are the canonical artwork. They are included by the existing Maven resources configuration. The full-color icon uses a 128×128 canvas, solid surfaces, a four-pixel lower profile, two teal relay paths and an amber spark; the 16×16 symbolic version retains the exact five-point spark silhouette from the color source with uniform scaling and two identical 1.5px rounded relay strokes rotated 180 degrees, without background, secondary nodes or depth. The artwork is an AI-assisted vector adaptation of the owner's selected concept, not a traced raster image. Trademark clearance and formal GNOME template comparison have not been completed.

## Export

On Linux, use a Python environment with CairoSVG (requires native Cairo) and Pillow:
```sh
python3 -m venv .venv-icons
. .venv-icons/bin/activate
python -m pip install CairoSVG==2.8.2 Pillow==12.3.0
python scripts/export_icons.py
```
The output defaults to `target/icons`; override with `--output DIR`. The script exports nine transparent color PNG sizes (16–1024), copies both source SVGs into the hicolor hierarchy, creates Windows ICO and macOS ICNS containers, and exports dark and white monochrome tray SVGs and PNGs (16, 20, 22, 24, 32, 48, 64). Tray/dark is a dark foreground for light backgrounds, tray/light is white foreground for dark backgrounds. For a themed GTK symbolic icon use the canonical symbolic SVG and let GTK recolor it. A native tray backend, unread indicator and actual installer/window icon integration are separate future work; GNOME Shell does not provide a built-in legacy tray. No dependency was added to Maven or packaging CI.

## Future Linux desktop / Flatpak integration

Use the current GTK application ID `io.github.q7nm.spark` provisionally:
- Install the color SVG at `/app/share/icons/hicolor/scalable/apps/io.github.q7nm.spark.svg`.
- Install the symbolic SVG at `/app/share/icons/hicolor/symbolic/apps/io.github.q7nm.spark-symbolic.svg`.
- Optionally install the generated 256×256 PNG at `/app/share/icons/hicolor/256x256/apps/io.github.q7nm.spark.png`.
- Match the final app ID in the GTK application, desktop filename, desktop Icon key (without extension), AppStream MetaInfo ID/filename, icon names and Flatpak ID.

Before first submission, resolve the mismatch between `io.github.q7nm.spark` and the actual GitHub repository `q7nm/spark-p2p` with Flathub reviewers, or choose a repository-matching ID (e.g. `io.github.q7nm.spark-p2p`) and update all consumers consistently. Do not silently rename the current GTK ID. No Flatpak manifest or submission is created by this change. Flathub's current AI policy requires disclosure of AI-generated material in the app, prohibits AI-generated/assisted manifests and prohibits AI agents from preparing submission PRs and their messages. The owner must independently review the artwork and broader project provenance and prepare any future manifest and submission personally. Approval is not guaranteed. Also review name/icon conflicts, sandbox permissions, AppStream metadata, release readiness and licensing before publication.

References:
- https://developer.gnome.org/hig/guidelines/app-icons.html
- https://developer.gnome.org/hig/guidelines/ui-icons.html
- https://docs.flatpak.org/en/latest/conventions.html
- https://docs.flathub.org/docs/for-app-authors/requirements

## Verification

The revised symbolic artwork was approved by the owner; both monochrome variants were rendered and checked for dimensions and corner transparency at all seven tray sizes (14 PNGs).

The source variants were rendered and visually inspected at 256, 128, 64, 32 and 16 px and as light/dark tray previews. Exported 23 PNGs were checked for RGBA, square dimensions and transparent corners; ICO and ICNS frame directories were read using Pillow. Native shell integration and Flathub validation have not been run.
