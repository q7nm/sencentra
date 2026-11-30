# SPARK desktop test packages

These are development builds, not signed production releases.

## Download and start

Open the Desktop packages workflow on GitHub Actions, choose the successful run for the commit you want, and download the artifact for your platform. Extract the outer ZIP first. Each artifact includes BUILD.txt and SHA256SUMS.txt. Linux JAR is uploaded independently before attempting the optional portable image. Installers use increasing numeric package versions; the exact Maven version and commit appear in BUILD.txt.

- Windows x64: run the EXE installer. Java 25 and GTK are included; no MSYS2 installation should be required.
- macOS Apple Silicon (aarch64) or Intel (x64): open the matching DMG and copy SPARK to Applications. Java 25 and GTK are included. These builds are ad-hoc signed, not Developer ID signed or notarized. Gatekeeper may block them. Use only a verified trusted package.
- Linux: run `java -jar SPARK-...jar` with Java 25 and GTK 4.10+ installed. Fedora: `sudo dnf install gtk4 libnotify`. Ubuntu 24.04+: `sudo apt install libgtk-4-1 libnotify4`. No Maven required.
- Linux portable: extract the tar.gz without losing executable permissions and run `./SPARK/bin/SPARK`. This includes the Java runtime and GTK libraries built on Ubuntu 24.04 x64. It still needs compatible glibc, system graphics drivers, fonts, and a working desktop session; older distributions may not work.

The executable JAR defaults to the GUI; `--cli` opens the console. Existing profile location and network arguments are unchanged. Keep a backup before updating experimental builds. Do not copy one unlocked identity to multiple machines.

## Rebuild locally

Run `mvn clean package -DskipTests` using JDK 25. Install native GTK for the target platform as shown in the workflow; on Windows set SPARK_GTK_PREFIX to the MSYS2 UCRT64 directory. Run `python scripts/package_desktop.py --platform linux --arch x64` (or windows/macos and the matching architecture). jpackage requires native packaging tools such as WiX on Windows. The script links an explicit Java runtime module set before jpackage, without --bind-services (Temurin JEP 493 does not permit linking jdk.jlink from a runtime image without JMODs). It preserves the native Java launchers required by DistributionLauncher and runs startup smoke checks before producing an installer. A successful build does not replace clean-machine interactive testing.


## Build a Windows x64 installer on Linux (without CI)

On Fedora x86_64, install the host tools (JDK 25 and Maven must already be available):

```bash
sudo dnf install wine bsdtar mingw64-gcc mingw64-nsis
python3 scripts/package_windows_linux.py
```

On Debian/Ubuntu the equivalent host packages are usually `wine`, `libarchive-tools`, `gcc-mingw-w64-x86-64`, and `nsis`. Run as a normal user in a graphical desktop session for Wine. This alternative does not use Windows jpackage or WiX. It builds the executable JAR on Linux, downloads the Windows x64 Temurin 25 JRE and the MSYS2 UCRT64 GTK dependency closure, prepares schemas and GdkPixbuf loader cache using Wine, cross-compiles a small Windows launcher, runs the existing package smoke check under Wine, and creates a per-user NSIS installer. Downloads are cached in ~/.cache/spark-windows-cross; the installer and SHA-256 file are in dist/windows-cross/. The target Windows machine does not need Java, MSYS2, Wine, or Maven. Windows 10/11 x64 is the intended target.

The downloader checks upstream SHA-256 hashes (Temurin API and MSYS2 repository metadata over HTTPS), records exact package versions/hashes, and rejects missing or ambiguous dependencies. For independent MSYS2 signature verification, provide an already trusted official keyring with `--msys2-keyring /path/to/msys2.gpg` (requires gpgv). Alternatively supply previously verified Windows dependencies with `--gtk-prefix /path/to/ucrt64 --java-home /path/to/windows-jre`. The online repository may change during downloads; if an archive disappears or its hash differs, rerun rather than bypass verification. Dependency selection uses the current single repository snapshot, checks exact required versions, and checks other version constraints when pacman's vercmp is installed; it is not a full pacman solver. Retain the package manifest and review corresponding-source obligations before sharing.

If Wine cannot run the Java/GTK smoke check, `--skip-wine-smoke` is available for building an **unverified** test installer; the GTK cache tools still need Wine. Confirm installation, launch, file transfers and uninstall on actual Windows. This unsigned NSIS installer may trigger SmartScreen; verify its source/checksum before running. Install location is fixed per user (%LOCALAPPDATA%/Programs/SPARK); uninstall this NSIS build before replacing it. The uninstaller removes only installation files, not the SPARK profile. This is separate from the existing native jpackage installer, not an MSI-compatible upgrade path.

## Third-party components and source

The original Java dependency JARs remain intact in SPARK.jar, including their upstream license and notice resources. The bundled Temurin runtime contains its legal notices. Native dependency package versions and available license/copyright notices are included in the application's notices directory. SPARK's GPLv3 source is available at the commit in BUILD.txt. Native package sources and build recipes can be obtained from:

- MSYS2 MINGW packages: https://github.com/msys2/MINGW-packages and https://packages.msys2.org/
- Homebrew formulae: https://github.com/Homebrew/homebrew-core and https://formulae.brew.sh/
- Ubuntu source packages: https://launchpad.net/ubuntu/+source
- GTK and related libraries: https://gitlab.gnome.org/GNOME/
- Eclipse Temurin: https://github.com/adoptium/temurin-build
- Maven dependencies: https://repo.maven.apache.org/maven2/

Before public distribution, review all third-party license/source obligations and verify the corresponding source for the exact shipped versions is available. These packages do not claim independent security certification or compatibility with all host versions.

## Future Linux desktop integration

The application ID is `io.github.q7nm.spark-p2p`. Upstream AppStream metadata, desktop entry and icon resources are documented in [linux/README.md](linux/README.md) and [icons/README.md](icons/README.md). These files are not yet installed by the portable package.
