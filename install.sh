#!/bin/sh
# Builds the app, installs it on the phone and makes it the home app.
#   ./install.sh                     phone on USB (USB debugging on); emulators and Wi-Fi connections are ignored
#   ./install.sh pair IP:PORT        once, for Wi-Fi: the "Pair device with pairing code" address
#   ./install.sh IP:PORT             phone on Wi-Fi: the address shown on the Wireless debugging screen
set -eu
cd "$(dirname "$0")"
./setup.sh
adb=$(command -v adb || echo .tools/platform-tools/adb)
if [ "${1:-}" = pair ]; then exec $adb pair "$2"; fi
./build.sh
if [ $# -eq 0 ]; then
  adb="$adb -d"   # -d: only the device on USB, never an emulator
  if ! $adb get-state >/dev/null 2>&1; then
    echo "waiting for the phone on USB: plug it in, turn on USB debugging and allow it on the phone"
    $adb wait-for-usb-device
  fi
else
  $adb connect "$1"
  adb="$adb -s $1"
fi
$adb install -r build/uchikado.apk
$adb shell cmd package set-home-activity app.uchikado/.Launcher
# the edge handle: "Display over other apps", and Android's recent apps list, which only adb can allow
$adb shell appops set app.uchikado SYSTEM_ALERT_WINDOW allow
$adb shell appops set app.uchikado GET_USAGE_STATS allow
$adb shell pm grant app.uchikado android.permission.PACKAGE_USAGE_STATS
$adb shell pm grant app.uchikado android.permission.DUMP
# its back (pull straight in): the "Uchikado back" accessibility service, added to any already on
back=app.uchikado/app.uchikado.Back
on=$($adb shell settings get secure enabled_accessibility_services | tr -d '\r')
case "$on" in
  *"$back"*) ;;
  null | "") $adb shell settings put secure enabled_accessibility_services "$back" ;;
  *) $adb shell settings put secure enabled_accessibility_services "$on:$back" ;;
esac
$adb shell settings put secure accessibility_enabled 1
$adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
echo "installed: press home on the phone"
