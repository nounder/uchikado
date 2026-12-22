package app.uchikado.demo;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The demo, run on the emulator itself: the scenario, its screenshots (halved and written as PNGs), the checks and
 * index.html. It writes those to its own cache folder, the shell user records the videos to /data/local/tmp/uchikado-demo,
 * and at the end everything is copied there for the host to fetch: neither needs the shared storage, where Android 16
 * keeps the shell out of Android/data. The host installs build/uchikado.apk, the demo app and this runner (debuggable,
 * for run-as), and starts it:
 *   adb shell am instrument -w -e elapsedSec SECONDS app.uchikado.demo/.DemoDevice
 * Each line it prints is a check (✓ or ✗), a note, or one of:
 *   HOST:n:fold | HOST:n:unfold | HOST:n:hinge DEGREES   the hinge is the emulator's, moved from the host (adb emu).
 *                                                        Then: adb shell settings put global uchikado_ack n
 *   DEMO_ERROR: ...                                      the run broke off
 *   DEMO_RESULT:PASS | DEMO_RESULT:FAIL                  the last line
 * Shell commands run as the shell user through UiAutomation, touches and keys are injected in-process, and
 * accessibility services stay connected (Uchikado's is one).
 */
public final class DemoDevice extends Instrumentation {
    static final String BACK = "app.uchikado/app.uchikado.Back";
    static final List<String> NOTICE = List.of("Edge swipes are off. Tap to turn on “Uchikado”");
    static final String CLOCK = "com.google.android.deskclock/com.android.deskclock.DeskClock";
    static final String IN = "4619827259835644672", CO = "4619827551948147201";   // display ids: inside, cover screen
    static final String ACK = "uchikado_ack";
    static final String STAGE = "/data/local/tmp/uchikado-demo";   // the shell's: the videos, then all for the host

    static final Pattern PICKER = Pattern.compile("Window #.*uchikado picker");
    static final Pattern EDGE_OR_PICKER = Pattern.compile("Window #.*uchikado (edge|picker)\\}");
    static final Pattern PREVIEW = Pattern.compile("Animation: .*BackNavigationController|Window #.*uchikado picker");

    private UiAutomation ui;
    private File outDir;
    private long elapsedOffsetSec;              // seconds the host had already spent before starting us
    private final long beganAtMs = SystemClock.elapsedRealtime();
    private Method injectNoWait;                // UiAutomation.injectInputEvent(event, sync, waitForAnimations)
    private long downTime;                      // of the touch in progress
    private int hostSeq;
    private String display = IN;                // the screen that shot() and record() capture
    private volatile Thread recording;

    private final ExecutorService pngPool = Executors.newFixedThreadPool(4);
    private final Map<String, EdgePixels.Pixels> edgeImages = new ConcurrentHashMap<>();   // "edge-" pictures, halved
    private final Queue<String> pngFailures = new ConcurrentLinkedQueue<>();

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        String elapsed = arguments == null ? null : arguments.getString("elapsedSec");
        if (elapsed != null)
            try {
                elapsedOffsetSec = Long.parseLong(elapsed.trim());
            } catch (NumberFormatException e) {
                // not a number: 0
            }
        start();
    }

    long elapsedSeconds() {
        return elapsedOffsetSec + (SystemClock.elapsedRealtime() - beganAtMs) / 1000;
    }

    @Override public void onStart() {
        boolean ok = false;
        try {
            ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            if (ui == null) throw new IllegalStateException("no UiAutomation");
            ok = demo();
        } catch (Throwable t) {
            StringWriter trace = new StringWriter();
            t.printStackTrace(new PrintWriter(trace, true));
            emit("DEMO_ERROR: " + trace.toString().trim());
            ok = false;
        } finally {
            pngPool.shutdownNow();
            if (ui != null)
                try {
                    if (recording != null) sh("pkill -INT screenrecord");
                    sh("settings delete global " + ACK);
                } catch (RuntimeException e) {
                    // nothing left to clean up with
                }
        }
        Bundle done = new Bundle();
        done.putString(REPORT_KEY_STREAMRESULT, ok ? "DEMO_RESULT:PASS\n" : "DEMO_RESULT:FAIL\n");
        finish(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED, done);
    }

    // ------------------------------------------------------------------------------------------- host and shell

    /** A line for the host, as it happens. */
    void emit(String line) {
        Bundle b = new Bundle();
        b.putString(Instrumentation.REPORT_KEY_STREAMRESULT, line + "\n");
        sendStatus(1, b);
    }

    static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** Asks the host to move the hinge ("fold", "unfold", "hinge 90") and waits until it says it has. */
    void host(String command) {
        int seq = ++hostSeq;
        emit("HOST:" + seq + ":" + command);
        long giveUp = SystemClock.uptimeMillis() + 15000;
        for (int i = 1; ; i++) {
            if (ack(i % 20 == 0) >= seq) return;
            if (SystemClock.uptimeMillis() >= giveUp)
                throw new IllegalStateException("no answer from the host in 15 s to: " + command);
            pause(25);
        }
    }

    /** The last request the host has answered. Read in-process; every half second, or if that fails, by command. */
    int ack(boolean byCommand) {
        try {
            int ack = Settings.Global.getInt(getContext().getContentResolver(), ACK, 0);
            if (!byCommand) return ack;
        } catch (RuntimeException e) {
            // not readable from here
        }
        try {
            return Integer.parseInt(sh("settings get global " + ACK).trim());
        } catch (NumberFormatException e) {
            return 0;   // "null": not set
        }
    }

    /**
     * Runs a command line as the shell user and returns what it printed. A shell reads it from its input, so quotes,
     * pipes and several lines work (UiAutomation alone splits a command at spaces). The command's own input is empty.
     */
    String sh(String command) { return shell(command, "2>/dev/null"); }

    /** As sh(), with the error messages in what it returns. */
    String shErrors(String command) { return shell(command, "2>&1"); }

    private String shell(String command, String errors) {
        ParcelFileDescriptor[] io = ui.executeShellCommandRw("sh");   // [0]: what it prints, [1]: its input
        try (InputStream from = new ParcelFileDescriptor.AutoCloseInputStream(io[0])) {
            try (OutputStream to = new ParcelFileDescriptor.AutoCloseOutputStream(io[1])) {
                to.write(("{ " + command + "\n} </dev/null " + errors + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // it ended before reading everything
            }
            return new String(from.readAllBytes(), StandardCharsets.UTF_8).replace("\r", "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String quote(String text) { return "'" + text.replace("'", "'\\''") + "'"; }

    static List<String> lines(String text) { return text.isEmpty() ? List.of() : Arrays.asList(text.split("\n")); }

    /** The lines of text in which the pattern is found, like grep. */
    static String grep(String text, Pattern pattern) {
        StringBuilder found = new StringBuilder();
        for (String line : lines(text))
            if (pattern.matcher(line).find()) found.append(found.length() == 0 ? "" : "\n").append(line);
        return found.toString();
    }

    /** The first such line, or "": grep -m1. */
    static String first(String text, Pattern pattern) {
        for (String line : lines(text)) if (pattern.matcher(line).find()) return line;
        return "";
    }

    static boolean found(String text, String regex) { return Pattern.compile(regex).matcher(text).find(); }

    // ------------------------------------------------------------------------------------------------------ setup

    /** A fixed status bar: 12:00, full battery, full Wi-Fi, no notifications (and no mobile icon: it says 3G). */
    void statusbar() {
        StringBuilder all = new StringBuilder();
        for (String command : List.of("enter", "clock -e hhmm 1200", "battery -e level 100 -e plugged false",
                "notifications -e visible false", "network -e wifi show -e level 4 -e fully true",
                "network -e mobile hide"))
            all.append("am broadcast -a com.android.systemui.demo -e command ").append(command).append('\n');
        sh(all.toString());
    }

    /** Home screen: 8 apps on page 1, 4 on page 2 (slot = page * 35 + row * 5 + column). */
    static String seededPrefs() {
        List<String> slots = new ArrayList<>(List.of(
                "com.android.chrome/com.google.android.apps.chrome.Main",
                "com.google.android.calendar/com.android.calendar.AllInOneActivity",
                "com.android.camera2/com.android.camera.CameraLauncher",
                CLOCK,
                "com.google.android.gm/.ConversationListActivityGmail",
                "com.google.android.apps.maps/com.google.android.maps.MapsActivity",
                "com.google.android.apps.photos/.home.HomeActivity",
                "com.android.settings/.Settings"));
        while (slots.size() < 35) slots.add("");
        slots.addAll(List.of(
                "com.google.android.youtube/.app.honeycomb.Shell$HomeActivity",
                "com.google.android.documentsui/com.android.documentsui.LauncherActivity",
                "com.google.android.apps.messaging/.ui.ConversationListActivity",
                "com.google.android.dialer/.extensions.GoogleDialtactsActivity"));
        return "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?><map><int name=\"cols\" value=\"5\" />"
                + "<int name=\"rows\" value=\"7\" />\n<string name=\"slots\">" + String.join("\n", slots)
                + "</string></map>\n";
    }

    /** A fixed home screen and the permissions for edge swipes. Both apps are installed already, by the host. */
    void setup() {
        sh("settings delete global " + ACK);
        File[] old = outDir.listFiles();   // flat: pictures and index.html of the last run
        if (old != null) for (File file : old) if (!file.delete()) throw new IllegalStateException("cannot delete " + file);
        if (!outDir.mkdirs() && !outDir.isDirectory()) throw new IllegalStateException("cannot create " + outDir);
        sh("rm -rf " + STAGE + " && mkdir -p " + STAGE);
        if (!sh("test -d " + STAGE + " && test -w " + STAGE + " && echo ok").trim().equals("ok"))
            throw new IllegalStateException("cannot create " + STAGE);
        // Before anything starts the app: its first process finds this home screen on disk
        String seeding = shErrors("printf '%s' " + quote(seededPrefs())
                + " | run-as app.uchikado sh -c 'mkdir -p shared_prefs && cat > shared_prefs/Launcher.xml'");
        if (!prefs().contains("name=\"slots\""))
            throw new IllegalStateException("could not write the home screen of app.uchikado (is build/uchikado.apk"
                    + " installed, and debuggable?): " + seeding.trim());
        sh("appops set app.uchikado GET_USAGE_STATS allow\n"           // Android's recent apps: all three
                + "pm grant app.uchikado android.permission.PACKAGE_USAGE_STATS\n"
                + "pm grant app.uchikado android.permission.DUMP\n"
                + "cmd notification allow_listener app.uchikado/app.uchikado.MediaNotifications\n"   // what plays
                + "appops set app.uchikado MEDIA_ROUTING_CONTROL allow");                 // and where
        enableBack();                                                  // Back, Home and edge taps
        sh("cmd package set-home-activity app.uchikado/.Launcher\nlogcat -c");
        sh("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
        statusbar();
    }

    void enableBack() {
        sh("settings put secure enabled_accessibility_services " + BACK
                + "\nsettings put secure accessibility_enabled 1");
    }

    // ------------------------------------------------------------------------------------------------- UI helpers

    /** Injected like `input`: without waiting for window animations, where Android lets a test say so. */
    boolean inject(InputEvent event) {
        if (injectNoWait != null)
            try {
                return (Boolean) injectNoWait.invoke(ui, event, true, false);
            } catch (IllegalAccessException | IllegalArgumentException e) {
                injectNoWait = null;
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException re) throw re;
                if (e.getCause() instanceof Error err) throw err;
                return false;
            }
        return ui.injectInputEvent(event, true);
    }

    /** One finger on the touch screen. */
    void motion(int action, int x, int y) {
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) downTime = now;
        boolean lifted = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        MotionEvent.PointerProperties finger = new MotionEvent.PointerProperties();
        finger.id = 0;
        finger.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords at = new MotionEvent.PointerCoords();
        at.x = x;
        at.y = y;
        at.pressure = lifted ? 0f : 1f;
        at.size = 1f;
        MotionEvent event = MotionEvent.obtain(downTime, now, action, 1, new MotionEvent.PointerProperties[] {finger},
                new MotionEvent.PointerCoords[] {at}, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        boolean sent;
        try {
            sent = inject(event);
        } finally {
            event.recycle();
        }
        if (!sent && action == MotionEvent.ACTION_DOWN) emit("touch at " + x + ", " + y + " was not delivered");
    }

    void down(int x, int y) { motion(MotionEvent.ACTION_DOWN, x, y); }

    void move(int x, int y) { motion(MotionEvent.ACTION_MOVE, x, y); }

    void up(int x, int y) { motion(MotionEvent.ACTION_UP, x, y); }

    void cancel(int x, int y) { motion(MotionEvent.ACTION_CANCEL, x, y); }

    void tap(int x, int y) {
        down(x, y);
        pause(25);
        up(x, y);
    }

    void key(int code) {
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP})
            if (!inject(new KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)))
                emit("key " + KeyEvent.keyCodeToString(code) + " was not delivered");
    }

    /** Takes ms, a point every frame. */
    void swipe(int x1, int y1, int x2, int y2, int ms) {
        down(x1, y1);
        for (;;) {
            pause(16);
            long t = SystemClock.uptimeMillis() - downTime;
            if (t >= ms) break;
            move(x1 + (int) ((x2 - x1) * t / ms), y1 + (int) ((y2 - y1) * t / ms));
        }
        move(x2, y2);
        up(x2, y2);
    }

    /** Finger moves along one height, two frames apart: the speed of a hand. */
    void moveX(int y, int... xs) {
        for (int x : xs) {
            pause(28);
            move(x, y);
        }
    }

    /** Finger moves through x, y pairs. */
    void movePath(int... xy) {
        for (int i = 0; i < xy.length; i += 2) {
            pause(28);
            move(xy[i], xy[i + 1]);
        }
    }

    /** Longer than Android's long press takes (0.4 s). */
    void hold(int x, int y) {
        down(x, y);
        pause(750);
        up(x, y);
    }

    /** One key at a time, as a person types: the results narrow in the video. */
    void typing(String text) {
        KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
        if (events == null) throw new IllegalStateException("no keys for: " + text);
        for (KeyEvent event : events) {
            inject(KeyEvent.changeTimeRepeat(event, SystemClock.uptimeMillis(), 0));
            pause(25);
        }
    }

    /**
     * A screenshot at half size: demo/NAME.png. Taken now (after the frames in progress), halved and written in the
     * background. The "edge-" ones stay in memory for EdgePixels.
     */
    void shot(String name) {
        pause(64);
        int w = display.equals(IN) ? 2208 : 1080, h = display.equals(IN) ? 1840 : 2092;
        Bitmap bmp = null;
        try {
            bmp = ui.takeScreenshot();
        } catch (RuntimeException e) {
            // as if there were none
        }
        if (bmp != null && bmp.getWidth() == w && bmp.getHeight() == h) {
            if (bmp.getConfig() == Bitmap.Config.HARDWARE) {
                Bitmap software = bmp.copy(Bitmap.Config.ARGB_8888, false);
                bmp.recycle();
                bmp = software;
            }
            if (bmp != null) {
                int[] full;
                try {
                    full = new int[w * h];
                    bmp.getPixels(full, 0, w, 0, 0, w, h);
                } finally {
                    bmp.recycle();
                }
                encodeLater(name, () -> EdgePixels.downsampleArgb(w, h, full));
                return;
            }
        }
        if (bmp != null) bmp.recycle();
        byte[] raw;   // another screen than Android's default one, or no picture: the screen by its id
        try (InputStream from = new ParcelFileDescriptor.AutoCloseInputStream(
                ui.executeShellCommand("screencap -d " + display))) {
            raw = from.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        encodeLater(name, () -> EdgePixels.downsampleRaw(name, raw));
    }

    interface Halving {
        EdgePixels.Pixels halve() throws IOException;
    }

    void encodeLater(String name, Halving picture) {
        pngPool.execute(() -> {
            try {
                encodeHalf(name, picture.halve());
            } catch (IOException | RuntimeException | Error e) {
                pngFailures.add(name + ".png: " + e);
            }
        });
    }

    void encodeHalf(String name, EdgePixels.Pixels half) throws IOException {
        if (name.startsWith("edge-")) edgeImages.put(name.substring(5), half);
        int[] rgb = half.rgb(), opaque = new int[rgb.length];
        for (int i = 0; i < rgb.length; i++) opaque[i] = rgb[i] | 0xFF000000;
        Bitmap out = Bitmap.createBitmap(opaque, half.width(), half.height(), Bitmap.Config.ARGB_8888);
        out.setHasAlpha(false);
        try (FileOutputStream file = new FileOutputStream(new File(outDir, name + ".png"))) {
            if (!out.compress(Bitmap.CompressFormat.PNG, 100, file)) throw new IOException("not written");
        } finally {
            out.recycle();
        }
    }

    /** Recorded by the shell user, straight into its folder. */
    void record(String size, String name) {
        String command = "screenrecord --display-id " + display + " --size " + size + " --bit-rate 6000000 "
                + STAGE + "/" + name + ".mp4";
        Thread thread = new Thread(() -> {
            try {
                sh(command);
            } catch (RuntimeException e) {
                emit("recording " + name + ": " + e);
            }
        }, "record-" + name);
        thread.start();
        recording = thread;
        pause(500);
    }

    void stopRecord() {
        pause(500);
        sh("pkill -INT screenrecord");   // it then finishes the file
        Thread thread = recording;
        recording = null;
        try {
            if (thread != null) thread.join(30000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** Asks every 0.05 s, for at most timeoutMs. False: it never came. */
    static boolean until(long timeoutMs, BooleanSupplier condition) {
        long giveUp = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= giveUp) return false;
            pause(50);
        }
        return true;
    }

    /** Waits (at most 10 s) for an app's window, then for its animation. */
    void untilShown(String window) {
        Pattern focused = Pattern.compile("mCurrentFocus=.*" + window);
        until(10000, () -> focused.matcher(sh("dumpsys window displays")).find());
        pause(600);
    }

    String uchikadoLog() { return sh("logcat -d -s uchikado"); }

    /** Waits (at most 10 s) for the launcher to log this, then for the screen to settle. */
    void untilLogged(String text, long settleMs) {
        until(10000, () -> uchikadoLog().contains(text));
        pause(settleMs);
    }

    /** "Uninstalled" stays for a few seconds, and would be in the picture. */
    void waitToastGone() { until(4000, () -> !sh("dumpsys window windows").contains("u0 Toast}")); }

    /** Android's screenshots so far. */
    int screenshots() {
        return (int) sh("ls /sdcard/Pictures/Screenshots /sdcard/DCIM/Screenshots 2>/dev/null").lines()
                .filter(l -> l.endsWith(".png") || l.endsWith(".jpg")).count();
    }

    String focus() { return first(sh("dumpsys window displays"), Pattern.compile("mCurrentFocus")); }

    String pickerWindow() { return first(sh("dumpsys window windows"), PICKER); }

    String edgeWindows() { return grep(sh("dumpsys window windows"), EDGE_OR_PICKER); }

    int swipes() {
        int count = 0;
        for (String line : lines(uchikadoLog())) if (line.contains("swipe ")) count++;
        return count;
    }

    void clock() {
        sh("am start -W -n " + CLOCK);
        pause(600);
    }

    /**
     * Drags from x1 y1 to x2 y2, stays there for some small moves (0.115 s each: 12 of them outlast the 0.5 s and
     * 0.7 s of two page turns), takes the picture and drops.
     */
    void drag(int x1, int y1, int x2, int y2, int stay, String picture) {
        down(x1, y1);
        pause(550);
        for (int i = 1; i <= 5; i++) {
            pause(25);
            move(x1 + (x2 - x1) * i / 5, y1 + (y2 - y1) * i / 5);
        }
        for (int i = 1; i <= stay; i++) {   // a finger is never still
            pause(115);
            move(x2 - i % 2 * 4, y2);
        }
        shot(picture);
        up(x2, y2);
        pause(350);
    }

    /**
     * Taps a button of an Android dialog, found by its text among the windows on screen. Where exactly Android draws
     * it changes between versions. If it does not appear in 1.5 s, the tap goes to where it is on Android 16.
     */
    void tapSystemButton(List<String> labels, int fallbackX, int fallbackY) {
        int[] at = null;
        long giveUp = SystemClock.uptimeMillis() + 1500;
        do {
            try {
                at = findButton(labels);
            } catch (RuntimeException e) {
                // the windows changed meanwhile
            }
            if (at == null) pause(50);
        } while (at == null && SystemClock.uptimeMillis() < giveUp);
        if (at == null) tap(fallbackX, fallbackY);
        else tap(at[0], at[1]);
    }

    /** The centre of the first node whose text or content description is one of the labels, earlier labels first. */
    int[] findButton(List<String> labels) {
        List<AccessibilityWindowInfo> windows = ui.getWindows();   // topmost first
        for (String label : labels)
            for (AccessibilityWindowInfo window : windows) {
                AccessibilityNodeInfo root = window.getRoot();
                int[] at = root == null ? null : findNode(root, label, 0);
                if (at != null) return at;
            }
        return null;
    }

    static int[] findNode(AccessibilityNodeInfo node, String label, int depth) {
        CharSequence text = node.getText(), description = node.getContentDescription();
        if ((text != null && label.equalsIgnoreCase(text.toString()))
                || (description != null && label.equalsIgnoreCase(description.toString()))) {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (bounds.width() > 0 && bounds.height() > 0) return new int[] {bounds.centerX(), bounds.centerY()};
        }
        if (depth > 60) return null;
        for (int i = 0, n = node.getChildCount(); i < n; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            int[] at = child == null ? null : findNode(child, label, depth + 1);
            if (at != null) return at;
        }
        return null;
    }

    String prefs() { return sh("run-as app.uchikado cat shared_prefs/Launcher.xml"); }

    /** The home screen as the launcher saved it (it writes a moment after a change): one entry per slot, "" if empty. */
    List<String> layout() {
        pause(200);
        return slots(prefs());
    }

    List<String> slots(String prefsXml) {
        try {
            NodeList strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new ByteArrayInputStream(prefsXml.getBytes(StandardCharsets.UTF_8)))
                    .getElementsByTagName("string");
            for (int i = 0; i < strings.getLength(); i++) {
                Element string = (Element) strings.item(i);
                if (string.getAttribute("name").equals("slots"))
                    return Arrays.asList(string.getTextContent().split("\n", -1));
            }
        } catch (Exception e) {
            emit("unreadable shared_prefs/Launcher.xml: " + e);
        }
        return List.of();
    }

    static String slot(List<String> slots, int index) { return index < slots.size() ? slots.get(index) : ""; }

    /** The slots a widget covers, as "11,12,13". */
    static String cells(List<String> slots, String id) {
        List<String> at = new ArrayList<>();
        if (!id.isEmpty()) for (int i = 0; i < slots.size(); i++) if (slots.get(i).equals(id)) at.add("" + i);
        return String.join(",", at);
    }

    // ----------------------------------------------------------------------------------------------- the scenario

    // What the scenario saw, for the checks at the end.
    String innerIdle, coverIdle, beforeSwipe, afterCancel, upperPull, middlePull, lowerPull, afterHold;
    String shade, preview = "", cancelled, clockBody, menuOpen, inside, returned, picker, picked, nudged;
    String reopened, pulled, switched, heldStill, afterHoldFocus, committed, bottomPicker, wentBack, homed;
    String emptyHome, tappedWindow, unfoldedPicker, unfoldedPick, fits, widget, edgeApp;
    String shifted, moved, search, edgeDrop;
    List<String> beforeDrop, afterDrop;
    int shortSwipes;
    boolean edgeTicks, nativeTicks, serviceToggles, survivesDestruction, survivesProcessKill, noticed;
    String mediaPicker = "", mediaPaused = "", mediaOpened = "", outputsOpen = "", outputsClosed = "";
    boolean screenshotTaken;
    final StringBuffer pressed = new StringBuffer();   // what the song's session was asked to do, in order
    String pngErrors = "";

    /** Starts at the last pixel, or 54 px in after a long hold (no picture then). Returns the picker's window. */
    String pullAtHeight(int y, String picture) {
        boolean held = picture == null;
        int startX = held ? 1026 : 1079;
        down(startX, y);
        if (held) pause(800);
        moveX(y, 1040, 940, 880, 790, 680);
        pause(400);
        if (!held) shot(picture);
        String window = pickerWindow();
        moveX(y, startX);
        up(startX, y);
        pause(500);
        return window;
    }

    /** Previews Back from the left, and reverses. */
    void scrubBack(String name) {
        down(10, 1046);
        moveX(1046, 50, 120, 170, 200);
        pause(400);
        shot(name + "-near");
        moveX(1046, 300, 400, 500, 600, 700);
        pause(400);
        shot(name + "-far");
        if (name.equals("edge")) preview = grep(sh("dumpsys window"), PREVIEW);
        moveX(1046, 500, 350, 200, 110, 15);
        up(15, 1046);
        pause(700);
    }

    /** Keeps a swipe down for the blur checks. cancelPicker ends it without committing Back. */
    void pullPicker() {
        down(1070, 1046);
        moveX(1046, 1000, 840, 630);
        pause(500);
    }

    void cancelPicker() {
        cancel(630, 1046);
        pause(400);
    }

    /** The app's last tick in Android's vibration history. */
    String lastTick(String app) {
        String last = "";
        boolean recent = false;
        for (String line : lines(sh("dumpsys vibrator_manager"))) {
            if (!recent && line.contains("Recent vibrations:")) recent = true;
            if (recent && line.contains("usage: TOUCH | " + app + " ")) last = line;
            if (recent && line.contains("Aggregated vibration history:")) recent = false;
        }
        return last;
    }

    /** 23 = gesture activated, 24 = deactivated. Read after each move, allowing the emulated motor to finish. */
    boolean reversePull(int x, String app) {
        String before = lastTick(app);
        int direction = x > 540 ? -1 : 1;
        down(x, 1046);
        pause(60);
        for (int dx : new int[] {40, 42, 42}) {
            move(x + direction * dx, 1046);
            pause(210);
        }
        String at16 = lastTick(app);                       // exactly 16 dp, still unarmed
        for (int dx : new int[] {43, 44}) {
            move(x + direction * dx, 1046);
            pause(240);
        }
        String armed = lastTick(app);
        for (int dx : new int[] {170, 87}) {
            move(x + direction * dx, 1046);
            pause(240);
        }
        String stillArmed = lastTick(app);                 // one pixel short of a 32 dp reversal
        move(x + direction * 86, 1046);                    // reverse 32 dp
        pause(310);
        String disarmed = lastTick(app);
        up(x + direction * 86, 1046);
        pause(600);
        return at16.equals(before) && !armed.equals(before) && stillArmed.equals(armed)
                && armed.contains("constant=23)") && disarmed.contains("constant=24)") && focus().contains("deskclock");
    }

    void chromeWidgets() {
        hold(2040, 650);                                   // two columns left beside the clock
        pause(400);
        tap(1810, 780);
        pause(600);
        tap(645, 630);                                     // expand Chrome
        pause(600);
    }

    /**
     * Coordinates are pixels of this emulator: inside 2208x1840 (two pages of 5x7 cells, 221x225 px, from y=70; page 1
     * on the right, page 2 on the left), cover screen 1080x2092 (one page, cells 216x256 px, from y=110; the next page
     * comes in from the left).
     */
    void unfoldedScenes() {
        display = IN;
        pause(500);
        shot("unfolded-home");
        innerIdle = edgeWindows();
        record("1104x920", "unfolded");
        drag(1214, 408, 110, 408, 1, "drag");              // Maps, page 1 (right) -> page 2 (left)
        swipe(1104, 1500, 1104, 700, 150);                 // swipe up: search
        pause(700);
        shot("unfolded-search");
        typing("co");
        pause(500);
        shot("unfolded-search-typing");
        hold(123, 368);                                    // hold Contacts
        pause(400);
        shot("hold-in-search");
        tap(162, 724);                                     // Add to home
        pause(500);
        key(KeyEvent.KEYCODE_BACK);                        // keyboard down: back home
        pause(800);
        hold(773, 183);                                    // hold Phone
        pause(400);
        shot("hold-on-home");
        key(KeyEvent.KEYCODE_BACK);
        pause(400);
        swipe(1104, 1500, 1104, 700, 150);
        pause(700);
        typing("dem");
        pause(400);
        hold(123, 368);
        pause(400);
        shot("hold-uninstall");
        tap(123, 724);                                     // Uninstall
        untilShown("Uninstall");
        shot("uninstall-dialog");
        tapSystemButton(List.of("OK", "Uninstall"), 1467, 1143);   // confirm
        pause(1500);
        stopRecord();
    }

    void foldedScenes() {
        host("fold");
        untilLogged("page(s), folded", 1000);
        key(KeyEvent.KEYCODE_WAKEUP);
        waitToastGone();
        display = CO;
        shot("folded-home");
        coverIdle = edgeWindows();
        record("540x1046", "folded");
        int before = swipes();
        swipe(540, 1000, 540, 1100, 150);                  // short swipes: nothing
        swipe(540, 1100, 540, 1000, 150);
        pause(500);
        shortSwipes = swipes() - before;
        swipe(540, 700, 540, 1500, 150);                   // swipe down: notifications
        pause(1000);
        shot("folded-notifications");
        shade = focus();
        sh("cmd statusbar collapse");
        pause(800);
        swipe(150, 1200, 900, 1200, 150);                  // next page, from the left
        pause(800);
        swipe(900, 1200, 150, 1200, 150);                  // and back
        pause(800);
        swipe(540, 1600, 540, 800, 150);                   // search
        pause(700);
        swipe(540, 1000, 540, 450, 300);                   // scroll the apps down
        pause(800);
        swipe(540, 450, 540, 1000, 300);                   // and up
        pause(800);
        typing("set");
        pause(500);
        shot("folded-search");
        tap(995, 1910);                                    // tap Go on the keyboard
        untilShown("settings.Settings");
        key(KeyEvent.KEYCODE_HOME);
        pause(700);
        drag(324, 494, 20, 494, 12, "folded-drag");        // hold Photos at the left edge: pages turn, a new one appears
        stopRecord();
    }

    /**
     * The handle covers the last 22 dp (x 1022-1079) for the full height. Android handles Back on the left.
     * Slid in at y 1046, the picker keeps a row free there, 931-1161. Above it, at the edge, a column of recent apps
     * not on the home screen. The newest, Files, is at 985,857. Both groups use 147 px cells. Below the row, Calendar
     * is at 544,1235, even as its preview floats. In the row, Back past 42 px (16 dp), Home left of 481.
     */
    void edgeScenes() {
        for (String app : List.of("com.google.android.calendar/com.android.calendar.AllInOneActivity",
                "com.google.android.documentsui/com.android.documentsui.LauncherActivity", CLOCK))
            sh("am start -W -n " + app);
        untilShown("deskclock");                           // started last: in front, with Files and Calendar recent
        upperPull = pullAtHeight(314, "edge-top-rim");
        middlePull = pullAtHeight(1046, null);
        lowerPull = pullAtHeight(1778, "edge-bottom-rim");
        afterHold = pickerWindow();
        record("540x1046", "edge");
        // Preview Back from the left, across apps and between two screens inside Clock.
        scrubBack("edge");
        cancelled = focus();
        tap(1034, 720);                                    // no picker on Clock's background
        pause(450);
        clockBody = focus();
        tap(1034, 185);                                    // Clock's menu button is underneath the handle
        pause(450);
        menuOpen = focus();
        tap(690, 462);
        untilShown("deskclock.settings.SettingsActivity");
        scrubBack("edge-settings");
        inside = focus();
        shot("edge-settings-restored");
        swipe(10, 1046, 630, 1056, 200);
        untilShown("deskclock.DeskClock");
        returned = focus();
        down(1070, 1046);
        movePath(1060, 995, 1060, 890, 1060, 857);
        pause(400);
        shot("edge-recent");                               // straight up the strip, even in the right margin
        movePath(1040, 950, 1040, 1100, 990, 1210, 985, 1235, 840, 1240, 730, 1300, 691, 1382);
        pause(400);
        shot("edge-lower");                                // Settings floats over the faded grid
        movePath(540, 1382, 397, 1235, 544, 1235);
        pause(400);
        shot("edge-picker");
        picker = first(sh("dumpsys window windows"), Pattern.compile("uchikado picker"));
        up(544, 1235);
        untilShown("calendar");
        picked = focus();
        down(1070, 1046);                                  // just under Android's threshold
        moveX(1046, 1045, 1035, 1030);
        pause(300);
        shot("edge-peek");
        up(1030, 1046);
        pause(800);
        nudged = focus();
        // Switch live window blur off and on while the picker is open over another app.
        sh("settings put global disable_window_blurs 1");
        pause(500);
        pullPicker();
        shot("edge-tint");
        sh("settings delete global disable_window_blurs");
        pause(600);
        shot("edge-enabled");
        sh("settings put global disable_window_blurs 1");
        pause(600);
        shot("edge-disabled");
        cancelPicker();
        pullPicker();
        shot("edge-reopen");
        reopened = pickerWindow();
        cancelPicker();
        sh("settings delete global disable_window_blurs");
        pause(500);
        down(1070, 948);                                   // start higher and drift down within the Back row
        movePath(1040, 948, 980, 948, 900, 960, 820, 990, 740, 1020, 736, 1046);
        pause(300);
        shot("edge-pull");
        up(736, 1046);                                     // let go: back to Clock
        untilShown("deskclock");
        pulled = focus();
        down(1060, 1046);
        movePath(985, 990, 985, 925, 985, 857);
        up(985, 857);                                      // release on Files
        untilShown("documentsui");
        switched = focus();
        clock();                                           // Clock again
        hold(1060, 1046);
        pause(400);
        heldStill = pickerWindow();
        afterHoldFocus = focus();
        // Compare the picker's ticks with SystemUI on the same screen.
        edgeTicks = reversePull(1070, "app.uchikado");
        nativeTicks = reversePull(10, "com.android.systemui");
        swipe(10, 1046, 550, 1046, 300);
        pause(1200);
        committed = focus();
        clock();
        down(1079, 1940);                                  // Back near the bottom of the right edge
        moveX(1945, 1040, 980, 900, 820, 760);
        pause(300);
        shot("edge-back");
        bottomPicker = pickerWindow();
        up(760, 1945);
        pause(1200);
        wentBack = focus();
        clock();
        down(1070, 1046);                                  // straight in, further: the house
        moveX(1046, 1004, 980, 900, 800, 700, 600, 500, 420, 416);
        pause(300);
        shot("edge-home");
        up(416, 1046);                                     // let go: home
        untilShown("uchikado.Launcher");
        homed = focus();
        stopRecord();
        key(KeyEvent.KEYCODE_HOME);                        // back home: the launcher follows the hinge while in front
        pause(700);
        // With window blur unavailable, only the launcher's own views can blur.
        sh("settings put global disable_window_blurs 1");
        pause(500);
        shot("edge-home-sharp");
        tap(1060, 1046);
        pause(500);
        emptyHome = focus();
        tappedWindow = pickerWindow();
        pullPicker();
        shot("edge-home-blur");
        cancelPicker();
        shot("edge-home-clear");
        afterCancel = edgeWindows();
        sh("settings delete global disable_window_blurs");
        // Android can cancel touches when the display switches. A fresh swipe uses the new coordinates.
        host("unfold");
        pause(1500);
        display = IN;
        down(2160, 644);
        beforeSwipe = edgeWindows();
        moveX(644, 2070, 1900, 1710);
        pause(500);
        shot("edge-unfolded");
        unfoldedPicker = pickerWindow();
        movePath(1966, 833);
        up(1966, 833);
        untilShown("deskclock.DeskClock");
        unfoldedPick = focus();
        key(KeyEvent.KEYCODE_HOME);
        untilShown("uchikado.Launcher");
        host("hinge 90");
        untilLogged("fold: half open", 600);
        shot("half-open-home");
    }

    void widgetScenes() {
        hold(1230, 650);
        pause(400);
        tap(1300, 780);                                    // Add widget
        pause(700);
        tap(660, 340);
        pause(600);
        typing("clock");
        pause(400);
        key(KeyEvent.KEYCODE_BACK);
        pause(700);
        shot("widget-picker");
        tap(690, 635);                                     // Analog
        untilShown("AllowBindAppWidgetActivity");
        tapSystemButton(List.of("Create", "Allow"), 1705, 1190);
        untilShown("AnalogAppWidgetConfigActivity");
        tap(380, 940);                                     // first clock face
        untilShown("uchikado.Launcher");
        shot("widget");
        chromeWidgets();
        tap(690, 945);                                     // Chrome search (3×1) needs a different row
        untilShown("AllowBindAppWidgetActivity");
        tapSystemButton(List.of("Create", "Allow"), 1705, 1190);
        untilShown("uchikado.Launcher");
        shot("widget-fit");
        chromeWidgets();
        tap(690, 790);                                     // Dino (2×2) fits beside the clock
        untilShown("AllowBindAppWidgetActivity");
        fits = focus();
        key(KeyEvent.KEYCODE_BACK);                        // cancel
        pause(600);
        String clockId = slot(layout(), 10);
        drag(1435, 750, 1656, 750, 1, "widget-shift");     // one column right, overlapping the old position
        shifted = cells(layout(), clockId);
        beforeDrop = layout();
        drag(1656, 750, 1656, 980, 1, "widget-blocked");   // bottom row would cover Chrome search
        afterDrop = layout();
        drag(1656, 750, 552, 750, 1, "widget-drag");       // across the hinge to page 2
        List<String> slots = layout();
        moved = cells(slots, clockId);
        String below = slot(slots, 22);
        search = below.startsWith("widget:") && below.equals(slot(slots, 23)) && below.equals(slot(slots, 24))
                ? below : "";
        drag(2174, 1083, 1732, 1308, 1, "widget-edge");    // long press at the rim belongs to Chrome search
        slots = layout();
        edgeDrop = (slot(slots, 22) + slot(slots, 23) + slot(slots, 24)).isEmpty()
                && slot(slots, 25).equals(slot(slots, 26)) && slot(slots, 25).equals(slot(slots, 27))
                ? slot(slots, 25) : "";
        tap(552, 750);
        untilShown("deskclock.DeskClock");
        widget = focus();
        key(KeyEvent.KEYCODE_HOME);
        untilShown("uchikado.Launcher");
        tap(2174, 180);                                    // Gmail in the upper right cell
        untilShown("com.google.android.gm");
        edgeApp = focus();
    }

    /** The song's state, as a music app reports it: it can pause or play, and skip either way. */
    static PlaybackState songState(int state) {
        return new PlaybackState.Builder().setState(state, 42_000, state == PlaybackState.STATE_PLAYING ? 1 : 0)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .build();
    }

    /** The song's cover: a sunset over the sea, as an album might have. */
    static Bitmap cover() {
        Bitmap b = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888);   // not square: the picker cuts it
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, 240, 0xFF2B2E83, 0xFFF59E6B, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 512, 240, p);
        p.setShader(null);
        p.setColor(0xFFFFD27A);
        c.drawCircle(256, 240, 70, p);
        p.setShader(new LinearGradient(0, 240, 0, 384, 0xFF1F4F8F, 0xFF0B1E3A, Shader.TileMode.CLAMP));
        c.drawRect(0, 240, 512, 384, p);
        return b;
    }

    /** A song plays: a media session of the runner's own. Edge swipes over Clock pause it and skip to the next. */
    void mediaScenes() {
        NotificationManager notifications = getContext().getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("song", "Song", NotificationManager.IMPORTANCE_LOW));
        MediaSession song = new MediaSession(getContext(), "demo song");
        try {
            song.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() {
                    pressed.append("play ");
                    song.setPlaybackState(songState(PlaybackState.STATE_PLAYING));
                }
                @Override public void onPause() {
                    pressed.append("pause ");
                    song.setPlaybackState(songState(PlaybackState.STATE_PAUSED));
                }
                @Override public void onSkipToNext() { pressed.append("next "); }
                @Override public void onSkipToPrevious() { pressed.append("previous "); }
            }, new Handler(Looper.getMainLooper()));
            song.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Gymnopédie No. 1")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Erik Satie")
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover()).build());
            song.setPlaybackState(songState(PlaybackState.STATE_PLAYING));
            // The player's own screen: Files stands in for it (Calendar would ask to sign in first)
            Intent player = new Intent().setClassName("com.google.android.documentsui",
                    "com.android.documentsui.LauncherActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            song.setSessionActivity(PendingIntent.getActivity(getContext(), 0, player, PendingIntent.FLAG_IMMUTABLE));
            song.setActive(true);
            notifications.notify(1, new Notification.Builder(getContext(), "song")
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setStyle(new Notification.MediaStyle().setMediaSession(song.getSessionToken())).build());
            clock();
            down(2190, 900);                               // in from the edge, left of the cards
            movePath(2150, 900, 2050, 885, 1900, 800, 1560, 712);
            pause(400);
            shot("edge-media");
            mediaPicker = pickerWindow();
            movePath(1820, 712, 1673, 712);                // over next to play/pause
            pause(400);
            shot("edge-media-press");
            up(1673, 712);
            until(3000, () -> pressed.indexOf("pause") >= 0);
            pause(400);
            down(2190, 900);                               // again, now paused
            movePath(2150, 900, 2050, 885, 1900, 800, 1560, 712);
            pause(400);
            shot("edge-media-paused");
            mediaPaused = pickerWindow();
            movePath(1820, 712);                           // to next
            pause(300);
            up(1820, 712);
            until(3000, () -> pressed.indexOf("next") >= 0);
            pause(400);
            down(2190, 900);                               // again, to the cover: the player
            movePath(2150, 900, 2050, 885, 1900, 800, 1560, 712, 1746, 580);
            pause(400);
            shot("edge-media-open");
            up(1746, 580);
            untilShown("documentsui");
            mediaOpened = focus();
            down(2190, 900);                               // over the player: its output, on the card beside
            movePath(2150, 900, 2050, 885, 1900, 800, 1966, 565);
            pause(400);
            shot("edge-output");
            up(1966, 565);
            untilLogged("edge: outputs for app.uchikado.demo", 600);
            shot("edge-outputs");
            outputsOpen = focus();
            tap(300, 1500);                                // beside the panel: closed
            pause(600);
            outputsClosed = focus();
            int before = screenshots();
            down(2190, 900);                               // a screenshot of the player, below the output card
            movePath(2150, 900, 2050, 885, 1900, 800, 1966, 712);
            pause(400);
            shot("edge-screenshot");
            up(1966, 712);
            screenshotTaken = until(5000, () -> screenshots() > before);
            pause(500);                                    // written out
            sh("cp \"$(ls -t /sdcard/Pictures/Screenshots/* /sdcard/DCIM/Screenshots/* 2>/dev/null | head -1)\" "
                    + STAGE + "/android-screenshot.png");   // what Android saved, for the page
            until(10000, () -> !sh("dumpsys window windows").contains("creenshot"));   // its preview gone
            down(2190, 900);
            movePath(2150, 900, 2050, 885, 1900, 800, 1560, 712);
            pause(400);
            notifications.cancel(1);                        // keep the paused session alive
            untilLogged("edge: media notification removed", 200);
            cancel(1560, 712);
        } finally {
            notifications.cancel(1);
            song.release();
        }
    }

    /** A swipe in from the right edge over Clock, ended without Back or a switch. Returns the picker's window. */
    String pullOverClock() {
        down(2160, 644);
        moveX(644, 2070, 1900, 1710);
        pause(500);
        String window = pickerWindow();
        moveX(644, 2160);
        cancel(2160, 644);
        pause(400);
        return window;
    }

    /** After every picture, video and log line of the page: what happens when Android takes parts away. */
    void resilienceScenes() {
        host("hinge 180");                                 // flat again: the right edge as in edge-unfolded
        pause(1000);
        clock();
        boolean shown = edgeWindows().contains("uchikado edge"), removed = false, restored = false;
        try {
            sh("settings delete secure enabled_accessibility_services");
            removed = until(3000, () -> edgeWindows().isEmpty());
        } finally {
            enableBack();
        }
        restored = until(3000, () -> edgeWindows().contains("uchikado edge"));
        if (!shown || !removed || !restored)
            emit("edge window over Clock: at first " + shown + ", gone with the service off " + removed
                    + ", back with it on " + restored);
        serviceToggles = shown && removed && restored;

        try {   // Android destroys every activity as soon as it is left: the launcher too
            sh("settings put global always_finish_activities 1");
            sh("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
            untilShown("uchikado.Launcher");
            sh("am start -W -n " + CLOCK);
            untilShown("deskclock");
            pause(500);
            survivesDestruction = pullOverClock().contains("uchikado picker");
            if (!survivesDestruction) emit("no picker over Clock after the launcher was destroyed");
        } finally {
            sh("settings put global always_finish_activities 0\nsettings delete global always_finish_activities");
        }

        // Kill the whole app.uchikado process while Clock is in front (as lmkd does under memory pressure):
        // Android spawns a new PID for Back alone without starting Launcher, and Edge.fromDisk rebuilds the handle.
        clock();
        String oldPid = sh("pidof app.uchikado").trim();
        if (!oldPid.isEmpty()) sh("run-as app.uchikado kill -9 " + oldPid);
        boolean freshProcess = until(8000, () -> {
            String pid = sh("pidof app.uchikado").trim();
            return !pid.isEmpty() && !pid.equals(oldPid) && edgeWindows().contains("uchikado edge")
                    && sh("dumpsys input").contains("uchikado edge");
        });
        if (freshProcess) {
            pause(150);
            survivesProcessKill = pullOverClock().contains("uchikado picker");
        }
        if (!survivesProcessKill)
            emit("after kill -9 (" + oldPid + " -> " + sh("pidof app.uchikado").trim() + "): freshProcess="
                    + freshProcess + ", no picker over Clock");

        // Force stop, as in Settings, turns the service off for good. Home says so, and leads to where it is turned on.
        clock();
        boolean told, opened, quiet;
        try {
            sh("am force-stop app.uchikado");
            sh("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
            untilShown("uchikado.Launcher");
            told = until(3000, () -> findButton(NOTICE) != null);
            int[] at = told ? findButton(NOTICE) : null;
            if (at != null) tap(at[0], at[1]);
            opened = at != null && until(5000, () -> focus().contains("AccessibilitySettings"));
        } finally {
            enableBack();
        }
        sh("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
        untilShown("uchikado.Launcher");
        quiet = until(3000, () -> findButton(NOTICE) == null);
        noticed = told && opened && quiet;
        if (!noticed)
            emit("after a force stop: notice on Home " + told + ", it opened Accessibility " + opened
                    + ", gone with the service on " + quiet);
    }

    // ------------------------------------------------------------------------------------------ checks and the page

    final StringBuilder checksHtml = new StringBuilder();
    boolean failed;

    void check(String name, BooleanSupplier passes) {
        boolean ok;
        try {
            ok = passes.getAsBoolean();
        } catch (RuntimeException e) {
            emit(name + ": " + e);
            ok = false;
        }
        String result = (ok ? "✓ " : "✗ ") + name;
        checksHtml.append(ok ? "<li>" : "<li class=bad>").append(html(result)).append("</li>");
        failed |= !ok;
        emit(result);
    }

    /** One of EdgePixels' looks at the halved screenshots, still in memory. What it saw instead goes to the host. */
    boolean edgeCheck(String name) {
        try {
            EdgePixels.run(picture -> {
                EdgePixels.Pixels pixels = edgeImages.get(picture);
                if (pixels == null)
                    throw new UncheckedIOException(new IOException("Missing screenshot edge-" + picture + ".png"));
                return pixels;
            }, name);
            return true;
        } catch (AssertionError | RuntimeException e) {
            emit("edge check " + (e instanceof AssertionError ? e.getMessage() : name + ": " + e));
            return false;
        }
    }

    static String html(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String fig(String picture, String title, String caption) {
        return "<figure><img src=" + picture + ".png alt=\"" + html(caption) + "\"><figcaption><b>" + html(title)
                + "</b> " + html(caption) + "</figcaption></figure>";
    }

    static boolean has(String text, String part) { return text != null && text.contains(part); }

    /** The file is the shell's: asked about as the shell. */
    boolean video(String name) {
        try {
            return Long.parseLong(sh("stat -c %s " + STAGE + "/" + name + ".mp4").trim()) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    void runChecks(String log, String crash) {
        List<String> logLines = lines(log);
        check("No crash", crash::isEmpty);
        if (!crash.isEmpty()) emit(crash);
        check("Back requests gesture dispatch only and receives no accessibility events", () ->
                sh("cmd package query-services --components -a android.accessibilityservice.AccessibilityService"
                        + " -p app.uchikado").trim().equals("app.uchikado/.Back")
                && found(sh("dumpsys accessibility"), "label=Uchikado,.*capabilities=32, eventTypes=,"));
        check("Open: two pages side by side", () -> log.contains("2 page(s), open"));
        check("Folded: one page on the cover screen", () -> log.contains("1 page(s), folded"));
        check("Home has no edge window at rest, on touch-down or after cancellation", () ->
                (innerIdle + coverIdle + beforeSwipe + afterCancel).isEmpty());
        check("Swipes from the rightmost pixel open the picker near the top and bottom", () ->
                !upperPull.isEmpty() && !lowerPull.isEmpty() && edgeCheck("rim"));
        check("A pull starting 54 px in after a long hold opens the picker and releasing closes it", () ->
                !middlePull.isEmpty() && afterHold.isEmpty());
        check("Half open detected", () -> log.contains("fold: half open"));
        check("Short swipes up and down do nothing", () -> shortSwipes == 0);
        check("Swipe down opened the notifications", () -> has(shade, "NotificationShade"));
        String prefs = prefs();
        check("Add to home put Contacts on the home screen", () -> prefs.contains("contacts"));
        check("Uninstall removed Demo App", () -> !sh("pm list packages").contains("com.example.demo"));
        check("Go opened Settings", () ->
                found(sh("logcat -d"), "START u0.*cmp=com\\.android\\.settings/\\.Settings"));
        check("The clock moves one column while reusing four of its own cells", () ->
                "11,12,13,16,17,18".equals(shifted));
        check("Dropping the clock over Chrome search leaves both widgets in place", () ->
                !beforeDrop.isEmpty() && beforeDrop.equals(afterDrop));
        check("The same six clock cells move to the other page and tapping the widget opens Clock", () ->
                "46,47,48,51,52,53".equals(moved) && has(widget, "deskclock.DeskClock"));
        check("With only two columns beside the clock, Chrome search lands in the nearest three cells below it", () ->
                !search.isEmpty());
        check("Holding and dragging at the right edge moves Chrome search", () ->
                !search.isEmpty() && search.equals(edgeDrop));
        check("Cancelling leaves no pending widget", () ->
                has(fits, "AllowBindAppWidgetActivity") && !prefs.contains("pendingWidget"));
        check("Swiping from the left edge previews the previous activity with swipe progress and cancels on reversal",
                () -> preview.contains("BackNavigationController") && !preview.contains("uchikado picker")
                        && has(cancelled, "deskclock") && edgeCheck("native"));
        check("Taps on Home and Clock leave the picker closed", () ->
                tappedWindow.isEmpty() && has(emptyHome, "uchikado.Launcher") && has(clockBody, "deskclock.DeskClock"));
        check("Holding still and releasing leaves the picker closed", () ->
                heldStill.isEmpty() && has(afterHoldFocus, "deskclock.DeskClock"));
        check("Tapping a Home icon at the right edge opens its app", () -> has(edgeApp, "com.google.android.gm"));
        check("Tapping the right edge in Clock opens its menu", () ->
                has(menuOpen, "PopupWindow") && has(inside, "deskclock.settings.SettingsActivity"));
        check("Inside Clock, Settings follows the swipe, reverses and returns to Clock on release", () ->
                has(inside, "deskclock.settings.SettingsActivity") && has(returned, "deskclock.DeskClock")
                        && edgeCheck("activity"));
        check("Releasing a swipe from the left edge leaves Clock", () ->
                has(committed, "Window") && !found(committed, "deskclock|uchikado picker"));
        check("Sliding up from the rim opens recent apps", () ->
                !picker.isEmpty() && logLines.stream().anyMatch(l -> found(l, "edge: [1-9]")));
        check("Hovered icons lift out of their cells and return when the selection changes", () -> edgeCheck("hover"));
        check("Edge swipe: letting go on a home screen app switches to it", () -> found(picked, "calendar|gms"));
        check("Edge swipe: a very short pull straight in does nothing", () -> found(nudged, "calendar|gms"));
        check("Pulling blurs both sides of Calendar", () -> edgeCheck("pull"));
        check("Without system blur, Home icons blur and return to focus on dismissal", () -> edgeCheck("home"));
        check("The open picker responds when system blur turns on and off", () -> edgeCheck("change"));
        check("Reopening the picker preserves the tint over Calendar", () ->
                has(reopened, "uchikado picker") && edgeCheck("reopen"));
        check("Back and Home stay at the right edge at the original swipe height", () -> edgeCheck("anchor"));
        check("Edge and Android both tick after 16 dp and cancel on a 32 dp reversal", () -> edgeTicks && nativeTicks);
        check("Edge swipe: a pull straight in is back", () ->
                logLines.contains("edge: back") && has(pulled, "deskclock"));
        check("Edge swipe: a long pull straight in is home", () ->
                logLines.contains("edge: home") && has(homed, "uchikado.Launcher"));
        check("Sliding up and releasing on a recent app switches to it", () -> has(switched, "documentsui"));
        check("Edge swipe: removing the notification hides the paused song in the open picker",
                () -> logLines.contains("edge: media notification removed"));
        check("Edge swipe: the media card shows the cover, pauses the song, skips to the next and opens the player",
                () ->
                has(mediaPicker, "uchikado picker") && has(mediaPaused, "uchikado picker")
                        && pressed.toString().equals("pause next ")
                        && logLines.stream().anyMatch(l -> l.endsWith("media playing in app.uchikado.demo with its cover"))
                        && logLines.contains("edge: media pause in app.uchikado.demo")
                        && logLines.stream().anyMatch(l -> l.endsWith("media paused in app.uchikado.demo with its cover"))
                        && logLines.contains("edge: media next in app.uchikado.demo")
                        && logLines.contains("edge: media open in app.uchikado.demo") && has(mediaOpened, "documentsui"));
        check("Edge swipe: the output card opens Uchikado's output panel over the player, and a tap beside closes it",
                () -> logLines.stream().anyMatch(l -> l.startsWith("edge: outputs for app.uchikado.demo: ")
                        && l.contains(" (on)")) && has(outputsOpen, "uchikado outputs")
                        && has(outputsClosed, "documentsui"));
        check("Edge swipe: the screenshot card takes Android's screenshot of the app",
                () -> screenshotTaken && logLines.contains("edge: screenshot"));
        check("Edge swipe: Back works near the bottom of the screen", () ->
                !bottomPicker.isEmpty() && !found(wentBack, "deskclock|uchikado picker"));
        check("After unfolding, Clock appears and opens at its new position", () ->
                has(unfoldedPicker, "uchikado picker") && has(unfoldedPick, "deskclock.DeskClock")
                        && edgeCheck("unfold"));
        check("All screenshots written", () -> pngErrors.isEmpty());
        check("All three videos recorded", () -> video("unfolded") && video("folded") && video("edge"));
        check("Disabling the Back service removes the edge window over apps, and re-enabling restores it", () ->
                serviceToggles);
        check("Edge swipes survive background Launcher destruction (always_finish_activities)", () ->
                survivesDestruction);
        check("Edge swipes recover after background process death without opening Home", () ->
                survivesProcessKill);
        check("After a force stop Home says that the service is off, and a tap opens Accessibility settings", () ->
                noticed);
    }

    String page(String log, String crash) {
        String video = " controls muted autoplay loop playsinline></video><figcaption>";
        return """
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
                """
                + "<p>The launcher on an Android 16 Pixel Fold emulator, recorded by <code>./demo.sh</code> in "
                + elapsedSeconds() + " s.</p>\n"
                + "<ul>" + checksHtml + "</ul>\n"
                + "<div class=\"row hero\">" + fig("unfolded-home", "Unfolded:", "two adjacent pages side by side.")
                + fig("folded-home", "Folded:", "one page on the cover screen.") + "</div>\n"
                + "<h2>Videos</h2>\n<div class=\"row videos\">\n"
                + "<figure><video src=\"unfolded.mp4\"" + video + "<b>Unfolded:</b> drag an app to the other page,"
                + " swipe up and type, hold an app and add it to home, dismiss the keyboard, hold a home icon,"
                + " uninstall an app.</figcaption></figure>\n"
                + "<figure><video src=\"folded.mp4\"" + video + "<b>Folded:</b> short swipes do nothing, swipe down"
                + " for the notifications, change page, search, scroll, type, Go opens Settings, hold an app at the"
                + " edge to make a new page.</figcaption></figure>\n</div>\n"
                + "<h2>Search</h2>\n<div class=\"row\">"
                + fig("unfolded-search", "Swipe up:", "the keyboard opens on all apps.")
                + fig("unfolded-search-typing", "Type:", "results narrow as you type.")
                + fig("folded-search", "Folded:", "the same on the cover screen.")
                + fig("folded-notifications", "Swipe down:", "the notifications.") + "</div>\n"
                + "<h2>Hold an app</h2>\n<div class=\"row\">"
                + fig("hold-in-search", "In search:", "app actions and add to home.")
                + fig("hold-on-home", "On home:", "app actions and remove from home.")
                + fig("hold-uninstall", "Installed app:", "uninstall too.")
                + fig("uninstall-dialog", "Uninstall:", "Android's own dialog.") + "</div>\n"
                + "<h2>Home layout</h2>\n<div class=\"row\">"
                + fig("drag", "Drag:", "the target cell lights up; while dragging there is a page more.")
                + fig("folded-drag", "At the edge:", "the pages turn and a new one appears.")
                + fig("half-open-home", "Half open:", "still two pages, like a book.") + "</div>\n"
                + "<h2>Widgets</h2>\n<div class=\"row\">"
                + fig("widget-picker", "Search", "Find an app or widget and check its size.")
                + fig("widget", "Add", "Hold an empty spot to add a widget.")
                + fig("widget-fit", "Available space", "Chrome search is too wide beside the clock, so it goes below it.")
                + "</div>\n<div class=\"row\">"
                + fig("widget-shift", "Move", "Hold a widget and drag it to a new spot.")
                + fig("widget-blocked", "Occupied", "A red outline means the widget will return to its original spot.")
                + fig("widget-drag", "Change pages", "Move across the hinge or hold at the screen edge to turn the page.")
                + "</div>\n<h2>Edge swipes</h2>\n"
                + "<p>Only a swipe opens the picker. Taps go to the app underneath. Swipe in for the picker’s Back and"
                + " Home controls. Slide up or down to switch apps. Swipe from the left for Android’s live preview.</p>\n"
                + "<div class=\"row four\">\n"
                + "<figure><video src=\"edge.mp4\"" + video + "<b>Edge swipes</b> Scrub Android’s Back animation,"
                + " switch apps and see how the picker responds to system blur.</figcaption></figure>\n"
                + fig("edge-near", "Left edge", "Android starts revealing the previous activity.")
                + fig("edge-far", "Keep pulling", "Clock moves with the swipe. Reverse to cancel.") + "\n"
                + fig("edge-settings-near", "Inside Clock", "Begin swiping back from Settings.")
                + fig("edge-settings-far", "Pull farther", "The clock shows through on the left.")
                + fig("edge-settings-restored", "Reverse", "Settings returns to full size.") + "\n"
                + fig("edge-top-rim", "Upper right", "Pull left from the bezel to see Home apps below.")
                + fig("edge-bottom-rim", "Lower right", "Pull left from the bezel to see recent apps above.") + "\n"
                + fig("edge-enabled", "System blur", "The whole backdrop blurs.")
                + fig("edge-tint", "System blur off", "The picker dims other apps.")
                + fig("edge-home-blur", "At Home", "Launcher icons can still blur when system blur is off.") + "\n"
                + fig("edge-recent", "Slide up", "Files lifts clear of the thumb.")
                + fig("edge-lower", "Slide down", "Settings floats over the faded icons.")
                + fig("edge-picker", "Return to Calendar", "Release on its original spot.")
                + fig("edge-peek", "Short pull", "The picker starts to appear.")
                + fig("edge-pull", "Pull inward", "The arrow stays at the starting height. Release for Back.")
                + fig("edge-home", "Pull farther", "Release for Home.")
                + fig("edge-back", "Near the bottom", "Pull left for Back.")
                + fig("edge-media", "Media", "What plays, on its cover beside the recent apps.")
                + fig("edge-media-press", "Pause", "The button lifts clear of the thumb.")
                + fig("edge-media-paused", "Paused", "Released on pause. Next skips to the next song.")
                + fig("edge-media-open", "The player", "Release on the cover to open the app.")
                + fig("edge-output", "Output", "The card beside it: where the phone plays its media.")
                + fig("edge-outputs", "Outputs", "Where the phone plays its media. Tap one to switch.")
                + fig("edge-screenshot", "Screenshot", "Release on it for a screenshot, without the picker.")
                + fig("android-screenshot", "Saved", "Android's screenshot: the app alone.")
                + "</div>\n"
                + "<pre>" + html(log) + "</pre>\n"
                + (crash.isEmpty() ? "" : "<h2>Crash</h2><pre>" + html(crash) + "</pre>") + "\n"
                + "</main></body></html>\n";
    }

    // -------------------------------------------------------------------------------------------------- the whole

    boolean demo() throws IOException, InterruptedException {
        outDir = new File(getContext().getCacheDir(), "demo");
        try {   // a test may say: don't wait for window animations before a touch. `input` does not either
            injectNoWait = UiAutomation.class.getMethod("injectInputEvent", InputEvent.class, boolean.class,
                    boolean.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            injectNoWait = null;
        }
        AccessibilityServiceInfo info = ui.getServiceInfo();   // dialogs are read from the windows on screen
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            ui.setServiceInfo(info);
        }
        setup();
        boolean wroteHtml = false;
        try {
            unfoldedScenes();
            foldedScenes();
            edgeScenes();
            widgetScenes();
            mediaScenes();
            Pattern shown = Pattern.compile("fold:|screen |swipe |notifications:|edge:");
            List<String> kept = new ArrayList<>();
            for (String line : lines(uchikadoLog()))
                if (shown.matcher(line).find()) kept.add(line.replaceFirst(".*uchikado: ", ""));
            String log = String.join("\n", kept);
            resilienceScenes();

            pngPool.shutdown();   // every screenshot written, and the edge ones in memory
            if (!pngPool.awaitTermination(60, TimeUnit.SECONDS)) {
                pngFailures.add("not all written in 60 s");
                pngPool.shutdownNow();
                pngPool.awaitTermination(5, TimeUnit.SECONDS);
            }
            if (!pngFailures.isEmpty()) {
                pngErrors = String.join("; ", pngFailures);
                emit("screenshot conversion: " + pngErrors);
            }
            List<String> crashLines = lines(sh("logcat -d -b crash"));
            String crash = String.join("\n", crashLines.subList(0, Math.min(40, crashLines.size()))).trim();
            runChecks(log, crash);
            try (FileOutputStream file = new FileOutputStream(new File(outDir, "index.html"))) {
                file.write(page(log, crash).getBytes(StandardCharsets.UTF_8));
            }
            wroteHtml = true;
        } finally {
            pngPool.shutdownNow();
            pngPool.awaitTermination(5, TimeUnit.SECONDS);
            // To the shell's folder, next to the videos: even on an early error, whatever was captured reaches demo/
            String copy = shErrors("run-as app.uchikado.demo tar -cf - -C " + quote(outDir.getPath())
                    + " . | tar -xf - -C " + STAGE + " && chmod 644 " + STAGE + "/* 2>/dev/null || true");
            if (wroteHtml && !sh("test -s " + STAGE + "/index.html && echo ok").trim().equals("ok")) {
                emit("DEMO_ERROR: could not copy " + outDir + " to " + STAGE + " (is the runner debuggable?): "
                        + copy.trim());
                failed = true;
            }
        }
        emit("done on the emulator after " + elapsedSeconds() + " s: " + STAGE);
        return !failed;
    }
}
