#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build/test-classes
javac --release 21 -d build/test-classes \
    src/main/java/ru/moonlightproject/dev/ObservableWire.java \
    src/main/java/ru/moonlightproject/dev/ProfileUploader.java \
    src/test/java/ru/moonlightproject/dev/ObservableWireTest.java
java -cp build/test-classes ru.moonlightproject.dev.ObservableWireTest
