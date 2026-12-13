#!/bin/sh
# Builds build/uchikado.apk from AndroidManifest.xml and src/*.java
set -eu
cd "$(dirname "$0")"
./setup.sh
T=.tools
J=${JAVA_HOME:-$PWD/$T/jdk}
[ -d "$J/Contents/Home" ] && J=$J/Contents/Home   # macOS JDK layout
rm -rf build && mkdir -p build/classes

# 1. manifest -> binary manifest in a new, unsigned APK (there are no resources). DEBUGGABLE=1 lets demo.sh seed data
$T/aapt2 link ${DEBUGGABLE:+--debug-mode} --manifest AndroidManifest.xml -I $T/android.jar -o build/app.apk
# 2. Java -> .class -> classes.dex, added to the APK
"$J/bin/javac" --release 17 -cp $T/android.jar -d build/classes src/*.java
"$J/bin/java" -cp $T/r8.jar com.android.tools.r8.D8 --release --min-api 31 --lib $T/android.jar \
  --output build $(find build/classes -name '*.class')
(cd build && zip -q app.apk classes.dex)
# 3. sign with a local debug key (created once; keep it, a new key means uninstalling first)
[ -f debug.p12 ] || "$J/bin/keytool" -genkeypair -keystore debug.p12 -storepass android \
  -alias debug -keyalg RSA -validity 10000 -dname CN=debug 2>/dev/null
"$J/bin/java" -cp $T/apksig.jar tools/Sign.java debug.p12 android build/app.apk build/uchikado.apk
echo "built build/uchikado.apk"
