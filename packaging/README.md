# Sencentra desktop test packages

These are development build instructions, not a verified release matrix. The Windows and macOS installers have not yet been built and installed end-to-end in the audit environment. The executable JAR build path was exercised on an earlier source snapshot; current Java compilation and headless tests do not establish native installer or packaged GUI compatibility. See [verification status](../docs/validation.md).

## Build and run

Use Python 3.12 or newer, JDK 25 (`JAVA_HOME` pointing to the JDK), Maven and Git on PATH. The script builds the JAR in a fresh temporary Maven output, verifies the embedded dependencies and runs `java -jar ... --help`. It does not need a preceding Maven build, delete `target/` or clear `dist/`. Do not edit the checkout while building.

| Target | Build command | Output |
| --- | --- | --- |
| Windows x64 | `python scripts/package_desktop.py --platform windows` | EXE (jpackage candidate) |
| macOS Intel or Apple Silicon | `python3 scripts/package_desktop.py --platform macos` | DMG for the build host architecture |
| Any OS | `python3 scripts/package_desktop.py --platform jar` | Executable JAR |

Omit `--platform` to select the native installer on Windows/macOS and the JAR elsewhere. The JAR has no architecture suffix and is the same distribution format on all supported hosts. Each successful build is published under `dist/` with a SHA-256 sidecar; filenames include the Maven version, Git commit prefix and a dirty marker when applicable. Native packages include build provenance and license notices. CI is disabled; these commands do not depend on GitHub Actions.

### JAR

The JAR build requires no native packaging tools or graphical session. Run it with `java -jar dist/<filename>.jar` (GUI) or append `--cli` (console). Java 25 is required; GUI execution requires GTK 4.14+ and Libadwaita 1.5+ on the host; desktop notifications additionally depend on the platform notification facilities. For Fedora: `sudo dnf install gtk4 libadwaita libnotify`. For Ubuntu 24.04+: `sudo apt install libgtk-4-1 libadwaita-1-0 libnotify4`. Maven is not needed to run it. Other OS/architecture combinations still require compatible JVM/native libraries; the JAR format alone does not establish support. No Linux portable archive or installer is generated.

### Meson coordination (initial candidate)

The shared Meson target delegates the Java build to Maven. It is not yet a replacement for the native installer builders. Install Meson 1.4 or newer and Ninja, and make the same JDK 25 available through JAVA_HOME and PATH. From the repository root:

```sh
meson setup build-meson
meson compile -C build-meson
meson test -C build-meson --no-rebuild jar-help
```

The target produces `build-meson/sencentra.jar` and uses `build-meson/maven/` for Maven's private build output. Maven runs a clean package with tests skipped each time the Meson target is built, so removed classes and dependencies cannot leak from previous builds. The separate help smoke test launches the resulting JAR and checks its exit status; it is not native GTK acceptance or the Maven regression suite. Use `--no-rebuild` after compilation to avoid a second Maven invocation. Normal `mvn package` still produces the versioned JAR under `target/` and keeps existing test behavior.

This initial coordination configuration is pending execution with Meson itself. The Maven output properties were exercised separately with a minimal Java fixture. Existing Windows/macOS packaging and the previous comparison path remain in place. The Meson target does not produce an installer, install desktop metadata, generate translations or publish release checksums.

### Windows EXE (native x64, jpackage candidate)

