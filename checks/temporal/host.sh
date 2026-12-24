#!/usr/bin/env bash
# Run from the project root with JDK 17 and Gradle 9.4.1 after a pilot build.
set -eu
lib="${GRADLE_HOME:?Set GRADLE_HOME to Gradle 9.4.1}/lib"
signal=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.signal/libsignal-client/0.86.5" -name '*.jar' | head -1)
out=build/temporal
mkdir -p "$out"
javac -proc:none -cp "$signal:$lib/*" -d "$out" app/src/main/java/dev/lantahur/lab/PeerSession.java
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 \
    -cp "$lib/kotlin-stdlib-2.3.0.jar:$signal:$out" -d "$out" \
    app/src/main/java/dev/lantahur/lab/{Temporal,ReplyFrame,SendMode}.kt checks/temporal/{TemporalCheck,Probe}.kt
java -Xmx512m -cp "$out:$signal:$lib/*" dev.lantahur.lab.TemporalCheckKt
if [[ $# -gt 0 ]]; then
    model="$1"
    shift
    python3 checks/temporal/probe.py "$model" "$out:$lib/*" "$@"
fi
