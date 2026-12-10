#!/usr/bin/env bash
set -euo pipefail

mode=$1 src=$2 build=$3 project_version=$4
[[ $(uname -m) == x86_64 ]] || { echo 'This distribution target requires native Linux x86-64.' >&2; exit 1; }
rev=$(git -C "$src" rev-parse HEAD)
release_tag=${SENCENTRA_RELEASE_TAG:-}
if [[ -n $release_tag && ${release_tag#v} != "$project_version" ]]; then
  echo "Release tag $release_tag does not match project version $project_version." >&2
  exit 1
fi
if [[ -n $release_tag ]]; then
  artifact_version=$project_version
else
  artifact_version="$project_version-${rev:0:12}"
fi
dist="$build/dist"
mkdir -p "$dist"

case "$mode" in
  archive)
    stage="$build/linux-stage"
    rm -rf -- "$stage"
    DESTDIR="$stage" "$5" install -C "$build" --no-rebuild
    test -x "$stage$6/sencentra"
    test -s "$stage$7/applications/io.github.q7nm.sencentra.desktop"
    test -s "$stage$7/metainfo/io.github.q7nm.sencentra.metainfo.xml"
    test -s "$stage$8/en/LC_MESSAGES/sencentra.mo"
    artifact="sencentra-linux-x86_64-$artifact_version.tar.gz"
    tar -C "$stage" -czf "$dist/$artifact" .
    ;;
  flatpak)
    python3 "$src/packaging/linux/update-maven-sources.py" --validate
    mkdir -p "$build/flatpak"
    id=io.github.q7nm.sencentra
    branch=devel
    manifest="$src/packaging/linux/$id.yml"
    work="$build/flatpak"
    artifact="sencentra-flatpak-x86_64-$artifact_version.flatpak"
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
    printf 'Project version: %s\nCommit: %s\n' "$project_version" "$rev"
    printf 'Runner: %s\n' "$(uname -smr)"
    if [[ -n $release_tag ]]; then printf 'Release tag: %s\n' "$release_tag"; fi
    cat /etc/os-release
    if [[ $mode == archive ]]; then
      "$5" --version
      cat "$build/BUILD.txt"
    else
      flatpak-builder --version
      printf 'GNOME SDK: %s\n' "$(flatpak info --show-commit org.gnome.Sdk//49)"
      printf 'OpenJDK SDK extension: %s\n' "$(flatpak info --show-commit org.freedesktop.Sdk.Extension.openjdk25//25.08)"
    fi
  } > "$artifact.build.txt"
)
