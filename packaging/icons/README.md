# Application icons

The canonical application artwork is the SVG in `data/icons/hicolor/scalable/apps`. Linux installs it directly. GTK also uses the symbolic SVG in `data/icons/hicolor/symbolic/apps`.

Native package builds render the existing SVG using `rsvg-convert`. Windows builds a multi-resolution ICO with ImageMagick. macOS creates the iconset with `sips` and converts it with `iconutil`.
