# Uchikado

A minimal Android home screen for phones and foldables, built from the command line without Android Studio. Android 13 and later.

| unfolded: two pages side by side | folded: one page on the cover screen |
| --- | --- |
| ![](screenshots/unfolded-home.jpg) | ![](screenshots/folded-home.jpg) |
| **swipe up: search, keyboard open** | **hold: app actions, add to home** |
| ![](screenshots/unfolded-search-typing.jpg) | ![](screenshots/hold-in-search.jpg) |

- **Home**: pages of apps, two side by side when unfolded. Hold an empty spot for its settings.
- **Widgets**. Hold an empty spot and choose *Add widget*, or hold an app and choose *Widgets*. Search by app or widget name. Sizes are in grid cells. Hold a widget and choose *Remove from home* to remove it.
- **Placement**. Widgets go as close as possible to where you pressed. If there’s no room on that page, Uchikado tries the other home pages. Widgets that don’t fit on any page are dimmed.
- **Swipe up**: search all apps. **Swipe down**: notifications.
- **Hold an app**: its actions, add to or remove from home, uninstall. Hold and move: drag it.
- **Edge handle**. Swipe in anywhere along the right edge. The invisible handle is 22 dp wide and as tall as the screen. Only a swipe opens the picker. Short taps go through to the app underneath. Holding still and releasing does nothing. Android still reserves touches on its system bars.
- **Switch apps**. Slide up from the handle for recent apps or down for the first home page. Release on an icon to switch apps. The picker follows the right edge while you swipe. If Android cancels the gesture during a screen change, swipe again.
- **Picker Back and Home**. Pull straight left from anywhere on the handle. Release when the arrow appears for Back or pull farther until it becomes a house for Home.
- **Predictive Back** works from the left edge. In supported apps you can preview the previous screen, ease back to cancel, or release to go back.

Android needs the original swipe to animate another app. The *Uchikado back* accessibility service handles Back, Home and short taps on the edge. It receives no accessibility events and has no screenshot or window-content access.

Android sends the initial touch to the handle. For a short, single-finger tap, Uchikado briefly stops intercepting touches and asks Android to repeat the tap once at the same screen position. This adds a small delay. A control can move before the tap arrives, and some apps may ignore simulated taps. Turning off the service also hides the handle so it cannot block buttons.

The handle also needs *Display over other apps* and two permissions only adb can grant to read recent apps. `install.sh` enables those and the Back service. Apps that hide overlays, like Settings and Files, show no handle.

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
