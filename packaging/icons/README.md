# Application and interface icons

`data/icons/hicolor/scalable/apps` and `data/icons/hicolor/symbolic/apps` contain the system integration icons. Linux installs those files in the standard theme directories. Native packaging uses the existing application SVG to generate ICO on Windows and ICNS on macOS.

The 42 interface SVGs live in `src/main/resources/icons/`, grouped into `actions`, `categories`, `status` and `mimetypes`. Each uses a 24 × 24 view box and a unique `sencentra-` name. The 36 `-symbolic.svg` files represent the original strokes as filled vector contours, which GTK can recolor across supported versions. The other six preserve the original message, composer and connection colors.

Maven invokes `glib-compile-resources` from its resource phase and embeds the resulting `sencentra-icons.gresource` in both JAR variants. Meson delegates that phase to Maven, and SVG edits participate in its existing source fingerprint. GLib registers the binary at startup on first icon use. GTK resolves each image’s private `resource://` file through `IconTheme`, using the widget's scale and theme colors for symbolic icons. Only the system integration icons are installed in the system theme.

The build checks compare the Java enum, the manifest and the SVG inventory, verify the compiled resource entry, and check native GResource lookup through `PackageCheck`. Native visual acceptance is part of the graphical platform checks.
