#!/usr/bin/env bash
set -euo pipefail

src=$1 build=$2 maven=$3 java=$4 checks=$5
shift 5
cd "$src"
case "$(uname -s)" in
  MSYS*|MINGW*|UCRT*) build=$(cygpath -am "$build"); src=$(cygpath -am "$src"); maven=${maven%.cmd}; java=$(cygpath -am "$java") ;;
esac
if [[ $checks == regression ]]; then
  exec "$maven" -B -ntp -f "$src/pom.xml" "-Dsencentra.build.directory=$build/regression" "$@" clean verify
fi

fingerprint=$(
  find src data -type f -exec cksum {} + | LC_ALL=C sort
  cksum pom.xml LICENSE packaging/build-java.sh packaging/read-version.py
  printf '%s\n' "$checks" "$@" "${JAVA_HOME:-}"
  "$java" -version 2>&1
  git rev-parse HEAD 2>/dev/null || printf '%s\n' archive
  git status --porcelain --untracked-files=no 2>/dev/null || true
)
if [[ -s $build/sencentra.jar && -s $build/java.inputs && -s $build/BUILD.txt && -s $build/java-sha256.txt && -d $build/lib ]] &&
   [[ $(cat "$build/java.inputs") == "$fingerprint" ]]; then
  exit
fi

rm -f -- "$build/java.inputs" "$build/sencentra.jar"
rm -rf -- "$build/lib"
goals=(clean package)
if [[ $checks == checks ]]; then
  goals=(clean verify -DskipITs)
else
  goals+=(-Dmaven.test.skip=true -Djacoco.skip=true)
fi
"$maven" -B -ntp -Pdistribution -f "$src/pom.xml" \
  "-Dsencentra.build.directory=$build/maven" -Dsencentra.build.finalName=sencentra \
  "-Dsencentra.jar.directory=$build" "$@" "${goals[@]}"

if [[ $checks == checks ]]; then
  test -s "$build/sencentra.jar"
  "$(dirname "$java")/jar" --list --file "$build/sencentra.jar" | grep -Fx 'sencentra-icons.gresource'
  for library in gtk adw sqlite-jdbc; do
    compgen -G "$build/lib/$library-*.jar" >/dev/null
  done
  "$java" --enable-native-access=ALL-UNNAMED -Dsencentra.launch.direct=true \
    -jar "$build/sencentra.jar" --help | grep -F -- '--help'
fi
(
  cd "$build"
  if command -v sha256sum >/dev/null; then
    sha256sum sencentra.jar lib/*.jar
  else
    shasum -a 256 sencentra.jar lib/*.jar
  fi
) > "$build/java-sha256.txt"
{
  printf 'Project version: %s\n' "$(python3 packaging/read-version.py)"
  git log -1 --format='Commit: %H%nSource date: %cs' 2>/dev/null || printf '%s\n' 'Source: archive'
  "$java" -version 2>&1
} > "$build/BUILD.txt"
printf '%s\n' "$fingerprint" > "$build/java.inputs"
