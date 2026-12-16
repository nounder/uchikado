#!/bin/sh
# Downloads the minimal toolchain into .tools/ once (~300 MB). No Android Studio, no SDK manager.
#   jdk/            javac, java, keytool         (skipped when JAVA_HOME is set)
#   android.jar     the Android 16 API to compile against
#   aapt2           compiles AndroidManifest.xml into the APK
#   r8.jar          d8: Java bytecode -> Android dex
#   apksig.jar      APK signing library, used by tools/Sign.java
#   platform-tools/ adb, talks to the phone      (skipped when adb is on PATH)
# Changing a version below fetches that tool again on the next run.
set -eu
cd "$(dirname "$0")"
mkdir -p .tools && cd .tools

PLATFORM=platform-36.1_r01.zip AAPT2=9.5.3-16666295 R8=9.6.1 APKSIG=9.5.3
MAVEN=https://dl.google.com/android/maven2/com/android/tools
REPO=https://dl.google.com/android/repository
case $(uname -s) in Darwin) os=mac aapt=osx host=darwin ;; *) os=linux aapt=linux host=linux ;; esac
case $(uname -m) in arm64 | aarch64) arch=aarch64 ;; *) arch=x64 ;; esac

trap 'rm -rf ./*.tmp' EXIT   # nothing half-downloaded or half-unpacked stays behind
trap 'exit 1' HUP INT TERM
die() { echo "setup.sh: $*" >&2; exit 1; }
sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }
intact() {   # intact FILE [NAME]: the archive reads to its end; NAME tells its type when FILE is a .tmp
  case ${2:-$1} in
    *.zip | *.jar) unzip -tq "$1" >/dev/null 2>&1 ;;
    *.tgz) tar -tzf "$1" >/dev/null 2>&1 ;;
  esac
}
# fetch FILE URL [sha256]: FILE appears only once it is complete, intact and, for Maven, matches the published checksum
fetch() {
  echo "fetching $1"
  curl -fL# -o "$1.tmp" "$2" || die "could not download $2"
  if [ "${3:-}" = sha256 ]; then
    want=$(curl -fsSL "$2.sha256") || die "could not download $2.sha256"
    got=$(sha256 "$1.tmp")
    [ "$got" = "$want" ] || die "$1: SHA-256 is $got, $2.sha256 says $want"
  fi
  intact "$1.tmp" "$1" || die "$1: damaged download from $2"
  mv "$1.tmp" "$1"
}
unpack() {   # unpack ZIP MEMBER FILE: one file out of a fetched zip, then the zip is removed
  rm -rf x.tmp
  unzip -qjo "$1" "$2" -d x.tmp || die "could not unpack $2 from $1"
  mv "x.tmp/${3##*/}" "$3" || die "missing ${3##*/} in $1"
  rm -rf x.tmp "$1"
}
# current NAME FILE VERSION CHECK...: FILE is there and NAME.version says VERSION. A file from before these stamps
# existed gets one if CHECK passes, instead of another download.
current() {
  name=$1 file=$2 version=$3; shift 3
  [ -e "$file" ] || return 1
  [ -f "$name.version" ] || { "$@" >/dev/null 2>&1 && echo "$version" > "$name.version"; } || return 1
  [ "$(cat "$name.version")" = "$version" ]
}

if [ -z "${JAVA_HOME:-}" ] && [ ! -d jdk ]; then
  fetch jdk.tgz "https://api.adoptium.net/v3/binary/latest/21/ga/$os/$arch/jdk/hotspot/normal/eclipse"
  rm -rf jdk.tmp && mkdir jdk.tmp
  tar -xzf jdk.tgz -C jdk.tmp --strip-components 1 || die "could not unpack jdk.tgz"
  mv jdk.tmp jdk
  rm -f jdk.tgz
fi
if ! current android android.jar $PLATFORM false; then
  fetch platform.zip "$REPO/$PLATFORM"
  unpack platform.zip '*/android.jar' android.jar
  echo $PLATFORM > android.version
fi
if [ $os-$arch = linux-aarch64 ]; then   # Google builds aapt2 and adb for x64 Linux only: use the distribution's
  command -v aapt2 >/dev/null && command -v adb >/dev/null ||
    die "on aarch64 Linux, install aapt2 and adb from your distribution first"
  ln -sf "$(command -v aapt2)" aapt2
elif ! current aapt2 aapt2 $AAPT2 test -x aapt2; then
  fetch aapt2.jar "$MAVEN/build/aapt2/$AAPT2/aapt2-$AAPT2-$aapt.jar" sha256
  unpack aapt2.jar aapt2 aapt2
  chmod +x aapt2
  echo $AAPT2 > aapt2.version
fi
if ! current r8 r8.jar $R8 intact r8.jar; then
  fetch r8.jar "$MAVEN/r8/$R8/r8-$R8.jar" sha256
  echo $R8 > r8.version
fi
if ! current apksig apksig.jar $APKSIG intact apksig.jar; then
  fetch apksig.jar "$MAVEN/build/apksig/$APKSIG/apksig-$APKSIG.jar" sha256
  echo $APKSIG > apksig.version
fi
if ! command -v adb >/dev/null && [ ! -f platform-tools/adb ]; then
  fetch platform-tools.zip "$REPO/platform-tools-latest-$host.zip"
  mkdir -p platform-tools
  unpack platform-tools.zip platform-tools/adb platform-tools/adb
fi
