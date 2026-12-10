#!/usr/bin/env bash
set -euo pipefail

src=$1 build=$2 platform=$3 installer_version=$4 checks=$5 project_version=${6:-$installer_version}
work="$build/native-stage"
if [[ $platform == windows ]]; then
  image=image/Sencentra
  launcher=$image/Sencentra.exe
  cli=$image/Sencentra-cli.exe
else
  image=image/Sencentra.app
  launcher=$image/Contents/MacOS/Sencentra
  cli=$image/Contents/MacOS/Sencentra-cli
fi

package_check() (
  cd "$work"
  unset GTK_DATA_PREFIX GTK_EXE_PREFIX GDK_PIXBUF_MODULE_FILE GDK_PIXBUF_MODULEDIR
  unset DYLD_LIBRARY_PATH GI_TYPELIB_PATH GSETTINGS_SCHEMA_DIR GTK_PATH JAVA_HOME
  marker="$PWD/package-check.ok"
  rm -f -- "$marker"
  if [[ $platform == windows ]]; then
    marker=$(cygpath -am "$marker")
    export PATH="/c/Windows/System32:/c/Windows"
  else
    export PATH="/usr/bin:/bin:/usr/sbin:/sbin"
  fi
  export SENCENTRA_PACKAGE_CHECK_MARKER=$marker
  "relocated $launcher" "$1"
  test -s package-check.ok
  if [[ $1 == --package-check ]]; then
    output=$("relocated $cli" --help)
    [[ $output == *--help* ]]
  fi
)

if [[ $checks == gui-check ]]; then
  [[ -f "$work/relocated $launcher" ]] || {
    echo 'Build the checked installer with Meson before running the GUI smoke check.' >&2
    exit 1
  }
  package_check --package-gui-check
  exit
