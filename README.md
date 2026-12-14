# Uchikado

A minimal Android home screen for phones and foldables, built from the command line without Android Studio. Android 13 and later.

| unfolded: two pages side by side | folded: one page on the cover screen |
| --- | --- |
| ![](screenshots/unfolded-home.jpg) | ![](screenshots/folded-home.jpg) |
| **swipe up: search, keyboard open** | **hold: app actions, add to home** |
| ![](screenshots/unfolded-search-typing.jpg) | ![](screenshots/hold-in-search.jpg) |

- **Home**: pages of apps, two side by side when unfolded. Hold an empty spot for its settings.
- **Widgets**. Hold an empty spot and choose *Add widget*. Widgets use their default size. Hold a widget and choose *Remove from home* to remove it.
- **Swipe up**: search all apps. **Swipe down**: notifications.
- **Hold an app**: its actions, add to or remove from home, uninstall. Hold and move: drag it.
- **Edge handle**. Swipe left from the right edge near the top or bottom, about 15% of the screen height from either end. Keep your thumb down and slide up for recent apps or down for the first home page. Release on an icon to switch apps. Tap the handle to keep the picker open.
- **Predictive Back** works from the right edge in the middle. In supported apps you can preview the previous screen, ease back to cancel, or release to go back.
- **Picker Back and Home**. Pull straight left from either end of the handle. Release when the arrow appears for Back or pull farther until it becomes a house for Home. You can also start just inside Android’s Back gesture area anywhere along the handle. With three-button navigation the picker uses the whole handle. On Android 14 and later, swiping Back on a tap-open picker also lets you peek behind it.

The handle runs from 10% to 90% of screen height. With gesture navigation, Android allows 200 dp of the edge to be reserved for app gestures. The first and last 80 dp of the handle open the picker from the bezel. The remaining 40 dp keep the shortcut in the center, starting 12 dp inward.

Android needs the original swipe to animate another app. The picker’s own Back and Home actions run on release through the *Uchikado back* accessibility service. Uchikado uses that service only for those two actions. It has no screenshot or window-content access. The handle also needs *Display over other apps* and two permissions only adb can grant to read recent apps. `install.sh` enables those and the Back service. Apps that hide overlays, like Settings and Files, show no handle.

Uchikado requests visibility of all installed packages so it can load widgets from apps without a launcher icon, including the system Battery widget.

### Edge blur

When Android supports live window blur, the picker blurs the entire backdrop as you pull. Otherwise, it blurs Uchikado’s own Home icons and dims the wallpaper and other apps. Blur needs no accessibility service. Uchikado never captures the screen.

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
