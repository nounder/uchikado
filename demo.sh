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

# --- install them, with a fixed home screen and the edge handle's permissions
$adb install -r build/uchikado.apk > /dev/null
$adb install -r build/demo-app/demo.apk > /dev/null
$adb shell appops set app.uchikado SYSTEM_ALERT_WINDOW allow   # "Display over other apps"
$adb shell appops set app.uchikado GET_USAGE_STATS allow       # Android's recent apps: the next three
$adb shell pm grant app.uchikado android.permission.PACKAGE_USAGE_STATS
$adb shell pm grant app.uchikado android.permission.DUMP
$adb shell settings put secure enabled_accessibility_services app.uchikado/app.uchikado.Back   # its back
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
hold() { sh input swipe $1 $2 $1 $2 700; }   # long press
typing() { for c in $(echo $1 | fold -w1); do sh input text $c; done; }
shot() { $adb exec-out screencap -d $D > "$OUT/$1.raw"; }   # raw: 0.25 s; a PNG made on the emulator takes 2 s
record() { sh screenrecord --display-id $D --size $1 --bit-rate 6000000 /sdcard/$2.mp4 < /dev/null & rec=$!; sleep 0.5; }
stop() { sleep 0.5; sh pkill -INT screenrecord; wait $rec; $adb pull /sdcard/$1.mp4 "$OUT/" > /dev/null; }
until_shown() {   # wait (at most 10 s) for an app's window, then for its animation
  n=0; until sh dumpsys window | grep -q "mCurrentFocus=.*$1" || [ $((n += 1)) -gt 40 ]; do sleep 0.2; done; sleep 0.6
}
focus() { sh dumpsys window | grep -m1 mCurrentFocus; }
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
tap 995 1881; until_shown settings.Settings         # the keyboard's Go key opens the first result
sh input keyevent KEYCODE_HOME; sleep 0.7
drag 324 494 20 494 12 folded-drag                  # hold Photos at the left edge: pages turn, a new one appears
stop folded

# the edge handle (right edge, 1017-1080 x 784-1309 here): use a few apps, then switch between them from the edge.
# Slid in at y 1046, the picker keeps a row free there, 931-1161. Above it, at the edge, a column of recent apps not
# on the home screen, 147 px each: the newest, Files, at 985,857. Below it, the first home page in tight 173 px cells
# from 206,1161: Calendar at 466,1248. In the row: back once 105 px in (40 dp), home left of 481.
# (Files hides other apps' overlays, as Settings does: no handle over it.)
for c in com.google.android.calendar/com.android.calendar.AllInOneActivity \
         com.google.android.documentsui/com.android.documentsui.LauncherActivity \
         com.google.android.deskclock/com.android.deskclock.DeskClock; do sh am start -W -n $c > /dev/null; done
record 540x1046 edge
sh input motionevent DOWN 1070 1046                 # slide in from the handle, down into the home page, finger down:
for p in "1040 1056" "990 1080" "930 1120" "850 1150" "760 1190" "620 1220" "500 1240" "470 1248" "466 1248"; do
  sh input motionevent MOVE $p; done
sleep 0.6; shot edge-picker; picker=$(sh dumpsys window windows | grep -m1 'uchikado picker')   # Calendar grows
sh input motionevent UP 466 1248; until_shown calendar; picked=$(focus)   # let go: Calendar
sh input motionevent DOWN 1070 1046                 # straight in, a very little: no app, not back yet
for x in 1045 1030 1025; do sh input motionevent MOVE $x 1046; done; sleep 0.3
sh input motionevent UP 1025 1046; sleep 0.8; nudged=$(focus)
sh input motionevent DOWN 1070 1046                 # straight in, far enough: the back arrow
for x in 1040 980 900 820 740 736; do sh input motionevent MOVE $x 1046; done; sleep 0.3; shot edge-pull
sh input motionevent UP 736 1046; until_shown deskclock; pulled=$(focus)   # let go: back to Clock
tap 1060 1046; sleep 0.6; shot edge-tap; tapped=$(focus)   # a tap: the picker stays open
tap 985 857; until_shown documentsui; switched=$(focus)    # tap Files, the newest recent app
clock() { sh am start -W -n com.google.android.deskclock/com.android.deskclock.DeskClock > /dev/null; sleep 0.6; }
clock                                               # Clock again (no handle over Files)
tap 1060 1046; sleep 0.6                            # the picker again,
sh input swipe 1076 1500 560 1510 200; sleep 0.8    # and back: that closes the picker, not Clock
closed=$(focus)
sh input motionevent DOWN 1076 1500                 # sideways from the edge below the handle: back, with its preview
for x in 1040 980 900 820 760; do sh input motionevent MOVE $x 1505; done; sleep 0.3; shot edge-back
sh input motionevent UP 760 1505; sleep 1.2; went_back=$(focus)   # Clock is gone
clock
sh input motionevent DOWN 1070 1046                 # straight in, further: the house
for x in 1040 980 900 800 700 600 500 420 416; do sh input motionevent MOVE $x 1046; done; sleep 0.3; shot edge-home
sh input motionevent UP 416 1046; until_shown uchikado.Launcher; homed=$(focus)   # let go: home
stop edge
sh input keyevent KEYCODE_HOME; sleep 0.7           # back home: the launcher follows the hinge while it is in front
$adb emu unfold > /dev/null; sleep 1; $adb emu sensor set hinge-angle0 90 > /dev/null; until_logged "fold: half open"
D=$IN; shot half-open-home

