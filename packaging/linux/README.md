# Linux installation and Flatpak

See the [build instructions](../README.md) for a regular Meson installation. The installed launcher uses the configured prefix and can run in a single JVM. Meson installs the desktop file and AppStream metadata and registers the original SVG icons through the standard resource directories.

## Flatpak

Install `flatpak-builder` and configure Flathub for the build user. GNOME 49 uses the Freedesktop 25.08 SDK extension branch.

```sh
flatpak install --user flathub org.gnome.Platform//49 org.gnome.Sdk//49 \
  org.freedesktop.Sdk.Extension.openjdk25//25.08
meson setup build-meson --prefix=/usr
meson compile -C build-meson flatpak-bundle
flatpak install --user build-meson/dist/*.flatpak
flatpak run --user io.github.q7nm.sencentra
flatpak run --user io.github.q7nm.sencentra --cli
```

Meson stages the bundle and its checksum in `build-meson/dist/`. The manifest builds the checked-out project and pins Maven and its offline artifact inputs by SHA-256. It builds with `-Dchecks=false` in the sandbox. Maven uses the GNOME SDK’s `glib-compile-resources` to embed the interface icons offline. Run the Meson checks in the host build before publishing. The sandbox permits peer networking and desktop display. File chooser access uses desktop integration, and application files are stored in the app's own XDG directories.

When POM dependencies or plugins change, resolve the Maven closure from Central into a fresh local repository with `mvn -Pdistribution -Dmaven.repo.local=/path/to/cache org.apache.maven.plugins:maven-dependency-plugin:3.11.0:go-offline`. Refresh the file entries in `maven-sources.json` using each resolved JAR or POM's repository-relative path, Central URL and SHA-256. Verify the resulting offline build before release.
