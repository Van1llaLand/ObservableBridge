#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${EXOLEAF_API_CLASSPATH:?Set EXOLEAF_API_CLASSPATH to the ExoLeaf leaf-api JAR and API dependencies}"
javac_version=$(javac -version 2>&1 | sed -E 's/^javac ([0-9]+).*/\1/')
if [[ ! "$javac_version" =~ ^[0-9]+$ ]] || (( javac_version < 25 )); then
    echo "Building against the current ExoLeaf API requires JDK 25 or newer." >&2
    exit 1
fi
mkdir -p build
classes=$(mktemp -d build/classes.XXXXXX)
trap 'rm -rf -- "$classes"' EXIT
mapfile -t sources < <(find src/main/java -name '*.java' -print | sort)
javac --release 21 -Xlint:deprecation -Werror -cp "$EXOLEAF_API_CLASSPATH" -d "$classes" "${sources[@]}"
jar --create --file build/ObservableBridge.jar -C "$classes" . -C src/main/resources .
