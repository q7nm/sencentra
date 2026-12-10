# Linux packaging

For a regular Linux installation, follow the [Meson build instructions](../README.md#linux). The native archive uses the system JDK, GTK 4 and Libadwaita. Linux packaging currently targets x86_64.

## Flatpak

Install Flatpak and flatpak-builder, then add Flathub and the GNOME 49 SDK with the OpenJDK 25 extension:

```sh
flatpak remote-add --user --if-not-exists flathub https://flathub.org/repo/flathub.flatpakrepo
flatpak install --user flathub org.gnome.Platform//49 org.gnome.Sdk//49 \
  org.freedesktop.Sdk.Extension.openjdk25//25.08
```

Build and install:

```sh
meson setup build-meson --prefix=/usr
meson compile -C build-meson flatpak-bundle
flatpak install --user build-meson/dist/*.flatpak
```

Run the application or its CLI:

```sh
flatpak run --user io.github.q7nm.sencentra
flatpak run --user io.github.q7nm.sencentra --cli
```

The bundle, SHA-256 checksum and build information are written to build-meson/dist/.

## Offline Maven dependencies

Flatpak Builder downloads the artifacts listed in maven-sources.json and verifies their SHA-256 checksums. Maven then builds against that local repository in offline mode. The source list currently uses Maven Central.

After changing dependencies or Maven plugins in pom.xml, regenerate the list:

```sh
meson compile -C build-meson flatpak-maven-sources-update
```

This resolves dependencies into a clean temporary Maven repository and rewrites maven-sources.json. To check for changes without modifying the file:

```sh
meson compile -C build-meson flatpak-maven-sources-check
```

Both commands require Maven and network access. The Flatpak build validates the manifest before downloading sources; the offline Maven build then confirms that all required artifacts are present.
