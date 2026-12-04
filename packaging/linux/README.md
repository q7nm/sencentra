# Linux desktop metadata

The canonical application ID is `io.github.q7nm.sencentra`. The Maven artifact ID is `sencentra` and the Java package namespace is `io.github.q7nm.sencentra`; profile directories now use `sencentra`, without automatic migration from the old name.

The canonical desktop integration sources are in `data/`, following the layout used by GNOME applications. Maven includes the icon SVGs at their original classpath locations; the MetaInfo and Desktop Entry are distribution files, not JAR resources. For a future Linux package, install from the repository into the package's share directory as follows:

| Source | Destination relative to share directory |
| --- | --- |
| `data/io.github.q7nm.sencentra.metainfo.xml` | `metainfo/io.github.q7nm.sencentra.metainfo.xml` |
| `data/io.github.q7nm.sencentra.desktop` | `applications/io.github.q7nm.sencentra.desktop` |
| `data/icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg` | `icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg` |
| `data/icons/hicolor/symbolic/apps/io.github.q7nm.sencentra-symbolic.svg` | `icons/hicolor/symbolic/apps/io.github.q7nm.sencentra-symbolic.svg` |

Use `/usr/share` for a normal system installation and `/app/share` inside Flatpak. The desktop entry expects an executable named `sencentra` on PATH (install the launcher as `/usr/bin/sencentra` or `/app/bin/sencentra`, respectively). This change does not install that launcher, register icons on the host or modify the existing portable Linux image. The desktop entry deliberately has no D-Bus activation flag because the current launcher has no D-Bus activation contract.

## Development launch (Maven)

For GNOME/KDE on Linux, register the desktop entry and icon for your current user:

```sh
python3 scripts/install_dev_desktop.py
mvn compile exec:exec@gtk
```

The optional script copies the existing icons into the current user's XDG data directory and creates a development desktop entry with the same application ID, a Maven command and the checkout working directory. It does not need sudo, install a package or alter profile data. Run in the normal desktop environment, not with a test profile's isolated XDG_DATA_HOME. It refuses to overwrite conflicting files unless you explicitly pass `--replace`. A user-local desktop entry may shadow a system-installed Sencentra; remove the development entry when switching to an installed package. If you registered the old application ID, remove the old user-local desktop entry and icon files only after checking that they belong to the previous checkout; the helper does not delete them automatically. Re-register with the new ID using the command above. The launcher depends on the checkout, Maven and your Java environment. If the launcher has no JDK on its PATH, start with Maven from a terminal instead.

Restart Sencentra to check its taskbar/dock icon. Wayland shells match the application ID to the desktop file and installed icon; GTK's window icon is only a fallback where the platform supports it. A generic icon can persist if the compositor has not matched or reloaded the desktop entry. The app does not automatically install desktop metadata on launch.

## Validation and release preparation

```sh
appstreamcli validate --no-net --pedantic data/io.github.q7nm.sencentra.metainfo.xml
desktop-file-validate data/io.github.q7nm.sencentra.desktop
```

The `Desktop metadata validation` workflow is disabled in this development branch. Its retained definition runs both commands on Ubuntu 24.04 without Maven or desktop builds when enabled. The AppStream check is offline and includes pedantic diagnostics, with normal validator exit-code handling (not strict release validation). Desktop Entry validation still runs if AppStream validation fails, provided installation succeeded. No diagnostic suppression is configured. Local XML parsing, consistency checks and GLib's `g_application_id_is_valid` succeeded when the metadata was introduced; the two command-line validators were not available locally. Both official validators succeeded in CI at parent `429fabd`; the renamed metadata still requires local validation. Validate the installed tree as well once the launcher and native package integration exist.

No release version, dates, releases block or invented screenshots are included at the owner's request. Before Flathub submission add real releases and their notes, screenshots from a working build, verify the OARS questionnaire (currently unrestricted text chat is marked intense), and review licensing and security claims. The metadata license FSFAP is scoped to the MetaInfo text; project license GPL-3.0-only is the conservative interpretation of the existing GPLv3 LICENSE without an explicit later-version grant. The owner should confirm both license choices before publication. The developer name uses the repository owner handle. The XML and desktop entry are AI-assisted upstream metadata, subject to owner review and future Flathub disclosure. No Flatpak manifest or submission is included.

See https://www.freedesktop.org/software/appstream/docs/sect-Metadata-Application.html and https://docs.flathub.org/docs/for-app-authors/metainfo-guidelines.