fi
: "${JAVA_HOME:?Set JAVA_HOME to a native JDK 25}"
[[ $installer_version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
if [[ -n ${SENCENTRA_RELEASE_TAG:-} && ${SENCENTRA_RELEASE_TAG#v} != "$project_version" ]]; then
  echo "Release tag $SENCENTRA_RELEASE_TAG does not match project version $project_version." >&2
  exit 1
fi
[[ -d $build && -f $build/sencentra.jar ]]
rm -rf -- "$work"
mkdir -p "$work/input/gtk" "$work/input/notices" "$work/input/locale" "$work/installers"
cd "$work"
gtk="$PWD/input/gtk"
notice="$PWD/input/notices"
cp "$build/sencentra.jar" input/
cp -R "$build/lib" input/
cp "$src/LICENSE" "$notice/Sencentra-LICENSE.txt"
shopt -s nullglob
for catalog in "$build"/po/*/LC_MESSAGES/sencentra.mo; do
  lang=$(basename "$(dirname "$(dirname "$catalog")")")
  install -d "input/locale/$lang/LC_MESSAGES"
  install -m 644 "$catalog" "input/locale/$lang/LC_MESSAGES/"
done
git -C "$src" log -1 --format='Commit: %H%nSource date: %cs' > "$notice/BUILD.txt"
{
  printf 'Platform: %s/%s\nProject version: %s\nInstaller version: %s\n' "$platform" "$(uname -m)" "$project_version" "$installer_version"
  if [[ -n ${SENCENTRA_RELEASE_TAG:-} ]]; then printf 'Release tag: %s\n' "$SENCENTRA_RELEASE_TAG"; fi
  if [[ -n $(git -C "$src" status --porcelain --untracked-files=normal) ]]; then printf 'Dirty: yes\n'; fi
  "$JAVA_HOME/bin/java" -version 2>&1
} >> "$notice/BUILD.txt"

svg="$src/data/icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg"
if [[ $platform == windows ]]; then
  [[ ${MSYSTEM:-} == UCRT64 && $(uname -m) == x86_64 ]]
  prefix=$(cygpath -au "${SENCENTRA_GTK_PREFIX:-/ucrt64}")
  [[ $prefix == /ucrt64 ]] || { echo 'Build inside the selected UCRT64 installation' >&2; exit 1; }
  roots=(gtk4 libadwaita adwaita-icon-theme shared-mime-info gdk-pixbuf2 librsvg)
  for root in "${roots[@]}"; do
    LC_ALL=C pactree -ul "mingw-w64-ucrt-x86_64-$root" | sed -E 's/=[^=]+$//'
  done > packages.raw
  sort -u packages.raw > packages
  if grep -vE '^mingw-w64-ucrt-x86_64-[A-Za-z0-9@._+-]+$' packages; then
    echo 'Unexpected UCRT64 package dependency' >&2
    exit 1
  fi
  mapfile -t packages < packages
  pacman -Q "${packages[@]}" > "$notice/msys2-packages.txt"
  pacman -Qlq "${packages[@]}" | LC_ALL=C sort -u | awk '
    /^\/ucrt64\// && !/\/$/ {
      sub("^/ucrt64/", "")
      if ($0 ~ /^bin\/[^/]+\.dll$/ || $0 ~ /^lib\/gdk-pixbuf-2.0\/[^/]+\/loaders\/[^/]+\.dll$/ ||
          $0 ~ /^share\/(glib-2.0\/schemas|icons\/(Adwaita|hicolor)|mime|gtk-4.0|themes|locale|licenses)\// ||
          $0 ~ /^etc\/fonts\//) print
    }' > native-files
  tar -C "$prefix" -cf - -T native-files | tar -C "$gtk" -xf -
  mv "$gtk/share/licenses" "$notice/msys2"
  test -s "$gtk/bin/libgtk-4-1.dll"
  test -s "$gtk/bin/libadwaita-1-0.dll"
  test -s "$gtk/bin/libintl-8.dll"
  export PATH="$gtk/bin:$PATH"
  for library in "$gtk"/bin/*.dll; do
    file "$library" | grep -Eq 'PE32\+.*x86-64'
  done
  schemas_tool="$prefix/bin/glib-compile-schemas"
  mime_tool="$prefix/bin/update-mime-database"
  pixbuf_tool="$prefix/bin/gdk-pixbuf-query-loaders"
  rsvg-convert -w 256 -h 256 -o icon.png "$svg"
  magick icon.png -define icon:auto-resize=256,128,64,48,32,16 icon.ico
  icon=icon.ico
  pack=exe
  printf '%s\n' 'win-console=true' 'arguments=--cli' 'win-shortcut=false' 'win-menu=false' > cli.properties
  launcher_options=(--add-launcher Sencentra-cli=cli.properties)
  installer_options=(--win-per-user-install --win-menu --win-shortcut
    --win-upgrade-uuid 9ea812d3-83eb-4bc8-94db-c1f099fa94b6)
  hash=(sha256sum)
else
  eval "$(brew shellenv)"
  python3 "$src/packaging/macos/relocate.py" "$gtk" "$notice"
  for library in libgtk-4.dylib libadwaita-1.dylib; do
    lipo -verify_arch "$(uname -m)" "$gtk/lib/$library"
  done
  schemas_tool="$(brew --prefix glib)/bin/glib-compile-schemas"
  mime_tool="$(brew --prefix shared-mime-info)/bin/update-mime-database"
  pixbuf_tool="$(brew --prefix gdk-pixbuf)/bin/gdk-pixbuf-query-loaders"
  mkdir Sencentra.iconset
  rsvg-convert -w 1024 -h 1024 -o icon.png "$svg"
  for size in 16 32 128 256 512; do
    sips -z "$size" "$size" icon.png --out "Sencentra.iconset/icon_${size}x${size}.png" >/dev/null
    double=$((size * 2))
    sips -z "$double" "$double" icon.png --out "Sencentra.iconset/icon_${size}x${size}@2x.png" >/dev/null
  done
  iconutil -c icns Sencentra.iconset -o Sencentra.icns
  cp Sencentra.icns input/
  icon=Sencentra.icns
  pack=dmg
  printf '%s\n' 'arguments=--cli' > cli.properties
  launcher_options=(--mac-package-name Sencentra --mac-package-identifier io.github.q7nm.sencentra
    --add-launcher Sencentra-cli=cli.properties)
  installer_options=()
  hash=(shasum -a 256)
fi

rm -f "$gtk/share/glib-2.0/schemas/gschemas.compiled" "$gtk/share/mime/mime.cache"
"$schemas_tool" --strict "$gtk/share/glib-2.0/schemas"
"$mime_tool" "$gtk/share/mime"
loaders=("$gtk"/lib/gdk-pixbuf-2.0/*/loaders/*.{dll,so,dylib})
if (( ${#loaders[@]} )); then
  if [[ $platform == windows ]]; then
    "$pixbuf_tool" "${loaders[@]}" | awk '
      /^"[^"[:cntrl:]]+\.dll"[[:space:]]*$/ {
        gsub(/\\\\/, "/")
        if (!match($0, /\/lib\/gdk-pixbuf-2\.0\//)) {
          print "Unexpected GdkPixbuf module path: " $0 > "/dev/stderr"
          exit 1
        }
        $0 = "\"@SENCENTRA_GTK@" substr($0, RSTART)
      } { print }
    ' > "$gtk/loaders.cache.in"
  else
    "$pixbuf_tool" "${loaders[@]}" | awk '
      /^"/ {
        gsub(/\\\\/, "/")
        if (!match($0, /\/lib\/gdk-pixbuf-2\.0\//)) exit 1
        $0 = "\"@SENCENTRA_GTK@" substr($0, RSTART)
      } { print }
    ' > "$gtk/loaders.cache.in"
  fi
  grep -F 'image/svg+xml' "$gtk/loaders.cache.in" >/dev/null
else
  echo 'No GdkPixbuf modules staged' >&2
  exit 1
fi

(
  cd input
  "${hash[@]}" sencentra.jar lib/*.jar > notices/java-sha256.txt
)
modules=java.se,jdk.unsupported,jdk.crypto.ec,jdk.crypto.cryptoki,jdk.localedata,jdk.charsets,jdk.zipfs,jdk.accessibility,jdk.management,jdk.net,jdk.security.auth,jdk.security.jgss,jdk.unsupported.desktop
"$JAVA_HOME/bin/jlink" --add-modules "$modules" --output runtime \
  --strip-debug --no-header-files --no-man-pages
"$JAVA_HOME/bin/jpackage" --type app-image --name Sencentra --app-version "$installer_version" --vendor Sencentra \
  --input input --main-jar sencentra.jar --main-class io.github.q7nm.sencentra.packaging.DistributionLauncher \
  --dest image --runtime-image runtime --icon "$icon" --java-options '-Dsencentra.bundle.root=$APPDIR' \
  "${launcher_options[@]}"

if [[ $platform == darwin ]]; then
  codesign --force --deep --sign - "$image"
  codesign --verify --deep --strict "$image"
fi
if [[ $checks == checks ]]; then
  test -s input/locale/en/LC_MESSAGES/sencentra.mo
  test -f "$launcher"
  test -f "$cli"
  mv image 'relocated image'
  package_check --package-check
  image="relocated $image"
fi

"$JAVA_HOME/bin/jpackage" --type "$pack" --name Sencentra --app-image "$image" \
  --dest installers "${installer_options[@]}"
(
  cd installers
  artifacts=(*."$pack")
  [[ ${#artifacts[@]} == 1 ]]
  "${hash[@]}" "${artifacts[0]}" > "${artifacts[0]}.sha256"
)
mkdir -p "$build/dist"
for artifact in installers/*."$pack"; do
  test -s "$artifact"
  test -s "$artifact.sha256"
  cp "$artifact" "$artifact.sha256" "$build/dist/"
done
cp "$notice/BUILD.txt" "$build/dist/Sencentra-$platform-$(uname -m)-$project_version.build.txt"
