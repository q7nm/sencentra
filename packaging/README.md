# Build and package

Build on the target OS and architecture. Cross-compilation is not supported. The canonical application version is the top-level `<version>` in `pom.xml`; Meson, the About dialog, package names, build metadata and release validation derive it. macOS jpackage requires a positive bundle-version major, so the macOS bundle version increments the project major by one (for example, `0.1.0` becomes `1.1.0`). This compatibility value is only used for macOS bundle metadata; the canonical project version remains unchanged.

Sencentra uses **JDK 25 + Maven** for Java and **Meson + Ninja** for building and packaging.

## Requirements

| Platform | Requirements |
| --- | --- |
| All | JDK 25, Maven 3.9+, Meson 1.4+, Ninja |
| Linux | GTK 4.14+, Libadwaita 1.5+, GLib development tools, gettext |
| Windows x64 | Native Windows JDK 25, Maven, WiX, MSYS2 UCRT64 |
| macOS | Native JDK 25, Homebrew, Xcode Command Line Tools |

Linux build checks also use `desktop-file-utils` and `appstreamcli`.

## Linux

Install GTK, Libadwaita, GLib and gettext development packages. On Ubuntu, the GLib package is `libglib2.0-dev`.

```sh
meson setup build-meson --prefix="$HOME/.local"
meson compile -C build-meson
meson install -C build-meson
```

Create a Linux installation archive:

```sh
meson compile -C build-meson linux-archive
```

The archive uses the system JDK, GTK and Libadwaita. For Flatpak setup and building, see [Linux and Flatpak](linux/README.md).

## Windows x64

Use the **MSYS2 UCRT64** shell. Put a native Windows JDK 25, Maven and WiX on `PATH`.

```bash
pacman -Syu
pacman -S --needed pacman-contrib file mingw-w64-ucrt-x86_64-{glib2,gtk4,libadwaita,adwaita-icon-theme,shared-mime-info,librsvg,gettext-tools,imagemagick,meson,ninja}
meson setup build-meson
meson compile -C build-meson installer
```

The per-user installer and SHA-256 file are written to `build-meson/dist/`. The package includes its Java runtime and required native libraries.

## macOS

Build separately on Intel and Apple Silicon, using a native JDK 25 for each architecture.

```sh
brew bundle --file=packaging/macos/Brewfile
export PATH="$(brew --prefix bash)/bin:$PATH"
meson setup build-meson
meson compile -C build-meson installer
```

The DMG and SHA-256 file are written to `build-meson/dist/`. Development builds use ad hoc signing.

## Checks

The default `meson compile` runs the Maven unit and component tests and checks the packaged Java artifacts and CLI.

Run the full regression suite:

```sh
meson compile -C build-meson regression
```

For a faster development build, configure with `-Dchecks=false`. To check that a native installer opens its GTK window, build the installer first, then run `meson compile -C build-meson installer-gui-check` in a graphical session.

## CI

[Desktop CI](../.github/workflows/desktop.yml) runs basic Linux checks on pushes to main: Meson default build, Maven unit/component tests, packaged-JAR checks, CLI help and metadata validation. Pull requests targeting main and published GitHub Releases run the full Maven regression (including integration tests) before the five-platform package matrix: Linux archive and Flatpak, Windows x64, macOS Intel and Apple Silicon. Pull-request package outputs are not retained; release package outputs are uploaded as short-lived workflow artifacts and attached to the existing release with per-package SHA-256 files, build information and a combined SHA256SUMS file. A release must pass both full regression and every platform build before assets are uploaded. A separate scheduled workflow deletes completed PR workflow runs 7 days after the associated PR is closed; runs for open PRs, main pushes and releases are preserved.

Build artifacts, SHA-256 checksums and build information are stored in `build-meson/dist/`. Checksums verify file integrity; they do not authenticate the publisher. The release workflow uploads assets to an already published GitHub Release; it does not create the release or tag.
