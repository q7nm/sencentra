# Sencentra desktop test packages

These are development builds, not signed production releases.

## Build and run

Use Python 3.12 or newer, JDK 25 (`JAVA_HOME` pointing to the JDK), Maven and Git on PATH. The script builds the JAR in a fresh temporary Maven output, verifies the embedded dependencies and runs `java -jar ... --help`. It does not need a preceding Maven build, delete `target/` or clear `dist/`. Do not edit the checkout while building.

| Target | Build command | Output |
| --- | --- | --- |
| Windows x64 | `python scripts/package_desktop.py --platform windows` | EXE |
| macOS Intel or Apple Silicon | `python3 scripts/package_desktop.py --platform macos` | DMG for the build host architecture |
| Any OS | `python3 scripts/package_desktop.py --platform jar` | Executable JAR |

Omit `--platform` to select the native installer on Windows/macOS and the JAR elsewhere. The JAR has no architecture suffix and is the same distribution format on all supported hosts. Each successful build is published under `dist/` with a SHA-256 sidecar; filenames include the Maven version, Git commit prefix and a dirty marker when applicable. Native packages include build provenance and license notices. CI is disabled; these commands do not depend on GitHub Actions.

### JAR

The JAR build does not require GTK, CairoSVG, Pillow, Wine, WiX, Homebrew or a graphical session. Run it with `java -jar dist/<filename>.jar` (GUI) or append `--cli` (console). Java 25 is required; GUI execution requires GTK 4.14+ and Libadwaita 1.5+ on the host, plus platform notification support. For Fedora: `sudo dnf install gtk4 libadwaita libnotify`. For Ubuntu 24.04+: `sudo apt install libgtk-4-1 libadwaita-1-0 libnotify4`. Maven is not needed to run it. Other OS/architecture combinations still require compatible JVM/native libraries; the JAR format alone does not establish support. No Linux portable archive or installer is generated.

### Native installers

Build on the target OS and architecture (Windows x64; macOS Intel or Apple Silicon separately). Install CairoSVG and Pillow in a Python virtual environment with `python -m pip install CairoSVG==2.8.2 Pillow==12.3.0`. Native Cairo is also required for icon rendering. The script exports icons from the canonical SVG and bundles Java 25 and native GTK/Libadwaita. The target user does not need Java, Maven or a separate GTK installation.

- Windows: use an up-to-date MSYS2 UCRT64 prefix with GTK4, Libadwaita, Cairo, Adwaita icon theme and shared MIME information. Set `SENCENTRA_GTK_PREFIX` to that prefix (for example `$env:SENCENTRA_GTK_PREFIX = 'C:\msys64\ucrt64'` in PowerShell). Install WiX for `jpackage` and make it available on PATH. Run the EXE installer on Windows 10/11 x64.
- macOS: install Homebrew packages with `brew install gtk4 libadwaita cairo adwaita-icon-theme shared-mime-info`. Install the command-line tools (`xcode-select --install` if needed). The script uses `otool`, `install_name_tool`, `codesign` and `jpackage`; run in a graphical macOS session for the startup check. Open the DMG and copy Sencentra to Applications. The app is ad-hoc signed, not Developer ID signed or notarized. Gatekeeper may block it; use only verified trusted builds.

Native packaging keeps the explicit `jlink` runtime module set and native Java launchers required by DistributionLauncher. It checks startup before creating the installer (including the GTK button smoke test on macOS). The existing numeric installer-version convention is retained: `GITHUB_RUN_NUMBER` defaults to 1 (package version 1.0.1); this is not a production upgrade policy. Confirm installation, launch, update and removal on real target machines; successful packaging alone is not cross-platform validation. The Windows native jpackage and Linux cross-build NSIS installers are different installer families and are not interchangeable upgrade paths.

The executable JAR defaults to the GUI. The launcher inherits standard input/output and does not create a persistent desktop log. Windows GUI launched without a console may not expose diagnostic output. Profile directories use lowercase `sencentra`; application settings are stored in SQLite. Keep a backup before updating experimental builds. Do not copy one unlocked identity to multiple machines.

## Build a Windows x64 installer on Linux (without CI)

The recommended Linux x86_64 route is rootless Podman. On Fedora install Podman and its rootless networking helper (if not already installed):

```bash
sudo dnf install podman passt
bash scripts/package_windows_podman.sh
```

