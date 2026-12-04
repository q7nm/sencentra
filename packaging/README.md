# Sencentra desktop test packages

These are development builds, not signed production releases.

## Download and start

Open the Desktop packages workflow on GitHub Actions, choose the successful run for the commit you want, and download the artifact for your platform. Extract the outer ZIP first. Each artifact includes BUILD.txt and SHA256SUMS.txt. Linux JAR is uploaded independently before attempting the optional portable image. Installers use increasing numeric package versions; the exact Maven version and commit appear in BUILD.txt.

- Windows x64: run the EXE installer. Java 25, GTK and Libadwaita are included; no MSYS2 installation should be required.
- macOS Apple Silicon (aarch64) or Intel (x64): open the matching DMG and copy Sencentra to Applications. Java 25, GTK and Libadwaita are included. These builds are ad-hoc signed, not Developer ID signed or notarized. Gatekeeper may block them. Use only a verified trusted package.
- Linux: run `java -jar Sencentra-...jar` with Java 25 and GTK 4.14+ and Libadwaita 1.5+ installed. Fedora: `sudo dnf install gtk4 libadwaita libnotify`. Ubuntu 24.04+: `sudo apt install libgtk-4-1 libadwaita-1-0 libnotify4`. No Maven required.
- Linux portable: extract the tar.gz without losing executable permissions and run `./Sencentra/bin/Sencentra`. This includes the Java runtime, GTK and Libadwaita libraries built on Ubuntu 24.04 x64. It still needs compatible glibc, system graphics drivers, fonts, and a working desktop session; older distributions may not work.

The executable JAR defaults to the GUI; `--cli` opens the console. The launcher inherits standard input/output and does not create a persistent desktop log. Windows GUI launched without a console may not expose diagnostic output. Profile directory names use lowercase `sencentra` on all platforms. Sencentra settings are stored in SQLite, not in a separate config directory. The application now uses the new Sencentra profile paths; old SPARK paths are not searched or migrated automatically. Network arguments are unchanged. The renamed build uses new cache directories by default; set SENCENTRA_WINDOWS_CACHE to reuse an existing Podman cache if needed. Keep a backup before updating experimental builds. Do not copy one unlocked identity to multiple machines.

## Rebuild locally

Run `mvn clean package -DskipTests` using JDK 25. Native packaging (not the Linux JAR-only build) also needs CairoSVG and Pillow in the Python environment running the packaging script, and native Cairo. Install with `python -m pip install CairoSVG==2.8.2 Pillow==12.3.0` in a virtual environment. On macOS use Homebrew Cairo; on Windows use Cairo in the same MSYS2 UCRT64 prefix as GTK. The scripts generate icons automatically from the canonical SVG; no pre-export step is needed. Install native GTK and Libadwaita for the target platform as shown in the workflow; on Windows set SENCENTRA_GTK_PREFIX to the MSYS2 UCRT64 directory. Run `python scripts/package_desktop.py --platform linux --arch x64` (or windows/macos and the matching architecture). jpackage requires native packaging tools such as WiX on Windows. The script links an explicit Java runtime module set before jpackage, without --bind-services (Temurin JEP 493 does not permit linking jdk.jlink from a runtime image without JMODs). It preserves the native Java launchers required by DistributionLauncher and runs startup smoke checks before producing an installer. A successful build does not replace clean-machine interactive testing.


## Build a Windows x64 installer on Linux (without CI)

The recommended Linux x86_64 route is rootless Podman. On Fedora install Podman and its alternative rootless networking helper (if not already installed):

```bash
sudo dnf install podman slirp4netns
bash scripts/package_windows_podman.sh
```

The wrapper builds a reusable Ubuntu-based image from `packaging/windows/Containerfile` (official Maven 3.9/Temurin 25 base), then runs the existing cross-builder in it using Xvfb. Wine, Java, Maven, MinGW (including windres), NSIS, CairoSVG, Pillow and GTK preparation tools are **inside** the container. No host graphical session or Wine installation is required. Run without sudo. The project is mounted read/write for build output `dist/windows-cross/`. The Windows builder uses a fresh temporary Maven output and staging directory inside its dedicated cache, not the checkout's `target/`. The pre-GTK test runner likewise uses a private temporary Maven output for each invocation, retained until its Java processes finish. These builds do not delete each other's classes; normal `mvn clean package` still uses `target/`. Files are owned by the invoking user through keep-id; Podman applies private SELinux labels to the project and dedicated cache mounts. No host home directory, user profile, display socket or privileged container is mounted. Do not run two Windows installers against the same cache concurrently (shared downloads, Wine prefix and output). Local pre-GTK checks may run alongside the Windows builder; do not edit the source or switch revisions while either is compiling. Initial build requires internet access and several GB of disk; later builds reuse image layers, Maven dependencies and Windows downloads under `~/.cache/sencentra-windows-podman` (override with SENCENTRA_WINDOWS_CACHE outside the checkout). The container is removed at exit; image and cache remain. To refresh the base image explicitly use `podman pull docker.io/library/maven:3.9-eclipse-temurin-25-noble` before rebuilding.

If APT fails with `open (75: Value too large for defined data type)`, the Containerfile uses fresh download directories and the APT root download user only during the rootless image build, with repository signature verification intact. The wrapper explicitly selects a private build user namespace. No host configuration or runtime privileges are changed. If the error persists, inspect `podman info --debug` and `podman unshare cat /proc/self/uid_map /proc/self/gid_map` to diagnose storage and ID mapping. Do not reset Podman storage or disable signature verification as a workaround.

The wrapper explicitly uses `--network=slirp4netns` for both image build and container run to avoid repeated Fedora SELinux denials from `pasta.avx2` (pasta_t attempting to read container_t). This is a per-build workaround, not a change to the host's default networking or SELinux policy. Stop any previous running build before retrying. Keep SELinux enforcing; do not generate a broad allow rule or use host networking to silence the alerts. If needed, update Podman, passt and SELinux policy packages through Fedora's normal package updates.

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

The application ID is `io.github.q7nm.sencentra`. Upstream AppStream metadata, desktop entry and icon resources are documented in [linux/README.md](linux/README.md) and [icons/README.md](icons/README.md). These files are not yet installed by the portable package.
