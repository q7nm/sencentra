# Building Sencentra

Use a native JDK 25, Maven 3.9+, Meson 1.4+, Ninja, GNU gettext and GLib’s `glib-compile-resources`. Maven owns Java dependencies and tests. Meson coordinates Java, original runtime JARs, translation catalogs and system or native packaging. The Maven-only build still creates the standalone executable JAR. To launch Java from inside Maven with `exec:java`, set `MAVEN_OPTS=--enable-native-access=ALL-UNNAMED` in the build environment. The packaged launchers and Maven GTK entry point set native access themselves.

`meson compile` runs the Maven unit and component suites, checks required Java artifacts and exercises CLI help on the first build and when Java inputs change. On Linux it also checks desktop metadata. Native installer builds check library loading and console help from a relocated app image. In a graphical session on the build host, run `meson compile -C build-meson installer-gui-check` after building the installer to check that GTK maps a window and handles a button event. Use `-Dchecks=false` at setup to skip these acceptance checks during development. Package assembly still fails if a required input is missing.

Run the full regression separately with `meson compile -C build-meson regression`. It keeps its Maven output in `build-meson/regression/`. Native installer acceptance includes installing, opening GUI and CLI, checking profile preservation and uninstalling on a clean target machine.

## Linux

Install GTK 4.14+, Libadwaita 1.5+, the GLib development tools (`libglib2.0-dev` on Ubuntu), and, for the build checks, `desktop-file-utils` and `appstreamcli`.

```sh
meson setup build-meson --prefix="$HOME/.local"
meson compile -C build-meson
meson install -C build-meson
"$HOME/.local/bin/sencentra" --cli
```

For system packages use the desired prefix and stage with `DESTDIR="$PWD/stage" meson install -C build-meson`. Use `meson compile -C build-meson linux-archive` for a compressed installation tree. The archive uses the selected prefix and requires the system JDK, GTK and Libadwaita. See [Linux and Flatpak](linux/README.md).

## Windows x64

Use the **UCRT64** MSYS2 shell with a native Windows JDK 25 and Maven on PATH. Install WiX supported by that JDK's jpackage and expose it on PATH. Keep MSYS2 signature checking enabled.

```bash
pacman -Syu
pacman -S --needed pacman-contrib file mingw-w64-ucrt-x86_64-{glib2,gtk4,libadwaita,adwaita-icon-theme,shared-mime-info,librsvg,gettext-tools,imagemagick,meson,ninja}
meson setup build-meson -Dinstaller_version=1.0.0
meson compile -C build-meson installer
```

The installer and SHA-256 file are in `build-meson/dist/`. The installer registers per-user shortcuts and provides normal uninstall. The packaged launchers are `Sencentra.exe` and `Sencentra-cli.exe`. The app image includes its Java runtime and native UCRT64 libraries. The application stores profile data separately from its installation directory.

## macOS

Use a native JDK 25 and a Homebrew installation for the same architecture. Build separately on Intel and Apple Silicon. Install Xcode Command Line Tools for the Apple tooling.

```bash
brew bundle --file=packaging/macos/Brewfile
export PATH="$(brew --prefix bash)/bin:$PATH"
meson setup build-meson -Dinstaller_version=1.0.0
meson compile -C build-meson installer
```

Find the DMG and its SHA-256 in `build-meson/dist/`. Development builds use ad hoc signing. Run the packaged CLI from `Sencentra.app/Contents/MacOS/Sencentra-cli`. The GUI launcher starts GTK on the first macOS thread.

## GitHub Actions

[Desktop CI](../.github/workflows/desktop.yml) handles runner setup, Meson invocation and artifact upload. It schedules on pushes and pull requests for `main` and `work/console-bootstrap`. Workflows can also be started through GitHub’s **Run workflow** control.

Once the owner authorizes CI, set the repository Actions variable `SENCENTRA_CI_ENABLED` to `true` in **Settings → Secrets and variables → Actions → Variables**. An unset variable or any other value skips every job. On manual runs, choose the regression input to run only the full regression. The default manual run builds the package matrix.

| Native runner | Meson target | Artifact |
| --- | --- | --- |
| Ubuntu 24.04 x64 | `linux-archive` | `tar.gz` staging tree with prefix `/usr` |
| Ubuntu 24.04 x64 | `flatpak-bundle` | `.flatpak` bundle |
| Windows Server 2025 x64 | `installer` | Per-user EXE |
| macOS 15 Intel | `installer` | Intel DMG |
| macOS 15 Apple Silicon | `installer` | Apple Silicon DMG |

Each artifact includes a distribution, SHA-256 and build provenance. Artifact names include the platform, architecture and workflow revision. The Linux archive job runs the default Meson checks. The Flatpak sandbox uses the manifest's `-Dchecks=false`. Windows and macOS check GTK library loading and CLI help. The mapped-window check and a clean-system install require a separate native session.

## Localization

English is the source language. `po/POTFILES.in` lists Java and desktop metadata inputs. For a new translation, initialize a PO from `po/sencentra.pot`, add its language to `po/LINGUAS` and run the Meson build. Refresh the template with `meson compile -C build-meson sencentra-pot` and update existing PO files with `meson compile -C build-meson sencentra-update-po`. Meson validates PO files with `msgfmt --check` and installs or stages the resulting MO files.

Use `tr` for text, `trc` for contextual labels and `trn` for plural forms. Keep complete messages together and use positional format arguments where the translation may change the order. Leave commands, option names, data formats and identifiers stable. Distribution launchers locate catalogs in their install prefix or app image. GNU gettext uses the system locale and falls back to the original message when a translation is missing.

## Provenance and licenses

Native images carry Git revision, source date, architecture, JDK and native package versions, Java artifact SHA-256 values and native license notices under `notices/`. Java dependencies are original JARs with their own signatures, license notices and service descriptors. Generated installer checksums are adjacent to the installers. A development checksum verifies file integrity and does not provide publisher authentication.
