#!/bin/sh
# Runs the launcher on an Android 16 Pixel Fold emulator and records it: demo/index.html with screenshots,
# videos and checks, then opens it. Every run starts from the same saved emulator state, so it produces the same
# pictures. The first run downloads the emulator (~2.3 GB) and sets it up once (~2 minutes); later runs take ~1 minute.
# The host driver is tools/Demo.java; the scenario itself runs inside the emulator (tools/device/DemoDevice.java).
#   ./demo.sh               record, then open demo/index.html
#   NO_OPEN=1 ./demo.sh     record only
set -eu
cd "$(dirname "$0")"
start=$(date +%s)
DEBUGGABLE=1 ./build.sh > /dev/null   # debuggable: the demo seeds the home screen with run-as
T=.tools
J=${JAVA_HOME:-$PWD/$T/jdk}
[ -d "$J/Contents/Home" ] && J=$J/Contents/Home   # macOS JDK layout
exec "$J/bin/java" -Djava.awt.headless=true -Ddemo.start="$start" \
  -cp "$T/apksig.jar:build/classes:build/tools" Demo "$@"
