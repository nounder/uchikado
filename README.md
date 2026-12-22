# Uchikado

A minimal Android home screen for phones and foldables, built from the command line without Android Studio. Android 16 and later.

| unfolded: two pages side by side | folded: one page on the cover screen |
| --- | --- |
| ![](screenshots/unfolded-home.jpg) | ![](screenshots/folded-home.jpg) |
| **swipe up: search, keyboard open** | **hold: app actions, add to home** |
| ![](screenshots/unfolded-search-typing.jpg) | ![](screenshots/hold-in-search.jpg) |

- **Home**: pages of apps, two side by side when unfolded. Hold an empty spot for its settings.
- **Widgets**. Hold an empty spot and choose *Add widget*, or hold an app and choose *Widgets*. Search by app or widget name. Sizes are in grid cells. Hold a widget and choose *Remove from home* to remove it.
- **Move a widget**. Hold it until the menu appears, then drag without lifting your finger. A white outline shows where it will land. Red means the space is occupied and releasing will leave it where it was. Drag across the hinge or pause at the screen edge to change pages.
- **Placement**. Widgets go as close as possible to where you pressed. If there’s no room on that page, Uchikado tries the other home pages. Widgets that don’t fit on any page are dimmed.
- **Swipe up**: search all apps. **Swipe down**: notifications.
- **Hold an app**: its actions, add to or remove from home, uninstall. Hold and move: drag it.
- **Edge swipes**. Swipe from the right edge to show the picker. On Home, taps and long presses work all the way to the edge. Holding an app or widget starts its usual menu and drag gesture.
- **Switch apps**. Slide up from the right edge for recent apps or down for the first home page. Release on an icon to switch apps. The picker follows the right edge while you swipe. If Android cancels the gesture during a screen change, swipe again.
- **Picker Back and Home**. Pull straight left from the right edge. Release when the arrow appears for Back or pull farther until it becomes a house for Home.
- **Predictive Back** works from the left edge. In supported apps you can preview the previous screen, ease back to cancel, or release to go back.

Android needs the original swipe to animate another app. The *Uchikado* accessibility service handles Back, Home and short taps on the edge. It receives no accessibility events and has no screenshot or window-content access.

Home detects swipes directly, with no separate window along the edge. Over other apps, a transparent 22 dp touch area detects swipes. For short taps there, the accessibility service asks Android to repeat the tap once at the same position. This adds a small delay and some apps may ignore the tap. Disabling the service turns off edge swipes.

To read recent apps, the picker needs two permissions only adb can grant. `install.sh` grants those and enables the Back service. The handle and the picker are that service's windows: they lie over the system bars too, apps like Settings and Files cannot hide them, and the handle ends above the keyboard.

The picker shows a playing or paused session while its media notification is posted. `install.sh` enables notification access for *Uchikado media*. Android can deliver other non-conversation notifications too. The listener keeps only notification keys and media session tokens in memory. You can turn off notification access to hide the card.

Uchikado requests visibility of all installed packages so it can load widgets from apps without a launcher icon, including the system Battery widget.

### Edge blur

When Android supports live window blur, the picker blurs the entire backdrop as you pull. Otherwise, it blurs Uchikado’s own Home icons and dims the wallpaper and other apps. Blur needs no accessibility service. Uchikado never captures the screen.

## Install on your phone

Turn on USB debugging (Settings → About phone → tap *Build number* 7 times, then Developer options → USB debugging), connect the phone and run:

```sh
./install.sh                    # over USB
./install.sh pair IP:PORT       # over Wi-Fi, once: the "Pair device with pairing code" address
./install.sh IP:PORT            # over Wi-Fi: the address on the Wireless debugging screen
./install.sh --uninstall        # remove the app and its accessibility service
```

To switch back to your previous launcher: Settings → Apps → Default apps → Home app. Keep `debug.p12`: an app signed with another key can't update the installed one.

## Try it without a phone

`./demo.sh` runs the launcher on an Android 16 Pixel Fold emulator and opens `demo/index.html`: screenshots, videos and a check of every step. The first run downloads about 2.3 GB.

## Build and test

`./build.sh` builds `build/uchikado.apk` and runs the unit tests on your computer. `RELEASE=1 ./build.sh` builds an APK shrunk by R8.
