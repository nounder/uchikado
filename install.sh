#!/bin/sh
# Builds the app, installs it on the phone and makes it the home app.
#   ./install.sh                     phone on USB (USB debugging on); emulators and Wi-Fi connections are ignored
#   ./install.sh pair IP:PORT        once, for Wi-Fi: the "Pair device with pairing code" address
#   ./install.sh IP:PORT             phone on Wi-Fi: the address shown on the Wireless debugging screen
#   ./install.sh --uninstall [IP:PORT]   remove the app and its accessibility service, over USB or Wi-Fi
set -eu
cd "$(dirname "$0")"
usage() { sed -n '2,6s/^# \{0,1\}//p' install.sh; }
case ${1:-} in
  -h | --help) usage; exit 0 ;;
  pair) [ -n "${2:-}" ] || { echo "usage: ./install.sh pair IP:PORT" >&2; exit 1; } ;;
  --uninstall) ;;
  -*) usage >&2; exit 1 ;;
esac
if [ "${1:-}" != --uninstall ] || { ! command -v adb >/dev/null && [ ! -x .tools/platform-tools/adb ]; }; then
  ./setup.sh
fi
adb_bin=$(command -v adb || echo .tools/platform-tools/adb)
if [ "${1:-}" = pair ]; then exec "$adb_bin" pair "$2"; fi

adb_mode="" adb_serial=""
run_adb() {
  if [ -n "$adb_serial" ]; then "$adb_bin" -s "$adb_serial" "$@"
  elif [ -n "$adb_mode" ]; then "$adb_bin" "$adb_mode" "$@"
  else "$adb_bin" "$@"
  fi
}

device() {   # device [IP:PORT]: point run_adb at the phone on USB, or at that Wi-Fi address
  if [ -z "${1:-}" ]; then
    adb_mode="-d"   # -d: only the device on USB, never an emulator
    if ! run_adb get-state >/dev/null 2>&1; then
      echo "waiting for the phone on USB: plug it in, turn on USB debugging and allow it on the phone"
      run_adb wait-for-usb-device
    fi
  else
    "$adb_bin" connect "$1"
    adb_serial="$1"
  fi
}
back=app.uchikado/app.uchikado.Back
services() { run_adb shell settings get secure enabled_accessibility_services | tr -d '\r'; }
# Single-quote the value for the phone's shell so a '$' in another app's inner-class service name is never expanded.
quote_remote() { printf "'%s'" "$(printf %s "$1" | sed "s/'/'\\\\''/g")"; }

if [ "${1:-}" = --uninstall ]; then
  device "${2:-}"
  on=$(services)
  rest=$(printf %s "$on" | tr : '\n' | grep -vxF -e "$back" -e app.uchikado/.Back | paste -sd: - || true)
  if [ -z "$rest" ]; then run_adb shell settings delete secure enabled_accessibility_services >/dev/null || true
  elif [ "$rest" != "$on" ]; then
    run_adb shell "settings put secure enabled_accessibility_services $(quote_remote "$rest")" || true
  fi
  run_adb uninstall app.uchikado
  exit
fi

./build.sh
device "${1:-}"
run_adb install -r build/uchikado.apk
# Some phones refuse the steps below over adb. Those are reported at the end and the rest still runs.
blocked=""
allow() {   # allow "what it is for" shell command...
  what=$1; shift
  run_adb shell "$@" >/dev/null 2>&1 && return
  echo "note: the phone refused: $*"
  case $blocked in *"$what"*) ;; *) blocked="$blocked
  - $what" ;; esac
}
run_adb shell cmd package set-home-activity app.uchikado/.Launcher >/dev/null 2>&1 ||
  run_adb shell cmd role add-role-holder android.app.role.HOME app.uchikado >/dev/null 2>&1 ||
  echo "note: set Uchikado as Default Home app on the phone (Settings > Apps > Default apps > Home app)"
# Android's recent apps list, which only adb can allow
allow "recent apps in the picker: Settings > Apps > Special access > Usage access > Uchikado" \
  appops set app.uchikado GET_USAGE_STATS allow
allow "recent apps in the picker (adb only)" pm grant app.uchikado android.permission.PACKAGE_USAGE_STATS
allow "recent apps in the picker (adb only)" pm grant app.uchikado android.permission.DUMP
# The picker's media controls: Android lists what plays only for a notification listener. Match sessions to notifications
allow "media controls in the picker: Settings > Apps > Special access > Notification access > Uchikado media" \
  cmd notification allow_listener app.uchikado/app.uchikado.MediaNotifications
# Switching where media plays, as the notifications do: only adb can allow it
allow "audio outputs in the picker (adb only)" appops set app.uchikado MEDIA_ROUTING_CONTROL allow
# Add the "Uchikado" accessibility service for Back, Home and short taps under the handle.
on=$(services)
case "$on" in
  *"$back"*) ;;
  null | "") allow "Back and Home: Settings > Accessibility > Uchikado" \
    "settings put secure enabled_accessibility_services $(quote_remote "$back")" ;;
  *) allow "Back and Home: Settings > Accessibility > Uchikado" \
    "settings put secure enabled_accessibility_services $(quote_remote "$on:$back")" ;;
esac
allow "Back and Home: Settings > Accessibility > Uchikado" settings put secure accessibility_enabled 1
run_adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
if [ -n "$blocked" ]; then
  cat <<EOF
warning: the phone's adb restrictions blocked part of the setup:$blocked
Lift the restriction in Developer options and run ./install.sh again:
  Xiaomi, Redmi, POCO:    turn on "USB debugging (Security settings)"
  OPPO, realme, OnePlus:  turn on "Disable permission monitoring"
or switch on the settings listed above by hand. The grants marked "adb only" have no switch on the phone.
EOF
fi
echo "installed: press home on the phone"
