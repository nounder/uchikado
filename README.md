# Uchikado

A minimal Android home screen for phones and foldables, built from the command line without Android Studio. Android 13 and later.

| unfolded: two pages side by side | folded: one page on the cover screen |
| --- | --- |
| ![](screenshots/unfolded-home.jpg) | ![](screenshots/folded-home.jpg) |
| **swipe up: search, keyboard open** | **hold: app actions, add to home** |
| ![](screenshots/unfolded-search-typing.jpg) | ![](screenshots/hold-in-search.jpg) |

- **Home**: pages of apps, two side by side when unfolded. Hold an empty spot for its settings.
- **Swipe up**: search all apps. **Swipe down**: notifications.
- **Hold an app**: its actions, add to or remove from home, uninstall. Hold and move: drag it.
- **Edge handle**, at the right edge over every app: slide in and keep your thumb down: recent apps above it, your first home page below. Let go on one to switch to it. Straight in is back; keep going for home. Tap the handle to keep it open; hold it to move it.

The handle keeps Android's back gesture off its own short strip of the edge; back works everywhere else. It needs *Display over other apps*, the *Uchikado back* accessibility service, which only presses back and home (Android allows that only from an accessibility service), and two permissions only adb can grant, to read Android's recent apps. `install.sh` turns them all on. Apps that hide overlays, like Settings and Files, show no handle.

## Install on your phone

Turn on USB debugging (Settings → About phone → tap *Build number* 7 times, then Developer options → USB debugging), connect the phone and run:

```sh
./install.sh                    # over USB
./install.sh pair IP:PORT       # over Wi-Fi, once: the "Pair device with pairing code" address
./install.sh IP:PORT            # over Wi-Fi: the address on the Wireless debugging screen
```

To switch back to your previous launcher: Settings → Apps → Default apps → Home app. Keep `debug.p12`: an app signed with another key can't update the installed one.

## Try it without a phone

`./demo.sh` runs the launcher on an Android 16 Pixel Fold emulator and opens `demo/index.html`: screenshots, videos and a check of every step. The first run downloads about 2.3 GB.