The wrapper builds a reusable Ubuntu-based image from `packaging/windows/Containerfile` (official Maven 3.9/Temurin 25 base), then runs the existing cross-builder in it using Xvfb. Wine, Java, Maven, MinGW (including windres), NSIS, CairoSVG, Pillow and GTK preparation tools are **inside** the container. No host graphical session or Wine installation is required. Run without sudo. The project is mounted read/write for build output `dist/windows-cross/`. The Windows builder uses a fresh temporary Maven output and staging directory inside its dedicated cache, not the checkout's `target/`. The pre-GTK test runner likewise uses a private temporary Maven output for each invocation, retained until its Java processes finish. These builds do not delete each other's classes; normal `mvn clean package` still uses `target/`. Files are owned by the invoking user through keep-id; Podman applies private SELinux labels to the project and dedicated cache mounts. No host home directory, user profile, display socket or privileged container is mounted. Do not run two Windows installers against the same cache concurrently (shared downloads, Wine prefix and output). Local pre-GTK checks may run alongside the Windows builder; do not edit the source or switch revisions while either is compiling. Initial build requires internet access and several GB of disk; later builds reuse image layers, Maven dependencies and Windows downloads under `~/.cache/sencentra-windows-podman` (override with SENCENTRA_WINDOWS_CACHE outside the checkout). The container is removed at exit; image and cache remain. To refresh the base image explicitly use `podman pull docker.io/library/maven:3.9-eclipse-temurin-25-noble` before rebuilding.

If APT fails with `open (75: Value too large for defined data type)`, the Containerfile uses fresh download directories and the APT root download user only during the rootless image build, with repository signature verification intact. The wrapper explicitly selects a private build user namespace. No host configuration or runtime privileges are changed. If the error persists, inspect `podman info --debug` and `podman unshare cat /proc/self/uid_map /proc/self/gid_map` to diagnose storage and ID mapping. Do not reset Podman storage or disable signature verification as a workaround.

The wrapper uses `--network=pasta` for image build and container run. Keep SELinux enforcing; do not generate a broad allow rule or use host networking to silence alerts. If networking is blocked, inspect Podman and SELinux diagnostics and update Podman, passt and policy packages through Fedora's normal package updates.

For users who already have the tools installed, the direct `python3 scripts/package_windows_linux.py` route remains available (requires CairoSVG, Pillow, native Cairo and MinGW windres on Linux). Both routes build the JAR, download Windows x64 Temurin 25 JRE and UCRT64 GTK, generate resources with Wine, compile the launcher, run the package smoke check and produce the NSIS installer. The target Windows 10/11 x64 machine needs no Java, MSYS2, Wine or Maven.

The downloader checks upstream SHA-256 hashes (Temurin API and MSYS2 repository metadata over HTTPS), records exact package versions/hashes, and rejects missing or ambiguous dependencies. For independent MSYS2 signature verification, provide an already trusted official keyring with `--msys2-keyring /path/to/msys2.gpg` (requires gpgv). Alternatively supply previously verified Windows dependencies with `--gtk-prefix /path/to/ucrt64 --java-home /path/to/windows-jre`. When using Podman, put those files under the mounted project or cache and use their container paths `/workspace/...` or `/cache/...`; the same applies to the optional keyring. The online repository may change during downloads; if an archive disappears or its hash differs, rerun rather than bypass verification. Dependency selection uses the current single repository snapshot, checks exact required versions, and checks other version constraints when pacman's vercmp is installed; it is not a full pacman solver. Retain the package manifest and review corresponding-source obligations before sharing.

If Wine cannot run the Java/GTK smoke check, `bash scripts/package_windows_podman.sh --skip-wine-smoke` (or the same option on the direct builder) is available for building an **unverified** test installer; the GTK cache tools still need Wine. Confirm installation, launch, file transfers and uninstall on actual Windows. This unsigned NSIS installer may trigger SmartScreen; verify its source/checksum before running. Install location is fixed per user (%LOCALAPPDATA%/Programs/Sencentra); uninstall this NSIS build before replacing it. The uninstaller removes only installation files, not the Sencentra profile. Before installing the renamed NSIS build, uninstall any previous SPARK NSIS installation; its install directory and uninstall registry key use the old name. Old user profile files are not deleted or automatically migrated; the renamed application uses its new Sencentra profile path. This is separate from the existing native jpackage installer, not an MSI-compatible upgrade path.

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
