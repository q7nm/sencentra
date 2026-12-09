#!/usr/bin/env bash
set -euo pipefail

mode=$1 src=$2 build=$3
[[ $(uname -m) == x86_64 ]] || { echo 'This distribution target requires native Linux x86-64.' >&2; exit 1; }
rev=$(git -C "$src" rev-parse HEAD)
dist="$build/dist"
mkdir -p "$dist"

case "$mode" in
  archive)
    stage="$build/linux-stage"
    rm -rf -- "$stage"
    DESTDIR="$stage" "$4" install -C "$build" --no-rebuild
    test -x "$stage$5/sencentra"
    test -s "$stage$6/applications/io.github.q7nm.sencentra.desktop"
    test -s "$stage$6/metainfo/io.github.q7nm.sencentra.metainfo.xml"
    test -s "$stage$7/en/LC_MESSAGES/sencentra.mo"
    artifact="sencentra-linux-x86_64-$rev.tar.gz"
    tar -C "$stage" -czf "$dist/$artifact" .
    ;;
  flatpak)
    mkdir -p "$build/flatpak"
    id=io.github.q7nm.sencentra
    branch=devel
    manifest="$src/packaging/linux/$id.yml"
    work="$build/flatpak"
    artifact="sencentra-flatpak-x86_64-$rev.flatpak"
    repo="$work/repo"
    flatpak-builder --user --arch=x86_64 --force-clean --default-branch="$branch" \
      --state-dir="$work/state" --repo="$repo" "$work/stage" "$manifest"
    flatpak build-bundle --arch=x86_64 --runtime-repo=https://flathub.org/repo/flathub.flatpakrepo \
      "$repo" "$dist/$artifact" "$id" "$branch"
    ;;
  *) exit 2 ;;
esac
test -s "$dist/$artifact"
(
  cd "$dist"
  sha256sum "$artifact" > "$artifact.sha256"
  {
    printf 'Commit: %s\n' "$rev"
    printf 'Runner: %s\n' "$(uname -smr)"
    cat /etc/os-release
    if [[ $mode == archive ]]; then
      "$4" --version
      cat "$build/BUILD.txt"
    else
      flatpak-builder --version
      printf 'GNOME SDK: %s\n' "$(flatpak info --show-commit org.gnome.Sdk//49)"
      printf 'OpenJDK SDK extension: %s\n' "$(flatpak info --show-commit org.freedesktop.Sdk.Extension.openjdk25//25.08)"
    fi
  } > "$artifact.build.txt"
)
