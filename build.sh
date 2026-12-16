#!/bin/sh
# Builds build/uchikado.apk from AndroidManifest.xml, res/ and src/*.java, and runs the host tests.
#   ./build.sh                 debug-signed APK, dexed by d8
#   RELEASE=1 ./build.sh       the same, shrunk and optimized by R8 (proguard.pro)
#   SKIP_TESTS=1 ./build.sh    without tools/Test.java
set -eu
cd "$(dirname "$0")"
./setup.sh
T=.tools
J=${JAVA_HOME:-$PWD/$T/jdk}
[ -d "$J/Contents/Home" ] && J=$J/Contents/Home   # macOS JDK layout
rm -rf build && mkdir -p build/classes build/tools build/device-tools

# 1. Compile resources and link the manifest into an unsigned APK. DEBUGGABLE=1 lets demo.sh seed data
$T/aapt2 compile --dir res -o build/res.zip
$T/aapt2 link ${DEBUGGABLE:+--debug-mode} --manifest AndroidManifest.xml -I $T/android.jar -o build/app.apk build/res.zip
# 2. The app: Java -> .class
"$J/bin/javac" --release 17 -encoding UTF-8 -Xlint:all -Werror -cp $T/android.jar -d build/classes src/*.java
# 3a. The host tools, compiled once: Test, Sign, Demo and EdgeCheck
"$J/bin/javac" --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "$T/apksig.jar:build/classes" -d build/tools tools/*.java
# 3b. The demo's runner on the emulator, checked on every build; tools/Demo.java dexes it into its own APK
"$J/bin/javac" --release 17 -encoding UTF-8 -Xlint:all -Werror -cp $T/android.jar -d build/device-tools \
  tools/EdgePixels.java tools/device/*.java
# 4. Unit and fuzz tests of the Android-free classes, on this computer
[ "${SKIP_TESTS:-}" = 1 ] || "$J/bin/java" -ea -cp "build/classes:build/tools" Test
# 5. .class -> classes.dex, added to the APK. A debuggable build is never shrunk
if [ "${RELEASE:-}" = 1 ] && [ -z "${DEBUGGABLE:-}" ]; then
  "$J/bin/java" -cp $T/r8.jar com.android.tools.r8.R8 --release --min-api 33 --lib $T/android.jar \
    --pg-conf proguard.pro --output build $(find build/classes -name '*.class')
else
  "$J/bin/java" -cp $T/r8.jar com.android.tools.r8.D8 --release --min-api 33 --lib $T/android.jar \
    --output build $(find build/classes -name '*.class')
fi
(cd build && zip -q app.apk classes.dex)
# 6. Sign with a local debug key (created once; keep it, a new key means uninstalling first)
[ -f debug.p12 ] || "$J/bin/keytool" -genkeypair -keystore debug.p12 -storepass android \
  -alias debug -keyalg RSA -validity 10000 -dname CN=debug 2>/dev/null
"$J/bin/java" -cp "$T/apksig.jar:build/tools" Sign debug.p12 android build/app.apk build/uchikado.apk
echo "built build/uchikado.apk"
