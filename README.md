# Uchikado

A minimal Android home screen app, built from the command line without Android Studio or the SDK manager.
It targets Android 16 (API 36, compiled against the newest Android 16 SDK, 36.1) and runs on Android 13 and later.

| unfolded: two pages side by side | folded: one page on the cover screen |
| --- | --- |
| ![](screenshots/unfolded-home.jpg) | ![](screenshots/folded-home.jpg) |
| **swipe up: search, keyboard open** | **hold: app actions, add to home** |
| ![](screenshots/unfolded-search-typing.jpg) | ![](screenshots/hold-in-search.jpg) |

More in [`screenshots/`](screenshots), taken on an Android 16 Pixel Fold emulator.

- **Home**: starts empty. Pages of a 5×7 grid with dots underneath, icons without names (hold an empty spot to turn names on). Swipe sideways to change page.
- **Unfolded foldable** (any screen at least 600dp wide and 500dp tall): two adjacent pages side by side. Folded, the cover screen shows one page.
- **Swipe down**: the notifications. A swipe up or down counts once it covers 80 dp (about 1.3 cm), so a touch that slips opens nothing.
- **Swipe up**: the keyboard opens on a search field and all apps are listed, filtered as you type. The keyboard's Go key opens the first result. Dismissing the keyboard (or pressing back or home) returns to the home screen.
- **Hold an app**: a popover with the app's own actions (its shortcuts), *Add to home* (*Remove from home* on the home screen) and *Uninstall*.
- **Hold and move**: drag the app to any home cell. Dropping it on another app swaps the two. Hold it at the left or right edge to change page; past the last page a new one appears.
- **Edge handle**: a small bar on the right edge of the screen, over every app, for the right thumb. Slide in from it and keep your thumb down: a wheel of your recently used apps opens around it, like Blender's pie menus. The newest is straight in, older ones fan out above and below (up to 7, not the app on screen). The app your thumb points at lights up with its name; let go to switch to it. Let go back in the middle to switch to none. So a quick flick straight in goes back to your last app. Tap the handle instead: the wheel stays open; tap an app, or tap beside it or go back to close it. Hold the handle, then move it up or down the edge. Turn it on or off by holding an empty spot on the home screen.

## Edge handle and the back gesture

With gesture navigation, back is a swipe in from the left or right edge, the same move that opens the wheel. Android would take that touch away from the handle and run back. So:

- The handle keeps back off its own strip of the edge (24 × 112 dp, with *gesture exclusion*; Android allows up to 200 dp per edge). A slide in that starts on the handle opens the wheel.
- Everywhere else on both edges, back works as usual, in every app. If the handle is in the way, hold it and move it up or down.
- While the wheel is open after a tap, back closes the wheel, not the app underneath.

It needs two permissions, which `install.sh` grants (Settings can take them away again): *Display over other apps* to draw over other apps, and *Usage access* to know which apps you used recently. Android doesn't give a home app the system's own list of recent apps (that's the overview screen's), so the wheel holds one entry per app, without screenshots. Android hides other apps' overlays on Settings screens and permission dialogs (against tapjacking), so the handle isn't there.

## Foldables

- **Is it a foldable?** Foldables have a hinge-angle sensor (`Sensor.TYPE_HINGE_ANGLE`). Other phones and tablets don't.
- **Fold state:** that sensor reports the hinge angle. Below 30° is folded, up to 150° is half open, beyond that is open. These are the same thresholds Android uses for its own fold states. On the emulator they matched Android's CLOSED, HALF_OPENED and OPENED states.
- **Two pages or one:** decided by the size of the launcher's screen. Unfolding moves the launcher to the big inner screen, which is what the two-page layout needs to know. It also works on tablets.

Watch it live with `.tools/platform-tools/adb logcat -s uchikado`:

```
uchikado: fold: folded (0°)
uchikado: screen 1080x1898: 1 page(s), folded
uchikado: fold: open (180°)
uchikado: screen 2208x1682: 2 page(s), open
uchikado: fold: half open (90°)
uchikado: edge: 3 recent app(s)
```

## Try it without a phone

```sh
./demo.sh
```

This runs the launcher on an Android 16 Pixel Fold emulator, records it, and opens the result, `demo/index.html`: screenshots, three videos (unfolded, folded, edge handle) and a check of every step. The first run downloads the emulator (~2.3 GB) and sets it up once (~2 minutes). After that, a run takes about a minute. Every run starts from the same saved emulator state, so it records the same pictures. `NO_OPEN=1 ./demo.sh` leaves the page closed.

## Install on your phone

1. On the phone, enable developer options (Settings → About phone → tap *Build number* 7 times), then turn on **USB debugging** in Settings → System → Developer options.
2. Connect the phone over USB, accept the prompt on the phone, and run:

   ```sh
   ./install.sh
   ```

   This downloads the tools on the first run, builds the app, installs it and makes it your home app. It only installs on the phone on USB, even if an emulator is running too. If the phone isn't ready yet, it waits for it.

Over Wi-Fi instead: turn on **Wireless debugging** in Developer options, then:

```sh
./install.sh pair 192.168.1.20:37000   # once: "Pair device with pairing code" address, then type the code
./install.sh 192.168.1.20:41000        # the IP address & port shown on the Wireless debugging screen
```

To go back to your previous launcher: Settings → Apps → Default apps → Home app. To remove the app: `.tools/platform-tools/adb uninstall app.uchikado`.

## Files

| file | what it does |
| --- | --- |
| `AndroidManifest.xml` | declares the home activity. There is no `res/` folder: the theme and icon come from Android itself |
| `src/Launcher.java` | the home screen and search |
| `src/Edge.java` | the edge handle and its wheel of recent apps |
| `setup.sh` | downloads the toolchain into `.tools/` once (~400 MB, mostly the JDK) |
| `build.sh` | aapt2 (manifest) → javac → d8 (dex) → sign → `build/uchikado.apk` |
| `install.sh` | build, `adb install`, set as home app, allow the edge handle's permissions |
| `demo.sh` | the emulator demo: `demo/index.html` |
| `tools/Sign.java` | signs the APK with `debug.p12` (made on the first build) |
| `tools/Png.java` | turns the demo's raw screenshots into PNGs |

The toolchain consists of a JDK (Temurin 21; skipped if `JAVA_HOME` is set), `android.jar`, and `aapt2`, `d8` and `apksig` from Google's Maven repository. `adb` is also downloaded unless it is already on your `PATH`.

Keep `debug.p12`. An app signed with a different key can't update the installed one, so you'd have to uninstall first.
