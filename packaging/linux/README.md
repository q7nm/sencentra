# Linux desktop metadata

The canonical application ID is `io.github.q7nm.spark-p2p`, matching the upstream repository. The Java package namespace, Maven coordinates and profile paths do not change.

The metadata and artwork are upstream sources in `src/main/resources/` (also included in the Maven JAR). For a future Linux package, install the following files from this resource directory under the package's share directory, preserving relative paths:

- `metainfo/io.github.q7nm.spark-p2p.metainfo.xml`
- `applications/io.github.q7nm.spark-p2p.desktop`
- `icons/hicolor/scalable/apps/io.github.q7nm.spark-p2p.svg`
- `icons/hicolor/symbolic/apps/io.github.q7nm.spark-p2p-symbolic.svg`

Use `/usr/share` for a normal system installation and `/app/share` inside Flatpak. The desktop entry expects an executable named `spark-p2p` on PATH (install the launcher as `/usr/bin/spark-p2p` or `/app/bin/spark-p2p`, respectively). This change does not install that launcher, register icons on the host or modify the existing portable Linux image. The desktop entry deliberately has no D-Bus activation flag because the current launcher has no D-Bus activation contract.

## Validation and release preparation

```sh
appstreamcli validate --no-net --pedantic src/main/resources/metainfo/io.github.q7nm.spark-p2p.metainfo.xml
desktop-file-validate src/main/resources/applications/io.github.q7nm.spark-p2p.desktop
```

The independent `Desktop metadata validation` GitHub Actions workflow runs both commands on Ubuntu 24.04 on every push, pull request and manual dispatch, without Maven or desktop builds. The AppStream check is offline and includes pedantic diagnostics, with normal validator exit-code handling (not strict release validation). Desktop Entry validation still runs if AppStream validation fails, provided installation succeeded. No diagnostic suppression is configured. Local XML parsing, consistency checks and GLib's `g_application_id_is_valid` succeeded when the metadata was introduced; the two command-line validators were not available locally. Validate the installed tree as well once the launcher and native package integration exist.

No release version, dates, releases block or invented screenshots are included at the owner's request. Before Flathub submission add real releases and their notes, screenshots from a working build, verify the OARS questionnaire (currently unrestricted text chat is marked intense), and review licensing and security claims. The metadata license FSFAP is scoped to the MetaInfo text; project license GPL-3.0-only is the conservative interpretation of the existing GPLv3 LICENSE without an explicit later-version grant. The owner should confirm both license choices before publication. The developer name uses the repository owner handle. The XML and desktop entry are AI-assisted upstream metadata, subject to owner review and future Flathub disclosure. No Flatpak manifest or submission is included.

See https://www.freedesktop.org/software/appstream/docs/sect-Metadata-Application.html and https://docs.flathub.org/docs/for-app-authors/metainfo-guidelines.
