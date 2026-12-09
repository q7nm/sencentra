#!/usr/bin/env bash
set -euo pipefail
case "$2" in
  /*) out="${DESTDIR:-}$2" ;;
  *) out="${MESON_INSTALL_DESTDIR_PREFIX}/$2" ;;
esac
install -d "$out/lib"
install -m 644 "$1/sencentra.jar" "$out/"
install -m 644 "$1"/lib/*.jar "$out/lib/"
install -m 644 "$1/java-sha256.txt" "$1/BUILD.txt" "$out/"
