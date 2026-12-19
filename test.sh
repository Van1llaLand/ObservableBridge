#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build/test-classes
javac --release 21 -d build/test-classes \
    src/main/java/land/vanilla/observable/ObservableWire.java \
    src/main/java/land/vanilla/observable/ProfileUploader.java \
    src/test/java/land/vanilla/observable/ObservableWireTest.java
java -cp build/test-classes land.vanilla.observable.ObservableWireTest
