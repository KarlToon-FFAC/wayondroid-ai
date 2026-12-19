#!/usr/bin/env bash
set -euo pipefail

android_jar=${1:?Pass the Android 33 android.jar}
d8_jar=${2:?Pass the Android build-tools d8.jar}
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

classpath() {
  if command -v cygpath >/dev/null; then
    cygpath -wp "$1"
  else
    printf '%s\n' "$1"
  fi
}
if command -v cygpath >/dev/null; then
  android_jar=$(cygpath -u "$android_jar")
  d8_jar=$(cygpath -u "$d8_jar")
fi

mkdir -p "$work/classes" "$work/tests" "$work/dex"
javac --release 8 -encoding UTF-8 -classpath "$android_jar" -d "$work/classes" \
  "$here/Gesture.java" "$here/SystemTouch.java"
javac --release 8 -encoding UTF-8 -classpath "$(classpath "$work/classes:$android_jar")" -d "$work/tests" \
  "$here/GestureTest.java"
java -classpath "$(classpath "$work/tests:$work/classes")" ai.agentos.systemtouch.GestureTest
java -cp "$d8_jar" com.android.tools.r8.D8 --min-api 33 --lib "$android_jar" \
  --output "$work/dex" "$work/classes/ai/agentos/systemtouch/"*.class
mv "$work/dex/classes.dex" "$here/classes.dex"