# --- checks
log=$($adb logcat -d -s uchikado | grep -E 'fold:|screen |swipe |notifications:|edge:' | sed 's/.*uchikado: //')
checks="" failed=0
check() {
  if eval "$2" > /dev/null 2>&1; then r="✓ $1"; checks="$checks<li>$r</li>"; else r="✗ $1"; checks="$checks<li class=bad>$r</li>"; failed=1; fi
  echo "$r"
}
crash=$($adb logcat -d -b crash | head -40)
check "No crash" '[ -z "$crash" ]'
[ -z "$crash" ] || echo "$crash"
check "Open: two pages side by side" 'echo "$log" | grep -q "2 page(s), open"'
check "Folded: one page on the cover screen" 'echo "$log" | grep -q "1 page(s), folded"'
check "Half open detected" 'echo "$log" | grep -q "fold: half open"'
check "Short swipes up and down do nothing" '[ "$short" = 0 ]'
check "Swipe down opened the notifications" 'echo "$shade" | grep -q NotificationShade'
check "Add to home put Contacts on the home screen" '$adb shell run-as app.uchikado cat shared_prefs/Launcher.xml | grep -q contacts'
check "Uninstall removed Demo App" '! $adb shell pm list packages | grep -q com.example.demo'
check "Go opened Settings" '$adb logcat -d | grep -q "START u0.*cmp=com.android.settings/.Settings"'
check "Edge handle: sliding in from it opens the picker with Android's recent apps, not back" '[ -n "$picker" ] && echo "$log" | grep -qE "edge: [1-9]"'
check "Edge handle: letting go on a home screen app switches to it" 'echo "$picked" | grep -qE "calendar|gms"'
check "Edge handle: a very short pull straight in does nothing" 'echo "$nudged" | grep -qE "calendar|gms"'
check "Edge handle: a pull straight in is back" 'echo "$log" | grep -qx "edge: back" && echo "$pulled" | grep -q deskclock'
check "Edge handle: a long pull straight in is home" 'echo "$log" | grep -qx "edge: home" && echo "$homed" | grep -q uchikado.Launcher'
check "Edge handle: a tap keeps the picker open; tapping a recent app switches to it" 'echo "$tapped" | grep -q "uchikado picker" && echo "$switched" | grep -q documentsui'
check "Edge handle: back still works on the rest of the edge" '! echo "$went_back" | grep -qE "deskclock|uchikado picker"'
check "Edge handle: back closes the picker, not the app" 'echo "$closed" | grep -q deskclock'
check "All three videos recorded" '[ -s "$OUT/unfolded.mp4" ] && [ -s "$OUT/folded.mp4" ] && [ -s "$OUT/edge.mp4" ]'
"$J/bin/java" -Djava.awt.headless=true tools/Png.java "$OUT"/*.raw   # the screenshots as half-size PNGs, all at once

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
<h2>Drag and fold</h2>
<div class="row">$(fig drag "Drag:" "the target cell lights up; while dragging there is a page more.")$(fig folded-drag "At the edge:" "the pages turn and a new one appears.")$(fig half-open-home "Half open:" "still two pages, like a book.")</div>
<h2>Edge handle</h2>
<p>An invisible strip at the right edge, over every app. Slide in from it and keep the thumb down: above the thumb, Android's recent apps that are not on the home screen; below it, the first home page. The app under the thumb grows; let go to switch to it. Straight in is a free row: pull a little and let go to go back, or on past the apps to go home. Back still works everywhere else on the edge.</p>
<div class="row four">
<figure><video src="edge.mp4" controls muted autoplay loop playsinline></video><figcaption><b>Edge handle:</b> slide in to Calendar, a very short pull (nothing), a pull (back to Clock), tap and pick Files, the picker again over Clock, back closes it, back from the edge, a long pull (home).</figcaption></figure>
$(fig edge-picker "Slide in, keep the thumb down:" "recent apps above, the first home page below. Calendar grows: let go to switch.")$(fig edge-pull "Straight in:" "the back arrow. Let go: back.")$(fig edge-home "Further in:" "a house. Let go: home.")$(fig edge-tap "Tap it:" "it stays open; tap an app.")$(fig edge-back "Below the handle:" "back, as anywhere else at the edge.")</div>
<pre>$log</pre>
$([ -z "$crash" ] || echo "<h2>Crash</h2><pre>$crash</pre>")
</main></body></html>
HTML
echo "done in $(($(date +%s) - start))s: demo/index.html"
if [ -z "${NO_OPEN:-}" ] && [ "$(uname -s)" = Darwin ]; then open "$OUT/index.html"; fi
exit $failed
