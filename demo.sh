#!/bin/sh
# Runs the launcher on an Android 16 Pixel Fold emulator and records it: demo/index.html with screenshots,
# videos and checks, then opens it. Every run starts from the same saved emulator state, so it produces the same
# pictures. The first run downloads the emulator (~2.3 GB) and sets it up once (~2 minutes); later runs take ~1 minute.
#   ./demo.sh               record, then open demo/index.html
#   NO_OPEN=1 ./demo.sh     record only
set -eu
cd "$(dirname "$0")"
start=$(date +%s)
./setup.sh
T=$PWD/.tools E=$PWD/.tools/emu OUT=$PWD/demo
case $(uname -s)-$(uname -m) in
  Darwin-arm64) host=darwin_aarch64 abi=arm64-v8a cpu=arm64 ;;
  Darwin-*) host=darwin_x64 abi=x86_64 cpu=x86_64 ;;
  *) host=linux_x64 abi=x86_64 cpu=x86_64 ;;
esac

# --- the emulator: a Pixel Fold (2208x1840 inside, 1080x2092 cover screen) running Android 16 QPR2
REPO=https://dl.google.com/android/repository IMG=system-images/android-36.1/google_apis/$abi
mkdir -p $E/platforms $E/avd/fold.avd
ln -sfn ../platform-tools $E/platform-tools   # the emulator wants a whole SDK folder around it
if [ ! -d $E/emulator ]; then
  echo "fetching emulator"; curl -fL# -o $E/e.zip $REPO/emulator-$host-17110731.zip
  unzip -q $E/e.zip -d $E && rm $E/e.zip
