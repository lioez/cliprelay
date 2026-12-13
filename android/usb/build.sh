#!/bin/bash
set -eu
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
jar="$sdk/platforms/android-36/android.jar"
d8="$sdk/build-tools/36.0.0/d8"
if [ -z "${JAVA_HOME:-}" ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
"$JAVA_HOME/bin/javac" --release 11 -cp "$jar" -d "$tmp" "$(dirname "$0")/ClipRelayUsb.java"
"$d8" --min-api 29 --lib "$jar" --output "$tmp" "$tmp"/com/loez/cliprelay/usb/*.class
cp "$tmp/classes.dex" "$1"
