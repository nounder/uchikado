#!/bin/sh
# Downloads the minimal toolchain into .tools/ once (~300 MB). No Android Studio, no SDK manager.
#   jdk/            javac, java, keytool         (skipped when JAVA_HOME is set)
#   android.jar     the Android 16 API to compile against
#   aapt2           compiles AndroidManifest.xml into the APK
#   r8.jar          d8: Java bytecode -> Android dex
#   apksig.jar      APK signing library, used by tools/Sign.java
#   platform-tools/ adb, talks to the phone      (skipped when adb is on PATH)
set -eu
cd "$(dirname "$0")"
mkdir -p .tools && cd .tools

PLATFORM=platform-36.1_r01.zip AAPT2=9.5.3-16666295 R8=9.6.1 APKSIG=9.5.3
MAVEN=https://dl.google.com/android/maven2/com/android/tools
REPO=https://dl.google.com/android/repository
case $(uname -s) in Darwin) os=mac aapt=osx host=darwin ;; *) os=linux aapt=linux host=linux ;; esac
case $(uname -m) in arm64 | aarch64) arch=aarch64 ;; *) arch=x64 ;; esac

fetch() { echo "fetching $1"; curl -fL# -o "$1" "$2"; }

if [ -z "${JAVA_HOME:-}" ] && [ ! -d jdk ]; then
  fetch jdk.tgz "https://api.adoptium.net/v3/binary/latest/21/ga/$os/$arch/jdk/hotspot/normal/eclipse"
  mkdir jdk && tar -xzf jdk.tgz -C jdk --strip-components 1 && rm jdk.tgz
fi
if [ "$(cat android.version 2>/dev/null)" != $PLATFORM ]; then
  fetch platform.zip "$REPO/$PLATFORM"
  unzip -qjo platform.zip '*/android.jar' && rm platform.zip && echo $PLATFORM > android.version
fi
if [ ! -f aapt2 ]; then
  fetch aapt2.jar "$MAVEN/build/aapt2/$AAPT2/aapt2-$AAPT2-$aapt.jar"
  unzip -qo aapt2.jar aapt2 && chmod +x aapt2 && rm aapt2.jar
fi
[ -f r8.jar ] || fetch r8.jar "$MAVEN/r8/$R8/r8-$R8.jar"
[ -f apksig.jar ] || fetch apksig.jar "$MAVEN/build/apksig/$APKSIG/apksig-$APKSIG.jar"
if ! command -v adb >/dev/null && [ ! -f platform-tools/adb ]; then
  fetch platform-tools.zip "$REPO/platform-tools-latest-$host.zip"
  unzip -qo platform-tools.zip platform-tools/adb && rm platform-tools.zip
fi