Build on Windows 10/11 x64 in a graphical session with JDK 25, Maven, Git, Python 3.12+, WiX (supported by JDK 25 jpackage), and MSYS2 UCRT64. Follow the [MSYS2 update instructions](https://www.msys2.org/docs/updating/) before installing packages; do not perform partial upgrades or bypass package signature verification. In the MSYS2 UCRT64 shell:

```bash
pacman -S --needed pacman-contrib mingw-w64-ucrt-x86_64-{gtk4,libadwaita,adwaita-icon-theme,shared-mime-info,gdk-pixbuf2,librsvg}
```

Then in native PowerShell (with JDK, Maven and WiX on PATH):

```powershell
$env:SENCENTRA_GTK_PREFIX = 'C:\msys64\ucrt64'
python -m pip install CairoSVG==2.8.2 Pillow==12.3.0
python scripts/package_desktop.py --platform windows
```

The prefix defaults to C:\msys64\ucrt64; set the environment variable for another MSYS2 installation. The script queries the installed package dependency trees using pactree and file lists using pacman. It does not download, update or resolve packages itself. Only runtime DLLs, pixbuf loaders, selected GTK resources and available package licenses from the required packages are staged. GSettings and MIME caches are generated in staging, and the GdkPixbuf cache is materialized by DistributionLauncher in its temporary directory using the actual installed path. The original JAR and explicit jlink module set are retained.

The jpackage application image contains a GUI launcher Sencentra.exe and a console launcher Sencentra-cli.exe (defaults to --cli with no arguments; pass --cli explicitly with other CLI arguments). The builder moves the image to a different directory containing a space, checks native loading, a mapped GTK window and a clicked signal, and console help with a restricted PATH before producing an EXE via jpackage/WiX. Candidate EXEs have a -jpackage suffix to avoid overwriting NSIS builds. The per-user installer uses standard shortcuts and uninstall registration. Uninstall any previous NSIS or experimental MSI package before testing this installer; keep the profile directory and a backup. The numeric package-version convention is unchanged and is not an approved upgrade policy.

This is a candidate replacement, not a validated release: test actual installation on clean Windows without Java/MSYS2/WiX, GUI/CLI, SVG icons, file dialogs, paths with spaces and non-ASCII characters, removal and profile retention. The old explicit NSIS builder is retained only until the replacement passes native acceptance. No new CI is enabled.

### Previous NSIS builder (temporary comparison path)

The previous explicit `scripts/package_windows.py` and Podman wrapper are retained temporarily until the native jpackage candidate is validated. They are no longer called by `package_desktop.py`. Both hosts use the same MinGW launcher and NSIS installer. On Windows, install an x64 MinGW compiler (MSYS2 UCRT64 GCC and windres), NSIS, and Python with CairoSVG/Pillow (`python -m pip install CairoSVG==2.8.2 Pillow==12.3.0`). Put the tools on PATH. The builder downloads the Windows Temurin 25 JRE and the required MSYS2 UCRT64 GTK/Libadwaita packages, verifying upstream SHA-256 hashes. Use bsdtar (or a compatible Windows tar.exe). On Linux use `x86_64-w64-mingw32-gcc`, `x86_64-w64-mingw32-windres`, makensis, bsdtar, CairoSVG, Pillow and native Cairo. No Windows binaries are executed on Linux. No Wine, Xvfb or WiX is needed.

Alternatively, on Linux x86_64 use rootless Podman (on Fedora install `podman passt`):

```bash
bash scripts/package_windows_podman.sh
```

This wrapper installs the build tools inside a reusable Maven/Temurin 25 container, keeps a dedicated cache outside the checkout (`SENCENTRA_WINDOWS_CACHE` overrides its location), and publishes to `dist/`. Run without sudo. It uses private SELinux mount labels, keep-id, no privileged mode or host home/display mount, and `pasta` networking. Keep SELinux enforcing; do not bypass repository signatures or change host security policy if the build fails. The Containerfile retains its rootless APT download-directory workaround. To refresh the base image use `podman pull docker.io/library/maven:3.9-eclipse-temurin-25-noble`. Do not run two builds against the same download cache concurrently.

Direct build on either host: `python scripts/package_windows.py` (or `python3` on Linux). Use `--gtk-prefix` and `--java-home` to supply previously verified Windows GTK and JRE files. On Windows `SENCENTRA_GTK_PREFIX` is also accepted. Use `--msys2-keyring` for independent archive signature checks with a trusted official keyring and gpgv. Downloaded hashes alone do not authenticate an untrusted repository or substitute for signature validation. The downloader records versions/hashes, rejects missing/ambiguous packages and mismatched hashes; it is not a full pacman solver. Initial online builds require network access. For the Podman route, supplied paths must be inside `/workspace` or `/cache`. See `--help` for options.

The installer prepares GSettings schemas, MIME data and GdkPixbuf loader cache on the actual Windows machine using the bundled upstream utilities, then removes those three utilities. It registers the installation only after the preparation commands succeed and their output files exist. The launcher points GdkPixbuf at the installed cache. The build does not claim Windows runtime validation; test installation, GUI/CLI, SVG icons, file dialogs, updates and removal on real Windows 10/11 x64. No separate Java, GTK or MSYS2 installation is needed on the target. The unsigned installer may trigger SmartScreen. Install location is fixed per user (`%LOCALAPPDATA%/Programs/Sencentra`); uninstall the previous NSIS or legacy jpackage installation before replacing it. The uninstaller removes installation files, not user profile data. The NSIS installer is not an MSI-compatible upgrade path. Real clean-install, cache-generation failure cleanup, update/uninstall, Unicode paths and profile retention still need validation on Windows.

### macOS DMG

Build on Intel or Apple Silicon macOS with JDK 25, Homebrew `gtk4 libadwaita cairo adwaita-icon-theme shared-mime-info`, command-line tools (`xcode-select --install`), and Python CairoSVG/Pillow (`python3 -m pip install CairoSVG==2.8.2 Pillow==12.3.0`). Run in a graphical session for the startup check. The builder uses `otool`, `install_name_tool`, `codesign`, `jlink` and `jpackage`; the explicit runtime module set preserves the Java launchers required by DistributionLauncher. Open the DMG and copy Sencentra to Applications. The app is ad-hoc signed, not Developer ID signed or notarized. Gatekeeper may block it; use only verified trusted builds. The existing numeric bundle-version convention is retained (`GITHUB_RUN_NUMBER`, default 1.0.1); production signing and update policy are separate decisions.

Both native packages bundle Java and GTK, export only the installer icon, and preserve licenses and build provenance. The JAR defaults to GUI; `--cli` opens the console. No persistent desktop log is created. Profiles are stored separately under lowercase `sencentra`; keep backups before updating and do not copy an unlocked identity to multiple machines.

## Third-party components and source

The original Java dependency JARs remain intact in Sencentra.jar, including their upstream license and notice resources. The bundled Temurin runtime contains its legal notices. Native dependency package versions and available license/copyright notices are included in the application's notices directory. Sencentra's GPLv3 source is available at the commit in BUILD.txt. Native package sources and build recipes can be obtained from:

- MSYS2 MINGW packages: https://github.com/msys2/MINGW-packages and https://packages.msys2.org/
- Homebrew formulae: https://github.com/Homebrew/homebrew-core and https://formulae.brew.sh/
- Ubuntu source packages: https://launchpad.net/ubuntu/+source
- GTK and related libraries: https://gitlab.gnome.org/GNOME/
- Eclipse Temurin: https://github.com/adoptium/temurin-build
- Maven dependencies: https://repo.maven.apache.org/maven2/

Before public distribution, review all third-party license/source obligations and verify the corresponding source for the exact shipped versions is available. These packages do not claim independent security certification or compatibility with all host versions.

## Future Linux desktop integration

The application ID is `io.github.q7nm.sencentra`. Upstream AppStream metadata, desktop entry and icon resources are documented in [linux/README.md](linux/README.md) and [icons/README.md](icons/README.md). These files are not installed by the JAR build.
