#!/usr/bin/env bash
# Compile and run the pure-Java protocol tests on a desktop JVM.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk-21}"
JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
command -v "$JAVAC" >/dev/null 2>&1 || { JAVAC=javac; JAVA=java; }
OUT=build/test-classes
mkdir -p "$OUT"
SRC=app/src/main/java/com/sam11112222/nanowatch
"$JAVAC" -encoding UTF-8 -d "$OUT" \
  "$SRC/Duml.java" "$SRC/Nal.java" "$SRC/DatalinkProtocol.java" "$SRC/Datalink.java" \
  "$SRC/PortScanner.java" "$SRC/SessionPolicy.java" \
  tests/ProtocolTest.java tests/FakeCameraTest.java
"$JAVA" -cp "$OUT" ProtocolTest
"$JAVA" -cp "$OUT" FakeCameraTest