fi
if [ ! -d $E/$IMG ]; then
  echo "fetching Android 16 image"; curl -fL# -o $E/i.zip $REPO/sys-img/google_apis/$abi-36.1_r04.zip
  mkdir -p $E/${IMG%/*} && unzip -q $E/i.zip -d $E/${IMG%/*} && rm $E/i.zip
fi
printf 'path=%s\ntarget=android-36.1\n' $E/avd/fold.avd > $E/avd/fold.ini
cat > $E/avd/fold.avd/config.ini <<EOF
image.sysdir.1=$IMG/
hw.device.name=pixel_fold
hw.device.manufacturer=Google
abi.type=$abi
hw.cpu.arch=$cpu
hw.cpu.ncore=4
hw.ramSize=4096
hw.lcd.width=2208
hw.lcd.height=1840
hw.lcd.density=420
hw.keyboard=no
hw.mainKeys=no
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader_indirect
hw.sensor.hinge=yes
hw.sensor.hinge.count=1
hw.sensor.hinge.type=1
hw.sensor.hinge.sub_type=1
hw.sensor.hinge.ranges=0-180
hw.sensor.hinge.defaults=180
hw.sensor.hinge.areas=1080-0-0-1840
hw.sensor.posture_list=1, 2, 3
hw.sensor.hinge_angles_posture_definitions=0-30, 30-150, 150-180
hw.sensor.hinge.fold_to_displayRegion.0.1_at_posture=1
hw.displayRegion.0.1.xOffset=0
hw.displayRegion.0.1.yOffset=0
hw.displayRegion.0.1.width=1080
hw.displayRegion.0.1.height=2092
disk.dataPartition.size=6G
tag.id=google_apis
EOF
# hw.mainKeys=no: no hardware navigation keys, so Android shows its navigation bar and gestures (back from the edges)

export ANDROID_HOME=$E ANDROID_SDK_ROOT=$E ANDROID_AVD_HOME=$E/avd ANDROID_EMULATOR_HOME=$E/home
adb="$T/platform-tools/adb -s emulator-5580"
boot() {   # tried twice: right after another run, the last emulator can still be shutting down, and this one fails
  for try in 1 2; do
    $E/emulator/emulator -avd fold -port 5580 -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect "$@" \
      > $E/emulator.log 2>&1 &
    emulator=$!
    until [ "$($adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
      kill -0 $emulator 2>/dev/null || break
      sleep 0.2
    done
    kill -0 $emulator 2>/dev/null && return
    [ $try = 2 ] && { tail -5 $E/emulator.log; exit 1; }
    sleep 3
  done
}
statusbar() {   # a fixed status bar: 12:00, full battery, full Wi-Fi, no notifications (and no mobile icon: it says 3G)
  for c in "enter" "clock -e hhmm 1200" "battery -e level 100 -e plugged false" "notifications -e visible false" \
           "network -e wifi show -e level 4 -e fully true" "network -e mobile hide"; do
    $adb shell am broadcast -a com.android.systemui.demo -e command $c > /dev/null
  done
}
trap '$adb emu kill >/dev/null 2>&1 || true' EXIT
SNAP=$E/avd/fold.avd/snapshots/demo
if [ ! -d $SNAP ]; then   # first run: a fresh device, set up once and saved as it is running
  echo "first run: setting up the emulator (once, ~2 minutes)"
  rm -rf $E/avd/fold.avd/ready $E/avd/fold.avd/snapshots/base   # left by older versions of this script
  boot -wipe-data -no-snapshot-load -no-snapshot-save
  sleep 10                                # let first-boot work finish
  # touches shown, never sleep or lock, and the fixed status bar
  for s in "global sysui_demo_allowed 1" "system show_touches 1" "system screen_off_timeout 2147483647" \
           "system fold_lock_behavior_setting stay_awake_on_fold_key"; do $adb shell settings put $s; done
  $adb shell locksettings set-disabled true > /dev/null
  $adb shell cmd bluetooth_manager disable > /dev/null   # its emulated chip fails on resuming a saved state
  $adb shell cmd bluetooth_manager wait-for-state:STATE_OFF > /dev/null 2>&1 || sleep 2
  statusbar; sleep 2; statusbar           # twice: just after boot the status bar is still starting and misses some
  $adb emu avd snapshot save demo > /dev/null
  $adb emu kill > /dev/null; wait $emulator || true
fi
boot -read-only -snapshot demo -no-snapshot-save &   # every run resumes that state in seconds and keeps no changes
booting=$!

# --- build the launcher, plus an app that can be uninstalled, while the emulator starts
DEBUGGABLE=1 ./build.sh > /dev/null
mkdir -p build/demo-app
cat > build/demo-app/AndroidManifest.xml <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.demo">
  <uses-sdk android:minSdkVersion="33" android:targetSdkVersion="36"/>
  <application android:label="Demo App" android:icon="@android:drawable/sym_def_app_icon" android:hasCode="false">
    <activity android:name="android.app.Activity" android:exported="true">
      <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
    </activity>
  </application>
</manifest>
XML
$T/aapt2 link --manifest build/demo-app/AndroidManifest.xml -I $T/android.jar -o build/demo-app/unsigned.apk
J=${JAVA_HOME:-$T/jdk}; [ -d "$J/Contents/Home" ] && J=$J/Contents/Home
"$J/bin/java" -cp $T/apksig.jar tools/Sign.java debug.p12 android build/demo-app/unsigned.apk build/demo-app/demo.apk
wait $booting
echo "emulator ready after $(($(date +%s) - start))s"

# --- install them, with a fixed home screen and permissions for edge swipes
$adb install -r build/uchikado.apk > /dev/null
$adb install -r build/demo-app/demo.apk > /dev/null
$adb shell appops set app.uchikado SYSTEM_ALERT_WINDOW allow   # "Display over other apps"
$adb shell appops set app.uchikado GET_USAGE_STATS allow       # Android's recent apps: the next three
$adb shell pm grant app.uchikado android.permission.PACKAGE_USAGE_STATS
$adb shell pm grant app.uchikado android.permission.DUMP
$adb shell settings put secure enabled_accessibility_services app.uchikado/app.uchikado.Back   # Back, Home and edge taps
$adb shell settings put secure accessibility_enabled 1
{ # home screen: 8 apps on page 1, 4 on page 2 (slot = page * 35 + row * 5 + column)
  echo '<?xml version="1.0" encoding="utf-8" standalone="yes" ?><map><int name="cols" value="5" /><int name="rows" value="7" />'
  echo '<string name="slots">com.android.chrome/com.google.android.apps.chrome.Main'
  echo 'com.google.android.calendar/com.android.calendar.AllInOneActivity'
  echo 'com.android.camera2/com.android.camera.CameraLauncher'
  echo 'com.google.android.deskclock/com.android.deskclock.DeskClock'
  echo 'com.google.android.gm/.ConversationListActivityGmail'
  echo 'com.google.android.apps.maps/com.google.android.maps.MapsActivity'
  echo 'com.google.android.apps.photos/.home.HomeActivity'
  echo 'com.android.settings/.Settings'
  for i in $(seq 8 34); do echo; done
  echo 'com.google.android.youtube/.app.honeycomb.Shell$HomeActivity'
  echo 'com.google.android.documentsui/com.android.documentsui.LauncherActivity'
  echo 'com.google.android.apps.messaging/.ui.ConversationListActivity'
  echo 'com.google.android.dialer/.extensions.GoogleDialtactsActivity</string></map>'
} | $adb shell "run-as app.uchikado sh -c 'mkdir -p shared_prefs && cat > shared_prefs/Launcher.xml'"
$adb shell cmd package set-home-activity app.uchikado/.Launcher > /dev/null
$adb logcat -c
$adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.HOME > /dev/null
statusbar

# --- the scenario. Coordinates are pixels of this emulator: inside 2208x1840 (two pages of 5x7 cells,
# 221x225 px, from y=70; page 1 on the right, page 2 on the left), cover screen 1080x2092 (one page, cells 216x256 px,
# from y=110; the next page comes in from the left).
IN=4619827259835644672 CO=4619827551948147201   # display ids: inside and cover screen
rm -rf "$OUT" && mkdir -p "$OUT"
sh() { $adb shell "$@"; }
tap() { sh input tap $1 $2; }
hold() { sh input motionevent DOWN $1 $2; sleep 1.2; sh input motionevent UP $1 $2; }
typing() { for c in $(echo $1 | fold -w1); do sh input text $c; done; }
shot() { $adb exec-out screencap -d $D > "$OUT/$1.raw"; }   # raw: 0.25 s; a PNG made on the emulator takes 2 s
record() { sh screenrecord --display-id $D --size $1 --bit-rate 6000000 /sdcard/$2.mp4 < /dev/null & rec=$!; sleep 0.5; }
stop() { sleep 0.5; sh pkill -INT screenrecord; wait $rec; $adb pull /sdcard/$1.mp4 "$OUT/" > /dev/null; }
until_shown() {   # wait (at most 10 s) for an app's window, then for its animation
  n=0; until sh dumpsys window | grep -q "mCurrentFocus=.*$1" || [ $((n += 1)) -gt 40 ]; do sleep 0.2; done; sleep 0.6
}
focus() { sh dumpsys window | grep -m1 mCurrentFocus; }
picker_window() { sh dumpsys window windows | grep -m1 'Window #.*uchikado picker' || true; }
edge_windows() { sh dumpsys window windows | grep -E 'Window #.*uchikado (edge|picker)}' || true; }
until_logged() {  # wait (at most 10 s) for the launcher to log $1, then for the screen to settle
  n=0; until $adb logcat -d -s uchikado | grep -q "$1" || [ $((n += 1)) -gt 40 ]; do sleep 0.2; done; sleep ${2:-0.6}
}
drag() {   # drag from x1 y1 to x2 y2, stay there for $5 small moves (~0.2 s each), take picture $6 and drop
  sh input motionevent DOWN $1 $2; sleep 0.6
  for i in 1 2 3 4 5; do sh input motionevent MOVE $(($1 + ($3 - $1) * i / 5)) $(($2 + ($4 - $2) * i / 5)); done
  i=0; while [ $i -lt $5 ]; do i=$((i + 1)); sh input motionevent MOVE $(($3 - i % 2 * 4)) $4; done   # a finger is never still
  shot $6; sh input motionevent UP $3 $4; sleep 0.5
}

D=$IN; sleep 0.5; shot unfolded-home
inner_idle=$(edge_windows)
record 1104x920 unfolded
drag 1214 408 110 408 1 drag                        # Maps, page 1 (right) -> page 2 (left)
sh input swipe 1104 1500 1104 700 150; sleep 0.7    # swipe up: search
shot unfolded-search
typing co; sleep 0.5; shot unfolded-search-typing
hold 123 368; sleep 0.4; shot hold-in-search        # hold Contacts
tap 162 724; sleep 0.5                              # Add to home
sh input keyevent KEYCODE_BACK; sleep 0.8           # keyboard down: back home
hold 773 183; sleep 0.4; shot hold-on-home          # hold Phone
sh input keyevent KEYCODE_BACK; sleep 0.4
sh input swipe 1104 1500 1104 700 150; sleep 0.7
typing dem; sleep 0.4; hold 123 368; sleep 0.4; shot hold-uninstall
tap 123 724; until_shown Uninstall; shot uninstall-dialog   # Uninstall
tap 1467 1143; sleep 1.5                            # confirm
stop unfolded

$adb emu fold > /dev/null; until_logged "page(s), folded" 1; sh input keyevent KEYCODE_WAKEUP
n=0; while sh dumpsys window windows | grep -q "u0 Toast}" && [ $((n += 1)) -lt 20 ]; do sleep 0.2; done   # "Uninstalled"
D=$CO; shot folded-home
cover_idle=$(edge_windows)
record 540x1046 folded
swipes() { $adb logcat -d -s uchikado | grep -c "swipe " || true; }
before=$(swipes)
sh input swipe 540 1000 540 1100 150; sh input swipe 540 1100 540 1000 150; sleep 0.5   # short swipes: nothing
short=$(($(swipes) - before))
sh input swipe 540 700 540 1500 150; sleep 1; shot folded-notifications; shade=$(focus)   # swipe down: notifications
sh cmd statusbar collapse; sleep 0.8
sh input swipe 150 1200 900 1200 150; sleep 0.8     # next page, from the left
sh input swipe 900 1200 150 1200 150; sleep 0.8     # and back
sh input swipe 540 1600 540 800 150; sleep 0.7      # search
sh input swipe 540 1000 540 450 300; sleep 0.8      # scroll the apps down
sh input swipe 540 450 540 1000 300; sleep 0.8      # and up
typing set; sleep 0.5; shot folded-search
tap 995 1910; until_shown settings.Settings         # tap Go on the keyboard
sh input keyevent KEYCODE_HOME; sleep 0.7
drag 324 494 20 494 12 folded-drag                  # hold Photos at the left edge: pages turn, a new one appears
stop folded

# The handle covers the last 22 dp (x 1022-1079) for the full height. Android handles Back on the left.
# Slid in at y 1046, the picker keeps a row free there, 931-1161. Above it, at the edge, a column of recent apps not
# on the home screen. The newest, Files, is at 985,857. Both groups use 147 px cells. Below the row, Calendar
# is at 544,1235, even as its preview floats. In the row, Back past 42 px (16 dp), Home left of 481.
# (Files hides other apps' overlays, as Settings does: no handle over it.)
for c in com.google.android.calendar/com.android.calendar.AllInOneActivity \
         com.google.android.documentsui/com.android.documentsui.LauncherActivity \
         com.google.android.deskclock/com.android.deskclock.DeskClock; do sh am start -W -n $c > /dev/null; done
until_shown deskclock                               # let Files finish hiding its window and restore overlays
# Start at the last pixel near both ends and 54 px in after a long hold in the middle.
pull_at_height() {
  startx=1079
  if [ "$2" = held ]; then startx=1026; fi
  sh input motionevent DOWN "$startx" "$1"
  if [ "$2" = held ]; then sleep 0.8; fi
  for x in 1040 940 880 790 680; do sh input motionevent MOVE "$x" "$1"; done
  sleep 0.4
  if [ "$2" != held ]; then shot "$2"; fi
  sh dumpsys window windows | grep -m1 'Window #.*uchikado picker' || true
  sh input motionevent MOVE "$startx" "$1"; sh input motionevent UP "$startx" "$1"; sleep 0.5
}
upper_pull=$(pull_at_height 314 edge-top-rim)
middle_pull=$(pull_at_height 1046 held)
lower_pull=$(pull_at_height 1778 edge-bottom-rim)
after_hold=$(picker_window)
record 540x1046 edge
# Preview Back from the left, across apps and between two screens inside Clock.
scrub_back() {
  sh input motionevent DOWN 10 1046
  for x in 50 120 170 200; do sh input motionevent MOVE $x 1046; done
  sleep 0.4; shot "$1-near"
  for x in 300 400 500 600 700; do sh input motionevent MOVE $x 1046; done
  sleep 0.4; shot "$1-far"
  if [ "$1" = edge ]; then
    preview=$(sh dumpsys window | grep -E 'Animation: .*BackNavigationController|Window #.*uchikado picker' || true)
  fi
  for x in 500 350 200 110 15; do sh input motionevent MOVE $x 1046; done
  sh input motionevent UP 15 1046; sleep 0.7
}
scrub_back edge; cancelled=$(focus)
tap 1034 720; sleep 0.45; clock_body=$(focus)       # no picker on Clock’s background
tap 1034 185; sleep 0.45; menu_open=$(focus)        # Clock’s menu button is underneath the handle
tap 690 462; until_shown deskclock.settings.SettingsActivity
scrub_back edge-settings; inside=$(focus); shot edge-settings-restored
sh input swipe 10 1046 630 1056 200; until_shown deskclock.DeskClock; returned=$(focus)
sh input motionevent DOWN 1070 1046
for p in "1060 995" "1060 890" "1060 857"; do sh input motionevent MOVE $p; done
sleep 0.4; shot edge-recent                         # straight up the strip, even in the right margin
for p in "1040 950" "1040 1100" "990 1210" "985 1235" "840 1240" "730 1300" "691 1382"; do
  sh input motionevent MOVE $p; done
sleep 0.4; shot edge-lower                          # Settings floats over the faded grid
for p in "540 1382" "397 1235" "544 1235"; do sh input motionevent MOVE $p; done
sleep 0.4; shot edge-picker; picker=$(sh dumpsys window windows | grep -m1 'uchikado picker' || true)
sh input motionevent UP 544 1235; until_shown calendar; picked=$(focus)
sh input motionevent DOWN 1070 1046                 # just under Android's threshold
for x in 1045 1035 1030; do sh input motionevent MOVE $x 1046; done; sleep 0.3
shot edge-peek
sh input motionevent UP 1030 1046; sleep 0.8; nudged=$(focus)
# Keep a swipe down for the blur checks. Cancel it without committing Back.
pull_picker() {
  sh input motionevent DOWN 1070 1046
  for x in 1000 840 630; do sh input motionevent MOVE "$x" 1046; done
  sleep 0.5
}
cancel_picker() { sh input motionevent CANCEL 630 1046; sleep 0.4; }
# Switch live window blur off and on while the picker is open over another app.
sh settings put global disable_window_blurs 1
sleep 0.5; pull_picker; shot edge-tint
sh settings delete global disable_window_blurs > /dev/null; sleep 0.6; shot edge-enabled
sh settings put global disable_window_blurs 1; sleep 0.6; shot edge-disabled
cancel_picker; pull_picker; shot edge-reopen; reopened=$(picker_window)
cancel_picker
sh settings delete global disable_window_blurs > /dev/null; sleep 0.5
sh input motionevent DOWN 1070 948                  # start higher and drift down within the Back row
for p in "1040 948" "980 948" "900 960" "820 990" "740 1020" "736 1046"; do sh input motionevent MOVE $p; done
sleep 0.3; shot edge-pull
sh input motionevent UP 736 1046; until_shown deskclock; pulled=$(focus)   # let go: back to Clock
sh input motionevent DOWN 1060 1046
for y in 990 925 857; do sh input motionevent MOVE 985 "$y"; done
sh input motionevent UP 985 857; until_shown documentsui; switched=$(focus)   # release on Files
clock() { sh am start -W -n com.google.android.deskclock/com.android.deskclock.DeskClock > /dev/null; sleep 0.6; }
clock                                               # Clock again (no handle over Files)
hold 1060 1046; sleep 0.4; held_still=$(picker_window); after_hold_focus=$(focus)
# Compare the picker's ticks with SystemUI on the same screen. Read Android's vibration history
# after each move, allowing the emulated motor to finish. 23 = gesture activated, 24 = deactivated.
last_tick() {
  sh dumpsys vibrator_manager | sed -n '/Recent vibrations:/,/Aggregated vibration history:/p' |
    grep "usage: TOUCH | $1 " | tail -1
}
reverse_pull() {
  before=$(last_tick "$2")
  direction=1; if [ "$1" -gt 540 ]; then direction=-1; fi
  sh input motionevent DOWN "$1" 1046
  for dx in 40 42 42; do sh input motionevent MOVE $(($1 + direction * dx)) 1046; sleep 0.15; done
  at16=$(last_tick "$2")                            # exactly 16 dp, still unarmed
  for dx in 43 44; do sh input motionevent MOVE $(($1 + direction * dx)) 1046; sleep 0.18; done
  armed=$(last_tick "$2")
  for dx in 170 87; do sh input motionevent MOVE $(($1 + direction * dx)) 1046; sleep 0.18; done
  still_armed=$(last_tick "$2")                      # one pixel short of a 32 dp reversal
  sh input motionevent MOVE $(($1 + direction * 86)) 1046; sleep 0.25      # reverse 32 dp
  disarmed=$(last_tick "$2")
  sh input motionevent UP $(($1 + direction * 86)) 1046; sleep 0.6
  [ "$at16" = "$before" ] && [ "$armed" != "$before" ] && [ "$still_armed" = "$armed" ] &&
    echo "$armed" | grep -q 'constant=23)' && echo "$disarmed" | grep -q 'constant=24)' &&
    focus | grep -q deskclock
}
edge_ticks=no; native_ticks=no
reverse_pull 1070 app.uchikado && edge_ticks=yes
reverse_pull 10 com.android.systemui && native_ticks=yes
sh input swipe 10 1046 550 1046 300; sleep 1.2; committed=$(focus)
clock
sh input motionevent DOWN 1079 1940                 # Back near the bottom of the right edge
for x in 1040 980 900 820 760; do sh input motionevent MOVE $x 1945; done; sleep 0.3; shot edge-back
bottom_picker=$(sh dumpsys window windows | grep -m1 'Window #.*uchikado picker' || true)
sh input motionevent UP 760 1945; sleep 1.2; went_back=$(focus)
clock
sh input motionevent DOWN 1070 1046                 # straight in, further: the house
for x in 1004 980 900 800 700 600 500 420 416; do sh input motionevent MOVE $x 1046; done; sleep 0.3; shot edge-home
sh input motionevent UP 416 1046; until_shown uchikado.Launcher; homed=$(focus)   # let go: home
stop edge
sh input keyevent KEYCODE_HOME; sleep 0.7           # back home: the launcher follows the hinge while it is in front
# With window blur unavailable, only the launcher's own views can blur.
sh settings put global disable_window_blurs 1
sleep 0.5; shot edge-home-sharp
tap 1060 1046; sleep 0.5; empty_home=$(focus); tapped_window=$(picker_window)
pull_picker; shot edge-home-blur
cancel_picker; shot edge-home-clear; after_cancel=$(edge_windows)
sh settings delete global disable_window_blurs > /dev/null
# Android can cancel touches when the display switches. A fresh swipe uses the new coordinates.
$adb emu unfold > /dev/null; sleep 1.5
D=$IN
sh input motionevent DOWN 2160 644; before_swipe=$(edge_windows)
for x in 2070 1900 1710; do sh input motionevent MOVE "$x" 644; done
sleep 0.5; shot edge-unfolded; unfolded_picker=$(picker_window)
sh input motionevent MOVE 1966 833; sh input motionevent UP 1966 833
until_shown deskclock.DeskClock; unfolded_pick=$(focus)
sh input keyevent KEYCODE_HOME; until_shown uchikado.Launcher
$adb emu sensor set hinge-angle0 90 > /dev/null; until_logged "fold: half open"
shot half-open-home

hold 1230 650; sleep 0.4
tap 1300 780; sleep 0.7                             # Add widget
tap 660 340; sleep 0.6; typing clock; sleep 0.4
sh input keyevent KEYCODE_BACK; sleep 0.7; shot widget-picker
tap 690 635; until_shown AllowBindAppWidgetActivity  # Analog
tap 1705 1190; until_shown AnalogAppWidgetConfigActivity  # Create
tap 380 940; until_shown uchikado.Launcher; shot widget   # first clock face
chrome_widgets() {
  hold 2040 650; sleep 0.4; tap 1810 780; sleep 0.6  # two columns left beside the clock
  tap 645 630; sleep 0.6                            # expand Chrome
}
chrome_widgets
tap 690 945; until_shown AllowBindAppWidgetActivity  # Chrome search (3×1) needs a different row
tap 1705 1190; until_shown uchikado.Launcher; shot widget-fit
chrome_widgets
tap 690 790; until_shown AllowBindAppWidgetActivity; fits=$(focus)   # Dino (2×2) fits beside the clock
sh input keyevent KEYCODE_BACK; sleep 0.6           # cancel
layout() { sh run-as app.uchikado cat shared_prefs/Launcher.xml | grep 'name="slots"' | sed 's|</string>.*||'; }
clock_id=$(layout | awk -F'&#10;' '{print $11}')
clock_cells() { layout | awk -F'&#10;' -v id="$clock_id" '{for (i=1; i<=NF; i++) if ($i==id) print i-1}' | paste -sd, -; }
drag 1435 750 1656 750 1 widget-shift             # one column right, overlapping the old position
shifted=$(clock_cells)
before_drop=$(layout)
drag 1656 750 1656 980 1 widget-blocked           # bottom row would cover Chrome search
after_drop=$(layout)
drag 1656 750 552 750 1 widget-drag               # across the hinge to page 2
moved=$(clock_cells)
search=$(layout | awk -F'&#10;' '{if ($23 ~ /^widget:/ && $23 == $24 && $23 == $25) print $23}')
drag 2174 1083 1732 1308 1 widget-edge            # long press at the rim belongs to Chrome search
edge_drop=$(layout | awk -F'&#10;' '{if ($23 $24 $25 == "" && $26 == $27 && $26 == $28) print $26}')
tap 552 750; until_shown deskclock.DeskClock; widget=$(focus)
sh input keyevent KEYCODE_HOME; until_shown uchikado.Launcher
tap 2174 180; until_shown com.google.android.gm; edge_app=$(focus)   # Gmail in the upper right cell

# --- checks
"$J/bin/java" -Djava.awt.headless=true tools/Png.java "$OUT"/*.raw   # the screenshots as half-size PNGs, all at once
edge_check() { "$J/bin/java" -Djava.awt.headless=true tools/EdgeCheck.java "$OUT" "$1"; }
log=$($adb logcat -d -s uchikado | grep -E 'fold:|screen |swipe |notifications:|edge:' | sed 's/.*uchikado: //')
checks="" failed=0
check() {
  if eval "$2" > /dev/null 2>&1; then r="✓ $1"; checks="$checks<li>$r</li>"; else r="✗ $1"; checks="$checks<li class=bad>$r</li>"; failed=1; fi
  echo "$r"
}
crash=$($adb logcat -d -b crash | head -40)
check "No crash" '[ -z "$crash" ]'
[ -z "$crash" ] || echo "$crash"
services=$(sh cmd package query-services --components -a android.accessibilityservice.AccessibilityService -p app.uchikado)
check "Back requests gesture dispatch only and receives no accessibility events" '[ "$services" = app.uchikado/.Back ] && sh dumpsys accessibility | grep -q "label=Uchikado back,.*capabilities=32, eventTypes=,"'
check "Open: two pages side by side" 'echo "$log" | grep -q "2 page(s), open"'
check "Folded: one page on the cover screen" 'echo "$log" | grep -q "1 page(s), folded"'
check "Home has no edge window at rest, on touch-down or after cancellation" '[ -z "$inner_idle$cover_idle$before_swipe$after_cancel" ]'
check "Swipes from the rightmost pixel open the picker near the top and bottom" '[ -n "$upper_pull" ] && [ -n "$lower_pull" ] && edge_check rim'
check "A pull starting 54 px in after a long hold opens the picker and releasing closes it" '[ -n "$middle_pull" ] && [ -z "$after_hold" ]'
check "Half open detected" 'echo "$log" | grep -q "fold: half open"'
check "Short swipes up and down do nothing" '[ "$short" = 0 ]'
check "Swipe down opened the notifications" 'echo "$shade" | grep -q NotificationShade'
check "Add to home put Contacts on the home screen" '$adb shell run-as app.uchikado cat shared_prefs/Launcher.xml | grep -q contacts'
check "Uninstall removed Demo App" '! $adb shell pm list packages | grep -q com.example.demo'
check "Go opened Settings" '$adb logcat -d | grep -q "START u0.*cmp=com.android.settings/.Settings"'
check "The clock moves one column while reusing four of its own cells" '[ "$shifted" = "11,12,13,16,17,18" ]'
check "Dropping the clock over Chrome search leaves both widgets in place" '[ "$before_drop" = "$after_drop" ]'
check "The same six clock cells move to the other page and tapping the widget opens Clock" '[ "$moved" = "46,47,48,51,52,53" ] && echo "$widget" | grep -q deskclock.DeskClock'
prefs=$($adb shell run-as app.uchikado cat shared_prefs/Launcher.xml)
check "With only two columns beside the clock, Chrome search lands in the nearest three cells below it" '[ -n "$search" ]'
check "Holding and dragging at the right edge moves Chrome search" '[ -n "$search" ] && [ "$search" = "$edge_drop" ]'
check "Cancelling leaves no pending widget" 'echo "$fits" | grep -q AllowBindAppWidgetActivity && ! echo "$prefs" | grep -q pendingWidget'
check "Swiping from the left edge previews the previous activity with swipe progress and cancels on reversal" 'echo "$preview" | grep -q BackNavigationController && ! echo "$preview" | grep -q "uchikado picker" && echo "$cancelled" | grep -q deskclock && edge_check native'
check "Taps on Home and Clock leave the picker closed" '[ -z "$tapped_window" ] && echo "$empty_home" | grep -q uchikado.Launcher && echo "$clock_body" | grep -q deskclock.DeskClock'
check "Holding still and releasing leaves the picker closed" '[ -z "$held_still" ] && echo "$after_hold_focus" | grep -q deskclock.DeskClock'
check "Tapping a Home icon at the right edge opens its app" 'echo "$edge_app" | grep -q com.google.android.gm'
check "Tapping the right edge in Clock opens its menu" 'echo "$menu_open" | grep -q PopupWindow && echo "$inside" | grep -q deskclock.settings.SettingsActivity'
check "Inside Clock, Settings follows the swipe, reverses and returns to Clock on release" 'echo "$inside" | grep -q deskclock.settings.SettingsActivity && echo "$returned" | grep -q deskclock.DeskClock && edge_check activity'
check "Releasing a swipe from the left edge leaves Clock" 'echo "$committed" | grep -q Window && ! echo "$committed" | grep -qE "deskclock|uchikado picker"'
check "Sliding up from the rim opens recent apps" '[ -n "$picker" ] && echo "$log" | grep -qE "edge: [1-9]"'
check "Hovered icons lift out of their cells and return when the selection changes" 'edge_check hover'
check "Edge swipe: letting go on a home screen app switches to it" 'echo "$picked" | grep -qE "calendar|gms"'
check "Edge swipe: a very short pull straight in does nothing" 'echo "$nudged" | grep -qE "calendar|gms"'
check "Pulling blurs both sides of Calendar" 'edge_check pull'
check "Without system blur, Home icons blur and return to focus on dismissal" 'edge_check home'
check "The open picker responds when system blur turns on and off" 'edge_check change'
check "Reopening the picker preserves the tint over Calendar" 'echo "$reopened" | grep -q "uchikado picker" && edge_check reopen'
check "Back and Home stay at the right edge at the original swipe height" 'edge_check anchor'
check "Edge and Android both tick after 16 dp and cancel on a 32 dp reversal" '[ "$edge_ticks" = yes ] && [ "$native_ticks" = yes ]'
check "Edge swipe: a pull straight in is back" 'echo "$log" | grep -qx "edge: back" && echo "$pulled" | grep -q deskclock'
check "Edge swipe: a long pull straight in is home" 'echo "$log" | grep -qx "edge: home" && echo "$homed" | grep -q uchikado.Launcher'
check "Sliding up and releasing on a recent app switches to it" 'echo "$switched" | grep -q documentsui'
check "Edge swipe: Back works near the bottom of the screen" '[ -n "$bottom_picker" ] && ! echo "$went_back" | grep -qE "deskclock|uchikado picker"'
check "After unfolding, Clock appears and opens at its new position" 'echo "$unfolded_picker" | grep -q "uchikado picker" && echo "$unfolded_pick" | grep -q deskclock.DeskClock && edge_check unfold'
check "All three videos recorded" '[ -s "$OUT/unfolded.mp4" ] && [ -s "$OUT/folded.mp4" ] && [ -s "$OUT/edge.mp4" ]'

# --- the page
fig() { echo "<figure><img src=$1.png alt=\"$3\"><figcaption><b>$2</b> $3</figcaption></figure>"; }
cat > "$OUT/index.html" <<HTML
<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Uchikado launcher</title>
<style>
:root{color-scheme:dark;--bg:#0f121c;--ink:#eef0fa;--soft:#a7aecb;--acc:#9fb2ff;--line:#2a3045}
*{box-sizing:border-box;min-width:0}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.55 Roboto,system-ui,sans-serif}
main{max-width:1240px;margin:0 auto;padding:40px 20px 64px}
h1{font-size:44px;line-height:1.05;margin:0 0 8px}h2{font-size:28px;margin:56px 0 8px}
p{color:var(--soft);max-width:70ch;margin:0 0 20px}
.row{display:grid;gap:20px;align-items:start;grid-template-columns:repeat(auto-fit,minmax(min(100%,320px),1fr))}
.hero{grid-template-columns:2.33fr 1fr}.videos{grid-template-columns:2.4fr 1fr}
.four{grid-template-columns:repeat(auto-fit,minmax(min(100%,220px),1fr))}
figure{margin:0}img,video{display:block;width:100%;height:auto;border-radius:16px;border:1px solid var(--line);background:#000}
figcaption{font-size:14px;color:var(--soft);margin-top:8px}figcaption b{color:var(--acc)}
ul{list-style:none;padding:0;display:flex;flex-wrap:wrap;gap:8px 20px;color:var(--soft)}.bad{color:#ff8a80;font-weight:700}
pre{background:#181c2a;border:1px solid var(--line);border-radius:12px;padding:14px 16px;overflow-x:auto;font:14px/1.6 ui-monospace,Menlo,monospace}
@media(max-width:760px){.hero,.videos{grid-template-columns:1fr}}
</style></head><body><main>
<h1>Uchikado</h1>
<p>The launcher on an Android 16 Pixel Fold emulator, recorded by <code>./demo.sh</code> in $(($(date +%s) - start)) s.</p>
<ul>$checks</ul>
<div class="row hero">$(fig unfolded-home "Unfolded:" "two adjacent pages side by side.")$(fig folded-home "Folded:" "one page on the cover screen.")</div>
<h2>Videos</h2>
<div class="row videos">
<figure><video src="unfolded.mp4" controls muted autoplay loop playsinline></video><figcaption><b>Unfolded:</b> drag an app to the other page, swipe up and type, hold an app and add it to home, dismiss the keyboard, hold a home icon, uninstall an app.</figcaption></figure>
<figure><video src="folded.mp4" controls muted autoplay loop playsinline></video><figcaption><b>Folded:</b> short swipes do nothing, swipe down for the notifications, change page, search, scroll, type, Go opens Settings, hold an app at the edge to make a new page.</figcaption></figure>
</div>
<h2>Search</h2>
<div class="row">$(fig unfolded-search "Swipe up:" "the keyboard opens on all apps.")$(fig unfolded-search-typing "Type:" "results narrow as you type.")$(fig folded-search "Folded:" "the same on the cover screen.")$(fig folded-notifications "Swipe down:" "the notifications.")</div>
<h2>Hold an app</h2>
<div class="row">$(fig hold-in-search "In search:" "app actions and add to home.")$(fig hold-on-home "On home:" "app actions and remove from home.")$(fig hold-uninstall "Installed app:" "uninstall too.")$(fig uninstall-dialog "Uninstall:" "Android's own dialog.")</div>
<h2>Home layout</h2>
<div class="row">$(fig drag "Drag:" "the target cell lights up; while dragging there is a page more.")$(fig folded-drag "At the edge:" "the pages turn and a new one appears.")$(fig half-open-home "Half open:" "still two pages, like a book.")</div>
<h2>Widgets</h2>
<div class="row">$(fig widget-picker "Search" "Find an app or widget and check its size.")$(fig widget "Add" "Hold an empty spot to add a widget.")$(fig widget-fit "Available space" "Chrome search is too wide beside the clock, so it goes below it.")</div>
<div class="row">$(fig widget-shift "Move" "Hold a widget and drag it to a new spot.")$(fig widget-blocked "Occupied" "A red outline means the widget will return to its original spot.")$(fig widget-drag "Change pages" "Move across the hinge or hold at the screen edge to turn the page.")</div>
<h2>Edge swipes</h2>
<p>Only a swipe opens the picker. Taps go to the app underneath. Swipe in for the picker’s Back and Home controls. Slide up or down to switch apps. Swipe from the left for Android’s live preview.</p>
<div class="row four">
<figure><video src="edge.mp4" controls muted autoplay loop playsinline></video><figcaption><b>Edge swipes</b> Scrub Android’s Back animation, switch apps and see how the picker responds to system blur.</figcaption></figure>
$(fig edge-near "Left edge" "Android starts revealing the previous activity.")$(fig edge-far "Keep pulling" "Clock moves with the swipe. Reverse to cancel.")
$(fig edge-settings-near "Inside Clock" "Begin swiping back from Settings.")$(fig edge-settings-far "Pull farther" "The clock shows through on the left.")$(fig edge-settings-restored "Reverse" "Settings returns to full size.")
$(fig edge-top-rim "Upper right" "Pull left from the bezel to see Home apps below.")$(fig edge-bottom-rim "Lower right" "Pull left from the bezel to see recent apps above.")
$(fig edge-enabled "System blur" "The whole backdrop blurs.")$(fig edge-tint "System blur off" "The picker dims other apps.")$(fig edge-home-blur "At Home" "Launcher icons can still blur when system blur is off.")
$(fig edge-recent "Slide up" "Files lifts clear of the thumb.")$(fig edge-lower "Slide down" "Settings floats over the faded icons.")$(fig edge-picker "Return to Calendar" "Release on its original spot.")$(fig edge-peek "Short pull" "The picker starts to appear.")$(fig edge-pull "Pull inward" "The arrow stays at the starting height. Release for Back.")$(fig edge-home "Pull farther" "Release for Home.")$(fig edge-back "Near the bottom" "Pull left for Back.")</div>
<pre>$log</pre>
$([ -z "$crash" ] || echo "<h2>Crash</h2><pre>$crash</pre>")
</main></body></html>
HTML
echo "done in $(($(date +%s) - start))s: demo/index.html"
if [ -z "${NO_OPEN:-}" ] && [ "$(uname -s)" = Darwin ]; then open "$OUT/index.html"; fi
exit $failed
