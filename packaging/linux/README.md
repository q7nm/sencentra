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

## Startup diagnostics

The Flatpak manifest grants `--device=dri` so GTK and Mesa can use the host's render nodes. A usable driver and matching runtime graphics extension are still needed for hardware rendering. To inspect the running sandbox's access, use `flatpak run --command=sh io.github.q7nm.sencentra -c 'ls -l /dev/dri'`. [Flatpak sandbox permissions](https://docs.flatpak.org/en/latest/sandbox-permissions.html)

Sencentra selects its color scheme with `AdwStyleManager`. Libadwaita warns if the legacy `gtk-application-prefer-dark-theme` setting is already true when its display manager is constructed, or if another caller changes it afterward. The application and Flatpak launch scripts contain no setter or override for that property. If the warning persists, inspect GTK's `settings.ini` in the sandbox's `$XDG_CONFIG_HOME/gtk-4.0` and configured system directories and check the active theme's settings. The exact source depends on the affected environment. In a disposable GTK 4.18/Libadwaita 1.7 session, an isolated `gtk-4.0/settings.ini` with `gtk-application-prefer-dark-theme=true` under `[Settings]` reproduced the warning. A fresh configuration without that setting started without the warning. [GTK settings](https://docs.gtk.org/gtk4/class.Settings.html) · [Libadwaita 1.8 implementation](https://github.com/GNOME/libadwaita/blob/1.8.0/src/adw-style-manager.c)

For native focus acceptance, submit the password from the field with Enter and exercise both failed and successful unlock. Open and cancel Restore, switch between backup password and recovery key, choose or cancel a file, and close Restore with Escape. Check that focus returns to the unlock field, that the main window retains its separate startup sizing, and that stderr contains no `GtkText` focus-out warning. The source change releases focus before disabling or hiding the corresponding form. Native acceptance remains pending.
