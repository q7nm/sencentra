<p align="center">
  <img src="data/icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg" alt="Sencentra" width="128" />
</p>

# Sencentra

Sencentra is a peer-to-peer messaging application written in Java, with a GTK 4 and Libadwaita desktop interface. It lets you exchange end-to-end encrypted messages and files without a central messaging server, using direct connections or relay nodes when needed.

Sencentra is under active development. It is not production-ready and has not undergone an independent security audit.

## Installation

Development builds use Meson for Linux installation and Flatpak, Windows x64 EXE, and Intel or Apple Silicon macOS DMG. An executable JAR is also available through Maven. Native packages still require platform validation and are not production releases.

See the [distribution build instructions](packaging/README.md).

## Build and run

Requirements: Java 25, Maven 3.9 or newer, and GLib’s `glib-compile-resources` on PATH. The desktop interface also requires GTK 4.14+ and Libadwaita 1.5+.

```sh
mvn clean package
java -jar target/sencentra-0.1.0-SNAPSHOT.jar
```

For the console interface, append `--cli` to the launch command.

## Development

Run `mvn test` for unit and component tests and `mvn verify` for the full suite, including loopback and packaged CLI checks. See [test commands and coverage](docs/validation.md).

- [Architecture](docs/architecture.md)
- [Verification status](docs/validation.md)
- [Report an issue](https://github.com/q7nm/sencentra/issues)

## License

Sencentra is licensed under the [GNU General Public License, version 3](LICENSE) (GPL-3.0-only).
