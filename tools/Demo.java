import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Runs the launcher on an Android 16 Pixel Fold emulator and records it: demo/index.html with screenshots, videos and
 * checks. Every run starts from the same saved emulator state, so it produces the same pictures. Started by demo.sh,
 * from the project folder, after build.sh made build/uchikado.apk:
 *   java -Djava.awt.headless=true -cp .tools/apksig.jar:build/classes:build/tools Demo
 */
public final class Demo {
    static final long START = Long.getLong("demo.start", System.currentTimeMillis() / 1000);   // demo.sh's own start
    static final PrintStream OUT_STREAM = new PrintStream(new FileOutputStream(FileDescriptor.out), true,
            StandardCharsets.UTF_8);
    static final File DEV_NULL = new File("/dev/null");
    static final Path ROOT = Path.of("").toAbsolutePath();
    static final Path T = ROOT.resolve(".tools"), E = T.resolve("emu"), OUT = ROOT.resolve("demo");
    static final String REPO = "https://dl.google.com/android/repository";
    static final String DEVICE = "emulator-5580";
    static final String BACK = "app.uchikado/app.uchikado.Back";
    static final String CLOCK = "com.google.android.deskclock/com.android.deskclock.DeskClock";
    static final String IN = "4619827259835644672", CO = "4619827551948147201";   // display ids: inside, cover screen
    static final Map<String, String> ENV = new LinkedHashMap<>();
    static final int MUST = 1, QUIET = 2;   // run(): fail on a non-zero exit; drop stderr

    static final Pattern PICKER = Pattern.compile("Window #.*uchikado picker");
    static final Pattern EDGE_OR_PICKER = Pattern.compile("Window #.*uchikado (edge|picker)\\}");
    static final Pattern PREVIEW = Pattern.compile("Animation: .*BackNavigationController|Window #.*uchikado picker");
    static final Pattern NODE = Pattern.compile("<node\\b[^>]*>");
    static final Pattern BOUNDS = Pattern.compile("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");

    static String adb;                          // .tools/platform-tools/adb, or the one on PATH
    static volatile Process emulator, recording;
    static String display = IN;                 // the screen that shot() and record() capture

    private Demo() { }

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "true");   // no Dock icon on macOS; Png converts in parallel
        int exit = 1;
        try {
            exit = demo() ? 0 : 1;
        } catch (RuntimeException | Error e) {
            System.err.println("demo.sh: " + e);
            if (!(e instanceof IllegalStateException) && !(e instanceof UncheckedIOException)) e.printStackTrace();
        }
        System.exit(exit);   // the shutdown hook stops the emulator
    }

    // ---------------------------------------------------------------------------------------------- host commands

    static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    static ProcessBuilder process(String... cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().putAll(ENV);
        return pb;
    }

    /** Runs a host command for at most timeoutSec and returns what it printed. input, if any, goes to its stdin. */
    static String run(int mode, long timeoutSec, byte[] input, String... cmd) {
        ProcessBuilder pb = process(cmd);
        pb.redirectError((mode & QUIET) != 0 ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.INHERIT);
        if (input == null) pb.redirectInput(DEV_NULL);
        try {
            Process p = pb.start();
            CompletableFuture<byte[]> printed = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = p.getInputStream()) {
                    return in.readAllBytes();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            if (input != null)
                try (OutputStream to = p.getOutputStream()) {
                    to.write(input);
                } catch (IOException e) {
                    if ((mode & MUST) != 0) throw e;   // otherwise: it ended before reading everything
                }
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("no answer in " + timeoutSec + " s from: " + String.join(" ", cmd));
            }
            String text = new String(printed.join(), StandardCharsets.UTF_8);
            if ((mode & MUST) != 0 && p.exitValue() != 0)
                throw new IllegalStateException("exit " + p.exitValue() + " from: " + String.join(" ", cmd)
                        + (text.isBlank() ? "" : "\n" + text.strip()));
            return text;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    static String[] adbCommand(String... args) {
        String[] cmd = new String[args.length + 3];
        cmd[0] = adb;
        cmd[1] = "-s";
        cmd[2] = DEVICE;
        System.arraycopy(args, 0, cmd, 3, args.length);
        return cmd;
    }

    static String adb(String... args) { return run(0, 120, null, adbCommand(args)).replace("\r", ""); }

    /** As adb(), but it has to succeed. */
    static String adbMust(String... args) { return run(MUST, 300, null, adbCommand(args)).replace("\r", ""); }

    /** Runs a command line on the emulator and returns what it printed. */
    static String sh(String command) { return adb("shell", command); }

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

    // ------------------------------------------------------------------------------------------------ the emulator

    /** Unpacks one folder of a downloaded Android zip to target. target appears only once it is complete. */
    static void fetch(String what, String url, String folder, Path target) {
        Path zip = E.resolve(folder + ".zip.tmp"), unpacked = E.resolve(folder + ".tmp");
        try {
            System.out.println("fetching " + what);
            deleteTree(unpacked);
            Files.deleteIfExists(zip);
            download(url, zip);
            Files.createDirectories(unpacked);
            run(MUST, 1800, null, "unzip", "-q", zip.toString(), "-d", unpacked.toString());
            Files.createDirectories(target.getParent());
            Files.move(unpacked.resolve(folder), target, StandardCopyOption.ATOMIC_MOVE);
            Files.delete(zip);
            deleteTree(unpacked);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void download(String url, Path zip) {
        try {
            Process curl = process("curl", "-fL#", "-o", zip.toString(), url).inheritIO().redirectInput(DEV_NULL)
                    .start();
            if (curl.waitFor() != 0) throw new IllegalStateException("could not download " + url);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
        try {
            run(MUST | QUIET, 1800, null, "unzip", "-tq", zip.toString());
        } catch (IllegalStateException e) {
            throw new IllegalStateException("damaged download from " + url, e);
        }
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    /** A Pixel Fold (2208x1840 inside, 1080x2092 cover screen) running Android 16 QPR2. */
    static void prepareEmulator() throws IOException {
        String system = run(MUST, 10, null, "uname", "-s").strip(), machine = run(MUST, 10, null, "uname", "-m").strip();
        String host, abi, cpu;
        if (system.equals("Darwin") && machine.equals("arm64")) {
            host = "darwin_aarch64";
            abi = "arm64-v8a";
            cpu = "arm64";
        } else {
            host = system.equals("Darwin") ? "darwin_x64" : "linux_x64";
            abi = "x86_64";
            cpu = "x86_64";
        }
        String image = "system-images/android-36.1/google_apis/" + abi;
        Path avd = E.resolve("avd/fold.avd");
        Files.createDirectories(E.resolve("platforms"));
        Files.createDirectories(avd);
        Path link = E.resolve("platform-tools");   // the emulator wants a whole SDK folder around it
        if (Files.isSymbolicLink(link)) Files.delete(link);
        if (!Files.exists(link)) Files.createSymbolicLink(link, Path.of("../platform-tools"));
        if (!Files.isDirectory(E.resolve("emulator")))
            fetch("emulator", REPO + "/emulator-" + host + "-17110731.zip", "emulator", E.resolve("emulator"));
        if (!Files.isDirectory(E.resolve(image)))
            fetch("Android 16 image", REPO + "/sys-img/google_apis/" + abi + "-36.1_r04.zip", abi, E.resolve(image));
        Files.writeString(E.resolve("avd/fold.ini"), "path=" + avd + "\ntarget=android-36.1\n");
        // hw.mainKeys=no: no hardware navigation keys, so Android shows its navigation bar and gestures
        Files.writeString(avd.resolve("config.ini"), """
                image.sysdir.1=%s/
                hw.device.name=pixel_fold
                hw.device.manufacturer=Google
                abi.type=%s
                hw.cpu.arch=%s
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
                """.formatted(image, abi, cpu));
        ENV.put("ANDROID_HOME", E.toString());
        ENV.put("ANDROID_SDK_ROOT", E.toString());
        ENV.put("ANDROID_AVD_HOME", E.resolve("avd").toString());
        ENV.put("ANDROID_EMULATOR_HOME", E.resolve("home").toString());
    }

    /** Tried twice: right after another run, the last emulator can still be shutting down, and this one fails. */
    static void boot(String... options) {
        // Clear any leftover emulator already holding port 5580 so we never drive another instance.
        if (run(QUIET, 5, null, adbCommand("get-state")).strip().equals("device")) {
            run(QUIET, 5, null, adbCommand("emu", "kill"));
            until(10000, () -> !run(QUIET, 5, null, adbCommand("get-state")).strip().equals("device"));
        }
        Path log = E.resolve("emulator.log");
        List<String> cmd = new ArrayList<>(List.of(E.resolve("emulator/emulator").toString(), "-avd", "fold", "-port",
                "5580", "-no-window", "-no-audio", "-no-boot-anim", "-gpu", "swiftshader_indirect"));
        cmd.addAll(List.of(options));
        for (int attempt = 1; ; attempt++) {
            Process p;
            try {
                p = process(cmd.toArray(String[]::new)).redirectInput(DEV_NULL).redirectErrorStream(true)
                        .redirectOutput(log.toFile()).start();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            emulator = p;
            long giveUp = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
            while (p.isAlive() && System.nanoTime() < giveUp) {
                String booted;
                try {
                    booted = run(QUIET, 20, null, adbCommand("shell", "getprop", "sys.boot_completed")).strip();
                } catch (IllegalStateException e) {
                    booted = "";
                }
                if (booted.equals("1")) break;
                pause(200);
            }
            if (p.isAlive() && System.nanoTime() < giveUp) return;
            p.destroyForcibly();
            if (attempt == 2) {
                try {
                    List<String> all = Files.readAllLines(log);
                    all.subList(Math.max(0, all.size() - 5), all.size()).forEach(System.err::println);
                } catch (IOException | UncheckedIOException e) {
                    System.err.println("no readable " + log);
                }
                throw new IllegalStateException("the emulator did not start");
            }
            pause(3000);
        }
    }

    /** At exit, however it comes: the recording ends, then the emulator. */
    static void stopEmulator() {
        Process rec = recording, emu = emulator;
        if (rec != null && rec.isAlive()) rec.destroy();
        if (emu == null || !emu.isAlive()) return;
        try {
            run(QUIET, 10, null, adbCommand("emu", "kill"));
            if (!emu.waitFor(10, TimeUnit.SECONDS)) emu.destroy();
        } catch (RuntimeException | InterruptedException e) {
            emu.destroy();
        }
    }

    /** A fixed status bar: 12:00, full battery, full Wi-Fi, no notifications (and no mobile icon: it says 3G). */
    static void statusbar() {
        for (String command : List.of("enter", "clock -e hhmm 1200", "battery -e level 100 -e plugged false",
                "notifications -e visible false", "network -e wifi show -e level 4 -e fully true",
                "network -e mobile hide"))
            sh("am broadcast -a com.android.systemui.demo -e command " + command);
    }

    /** First run: a fresh device, set up once and saved as it is running. */
    static void createSnapshot() throws IOException {
        System.out.println("first run: setting up the emulator (once, ~2 minutes)");
        deleteTree(E.resolve("avd/fold.avd/ready"));            // left by older versions of this script
        deleteTree(E.resolve("avd/fold.avd/snapshots/base"));
        boot("-wipe-data", "-no-snapshot-load", "-no-snapshot-save");
        pause(10000);                                           // let first-boot work finish
        // touches shown, never sleep or lock, and the fixed status bar
        for (String setting : List.of("global sysui_demo_allowed 1", "system show_touches 1",
                "system screen_off_timeout 2147483647", "system fold_lock_behavior_setting stay_awake_on_fold_key"))
            sh("settings put " + setting);
        sh("locksettings set-disabled true");
        sh("cmd bluetooth_manager disable");   // its emulated chip fails on resuming a saved state
        try {
            run(MUST | QUIET, 60, null, adbCommand("shell", "cmd bluetooth_manager wait-for-state:STATE_OFF"));
        } catch (IllegalStateException e) {
            pause(2000);
        }
        statusbar();
        pause(2000);
        statusbar();                           // twice: just after boot the status bar is still starting and misses some
        adbMust("emu", "avd", "snapshot", "save", "demo");
        Process first = emulator;
        adb("emu", "kill");
        try {
            if (!first.waitFor(60, TimeUnit.SECONDS)) first.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** An app that can be uninstalled, signed like the launcher. */
    static Path buildDemoApp() throws Exception {
        Path dir = ROOT.resolve("build/demo-app");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("AndroidManifest.xml"), """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.demo">
                  <uses-sdk android:minSdkVersion="33" android:targetSdkVersion="36"/>
                  <application android:label="Demo App" android:icon="@android:drawable/sym_def_app_icon" android:hasCode="false">
                    <activity android:name="android.app.Activity" android:exported="true">
                      <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
                    </activity>
                  </application>
                </manifest>
                """);
        run(MUST, 120, null, T.resolve("aapt2").toString(), "link", "--manifest",
                dir.resolve("AndroidManifest.xml").toString(), "-I", T.resolve("android.jar").toString(), "-o",
                dir.resolve("unsigned.apk").toString());
        Sign.sign(ROOT.resolve("debug.p12"), "android", dir.resolve("unsigned.apk"), dir.resolve("demo.apk"));
        return dir.resolve("demo.apk");
    }

    /** Home screen: 8 apps on page 1, 4 on page 2 (slot = page * 35 + row * 5 + column). */
    static byte[] seededPrefs() {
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
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?><map><int name=\"cols\" value=\"5\" />"
                + "<int name=\"rows\" value=\"7\" />\n<string name=\"slots\">" + String.join("\n", slots)
                + "</string></map>\n";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    /** Both apps, a fixed home screen and the permissions for edge swipes. */
    static void install(Path demoApk) {
        adbMust("install", "-r", ROOT.resolve("build/uchikado.apk").toString());
        adbMust("install", "-r", demoApk.toString());
        // Before anything starts the app: its first process finds this home screen on disk
        run(MUST, 60, seededPrefs(), adbCommand("shell",
                "run-as app.uchikado sh -c 'mkdir -p shared_prefs && cat > shared_prefs/Launcher.xml'"));
        sh("appops set app.uchikado SYSTEM_ALERT_WINDOW allow");   // "Display over other apps"
        sh("appops set app.uchikado GET_USAGE_STATS allow");       // Android's recent apps: the next three
        sh("pm grant app.uchikado android.permission.PACKAGE_USAGE_STATS");
        sh("pm grant app.uchikado android.permission.DUMP");
        enableBack();                                              // Back, Home and edge taps
        sh("cmd package set-home-activity app.uchikado/.Launcher");
        adb("logcat", "-c");
        sh("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
        statusbar();
    }

    static void enableBack() {
        sh("settings put secure enabled_accessibility_services " + BACK);
        sh("settings put secure accessibility_enabled 1");
    }

    // ------------------------------------------------------------------------------------------------- UI helpers

    static void tap(int x, int y) { sh("input tap " + x + " " + y); }

    static void key(String code) { sh("input keyevent " + code); }

    static void swipe(int x1, int y1, int x2, int y2, int ms) {
        sh("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + ms);
    }

    static void motion(String event, int x, int y) { sh("input motionevent " + event + " " + x + " " + y); }

    /** Finger moves along one height. */
    static void moveX(int y, int... xs) { for (int x : xs) motion("MOVE", x, y); }

    /** Finger moves through x, y pairs. */
    static void movePath(int... xy) { for (int i = 0; i < xy.length; i += 2) motion("MOVE", xy[i], xy[i + 1]); }

    static void hold(int x, int y) {
        motion("DOWN", x, y);
        pause(1200);
        motion("UP", x, y);
    }

    /** One key at a time, as a person types: the results narrow in the video. */
    static void typing(String text) { for (char c : text.toCharArray()) sh("input text " + c); }

    /** A raw screenshot: 0.25 s; a PNG made on the emulator takes 2 s. Png converts them all at the end. */
    static void shot(String name) {
        try {
            Process p = process(adbCommand("exec-out", "screencap", "-d", display)).redirectInput(DEV_NULL)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(OUT.resolve(name + ".raw").toFile())
                    .start();
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("no screenshot " + name + " in 60 s");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    static void record(String size, String name) {
        try {
            recording = process(adbCommand("shell", "screenrecord --display-id " + display + " --size " + size
                    + " --bit-rate 6000000 /sdcard/" + name + ".mp4")).redirectInput(DEV_NULL)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        pause(500);
    }

    static void stopRecord(String name) {
        pause(500);
        sh("pkill -INT screenrecord");   // it then finishes the file
        Process rec = recording;
        try {
            if (rec != null && !rec.waitFor(30, TimeUnit.SECONDS)) rec.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
        recording = null;
        adb("pull", "/sdcard/" + name + ".mp4", OUT.resolve(name + ".mp4").toString());
    }

    /** Asks every 0.2 s, for at most timeoutMs. False: it never came. */
    static boolean until(long timeoutMs, BooleanSupplier condition) {
        long giveUp = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= giveUp) return false;
            pause(200);
        }
        return true;
    }

    /** Waits (at most 10 s) for an app's window, then for its animation. */
    static void untilShown(String window) {
        Pattern focused = Pattern.compile("mCurrentFocus=.*" + window);
        until(10000, () -> focused.matcher(sh("dumpsys window")).find());
        pause(600);
    }

    static String uchikadoLog() { return adb("logcat", "-d", "-s", "uchikado"); }

    /** Waits (at most 10 s) for the launcher to log this, then for the screen to settle. */
    static void untilLogged(String text, long settleMs) {
        until(10000, () -> uchikadoLog().contains(text));
        pause(settleMs);
    }

    /** "Uninstalled" stays for a few seconds, and would be in the picture. */
    static void waitToastGone() { until(4000, () -> !sh("dumpsys window windows").contains("u0 Toast}")); }

    static String focus() { return first(sh("dumpsys window"), Pattern.compile("mCurrentFocus")); }

    static String pickerWindow() { return first(sh("dumpsys window windows"), PICKER); }

    static String edgeWindows() { return grep(sh("dumpsys window windows"), EDGE_OR_PICKER); }

    static int swipes() { return (int) lines(uchikadoLog()).stream().filter(l -> l.contains("swipe ")).count(); }

    static void clock() {
        sh("am start -W -n " + CLOCK);
        pause(600);
    }

    /** Drags from x1 y1 to x2 y2, stays there for some small moves (~0.2 s each), takes the picture and drops. */
    static void drag(int x1, int y1, int x2, int y2, int stay, String picture) {
        motion("DOWN", x1, y1);
        pause(600);
        for (int i = 1; i <= 5; i++) motion("MOVE", x1 + (x2 - x1) * i / 5, y1 + (y2 - y1) * i / 5);
        for (int i = 1; i <= stay; i++) motion("MOVE", x2 - i % 2 * 4, y2);   // a finger is never still
        shot(picture);
        motion("UP", x2, y2);
        pause(500);
    }

    /**
     * Taps a button of an Android dialog, found by its text in the window's view hierarchy. Where exactly Android
     * draws it changes between versions. Without an answer from uiautomator, the tap goes to where it is on Android 16.
     * (While it reads the hierarchy, uiautomator suspends accessibility services, Back too: never during an edge swipe.)
     */
    static void tapSystemButton(List<String> labels, int fallbackX, int fallbackY) {
        int[] at = null;
        try {
            at = findNode(run(QUIET, 8, null, adbCommand("exec-out", "uiautomator", "dump", "/dev/tty")), labels);
        } catch (RuntimeException e) {
            // busy or unavailable: the known position
        }
        if (at == null) tap(fallbackX, fallbackY);
        else tap(at[0], at[1]);
    }

    /** The centre of the first node whose text or content description is one of the labels, earlier labels first. */
    static int[] findNode(String hierarchy, List<String> labels) {
        for (String label : labels) {
            Matcher node = NODE.matcher(hierarchy);
            while (node.find()) {
                String tag = node.group();
                if (!label.equalsIgnoreCase(attribute(tag, "text"))
                        && !label.equalsIgnoreCase(attribute(tag, "content-desc"))) continue;
                Matcher b = BOUNDS.matcher(attribute(tag, "bounds"));
                if (!b.matches()) continue;
                int left = Integer.parseInt(b.group(1)), top = Integer.parseInt(b.group(2));
                int right = Integer.parseInt(b.group(3)), bottom = Integer.parseInt(b.group(4));
                if (right > left && bottom > top) return new int[] {(left + right) / 2, (top + bottom) / 2};
            }
        }
        return null;
    }

    static String attribute(String tag, String name) {
        Matcher m = Pattern.compile("\\s" + Pattern.quote(name) + "=\"([^\"]*)\"").matcher(tag);
        return m.find() ? unescape(m.group(1)) : "";
    }

    static String unescape(String xml) {
        return xml.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&#10;", "\n").replace("&amp;", "&");
    }

    static String prefs() { return sh("run-as app.uchikado cat shared_prefs/Launcher.xml"); }

    /** The home screen as the launcher saved it: one entry per slot, "" for an empty one. */
    static List<String> layout() { return slots(prefs()); }

    static List<String> slots(String prefsXml) {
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
            System.err.println("unreadable shared_prefs/Launcher.xml: " + e);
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
    static String innerIdle, coverIdle, beforeSwipe, afterCancel, upperPull, middlePull, lowerPull, afterHold;
    static String shade, preview = "", cancelled, clockBody, menuOpen, inside, returned, picker, picked, nudged;
    static String reopened, pulled, switched, heldStill, afterHoldFocus, committed, bottomPicker, wentBack, homed;
    static String emptyHome, tappedWindow, unfoldedPicker, unfoldedPick, fits, widget, edgeApp;
    static String shifted, moved, search, edgeDrop;
    static List<String> beforeDrop, afterDrop;
    static int shortSwipes;
    static boolean edgeTicks, nativeTicks, serviceToggles, survivesDestruction, survivesProcessKill;
    static String pngErrors = "";

    /** Starts at the last pixel, or 54 px in after a long hold (no picture then). Returns the picker's window. */
    static String pullAtHeight(int y, String picture) {
        boolean held = picture == null;
        int startX = held ? 1026 : 1079;
        motion("DOWN", startX, y);
        if (held) pause(800);
        moveX(y, 1040, 940, 880, 790, 680);
        pause(400);
        if (!held) shot(picture);
        String window = pickerWindow();
        motion("MOVE", startX, y);
        motion("UP", startX, y);
        pause(500);
        return window;
    }

    /** Previews Back from the left, and reverses. */
    static void scrubBack(String name) {
        motion("DOWN", 10, 1046);
        moveX(1046, 50, 120, 170, 200);
        pause(400);
        shot(name + "-near");
        moveX(1046, 300, 400, 500, 600, 700);
        pause(400);
        shot(name + "-far");
        if (name.equals("edge")) preview = grep(sh("dumpsys window"), PREVIEW);
        moveX(1046, 500, 350, 200, 110, 15);
        motion("UP", 15, 1046);
        pause(700);
    }

    /** Keeps a swipe down for the blur checks. cancelPicker ends it without committing Back. */
    static void pullPicker() {
        motion("DOWN", 1070, 1046);
        moveX(1046, 1000, 840, 630);
        pause(500);
    }

    static void cancelPicker() {
        motion("CANCEL", 630, 1046);
        pause(400);
    }

    /** The app's last tick in Android's vibration history. */
    static String lastTick(String app) {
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
    static boolean reversePull(int x, String app) {
        String before = lastTick(app);
        int direction = x > 540 ? -1 : 1;
        motion("DOWN", x, 1046);
        for (int dx : new int[] {40, 42, 42}) {
            motion("MOVE", x + direction * dx, 1046);
            pause(150);
        }
        String at16 = lastTick(app);                       // exactly 16 dp, still unarmed
        for (int dx : new int[] {43, 44}) {
            motion("MOVE", x + direction * dx, 1046);
            pause(180);
        }
        String armed = lastTick(app);
        for (int dx : new int[] {170, 87}) {
            motion("MOVE", x + direction * dx, 1046);
            pause(180);
        }
        String stillArmed = lastTick(app);                 // one pixel short of a 32 dp reversal
        motion("MOVE", x + direction * 86, 1046);          // reverse 32 dp
        pause(250);
        String disarmed = lastTick(app);
        motion("UP", x + direction * 86, 1046);
        pause(600);
        return at16.equals(before) && !armed.equals(before) && stillArmed.equals(armed)
                && armed.contains("constant=23)") && disarmed.contains("constant=24)") && focus().contains("deskclock");
    }

    static void chromeWidgets() {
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
    static void unfoldedScenes() {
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
        key("KEYCODE_BACK");                               // keyboard down: back home
        pause(800);
        hold(773, 183);                                    // hold Phone
        pause(400);
        shot("hold-on-home");
        key("KEYCODE_BACK");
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
        stopRecord("unfolded");
    }

    static void foldedScenes() {
        adb("emu", "fold");
        untilLogged("page(s), folded", 1000);
        key("KEYCODE_WAKEUP");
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
        key("KEYCODE_HOME");
        pause(700);
        drag(324, 494, 20, 494, 12, "folded-drag");        // hold Photos at the left edge: pages turn, a new one appears
        stopRecord("folded");
    }

    /**
     * The handle covers the last 22 dp (x 1022-1079) for the full height. Android handles Back on the left.
     * Slid in at y 1046, the picker keeps a row free there, 931-1161. Above it, at the edge, a column of recent apps
     * not on the home screen. The newest, Files, is at 985,857. Both groups use 147 px cells. Below the row, Calendar
     * is at 544,1235, even as its preview floats. In the row, Back past 42 px (16 dp), Home left of 481.
     * (Files hides other apps' overlays, as Settings does: no handle over it.)
     */
    static void edgeScenes() {
        for (String app : List.of("com.google.android.calendar/com.android.calendar.AllInOneActivity",
                "com.google.android.documentsui/com.android.documentsui.LauncherActivity", CLOCK))
            sh("am start -W -n " + app);
        untilShown("deskclock");                           // let Files finish hiding its window and restore overlays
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
        motion("DOWN", 1070, 1046);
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
        motion("UP", 544, 1235);
        untilShown("calendar");
        picked = focus();
        motion("DOWN", 1070, 1046);                        // just under Android's threshold
        moveX(1046, 1045, 1035, 1030);
        pause(300);
        shot("edge-peek");
        motion("UP", 1030, 1046);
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
        motion("DOWN", 1070, 948);                         // start higher and drift down within the Back row
        movePath(1040, 948, 980, 948, 900, 960, 820, 990, 740, 1020, 736, 1046);
        pause(300);
        shot("edge-pull");
        motion("UP", 736, 1046);                           // let go: back to Clock
        untilShown("deskclock");
        pulled = focus();
        motion("DOWN", 1060, 1046);
        movePath(985, 990, 985, 925, 985, 857);
        motion("UP", 985, 857);                            // release on Files
        untilShown("documentsui");
        switched = focus();
        clock();                                           // Clock again (no handle over Files)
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
        motion("DOWN", 1079, 1940);                        // Back near the bottom of the right edge
        moveX(1945, 1040, 980, 900, 820, 760);
        pause(300);
        shot("edge-back");
        bottomPicker = pickerWindow();
        motion("UP", 760, 1945);
        pause(1200);
        wentBack = focus();
        clock();
        motion("DOWN", 1070, 1046);                        // straight in, further: the house
        moveX(1046, 1004, 980, 900, 800, 700, 600, 500, 420, 416);
        pause(300);
        shot("edge-home");
        motion("UP", 416, 1046);                           // let go: home
        untilShown("uchikado.Launcher");
        homed = focus();
        stopRecord("edge");
        key("KEYCODE_HOME");                               // back home: the launcher follows the hinge while in front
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
        adb("emu", "unfold");
        pause(1500);
        display = IN;
        motion("DOWN", 2160, 644);
        beforeSwipe = edgeWindows();
        moveX(644, 2070, 1900, 1710);
        pause(500);
        shot("edge-unfolded");
        unfoldedPicker = pickerWindow();
        motion("MOVE", 1966, 833);
        motion("UP", 1966, 833);
        untilShown("deskclock.DeskClock");
        unfoldedPick = focus();
        key("KEYCODE_HOME");
        untilShown("uchikado.Launcher");
        adb("emu", "sensor", "set", "hinge-angle0", "90");
        untilLogged("fold: half open", 600);
        shot("half-open-home");
    }

    static void widgetScenes() {
        hold(1230, 650);
        pause(400);
        tap(1300, 780);                                    // Add widget
        pause(700);
        tap(660, 340);
        pause(600);
        typing("clock");
        pause(400);
        key("KEYCODE_BACK");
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
        key("KEYCODE_BACK");                               // cancel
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
        key("KEYCODE_HOME");
        untilShown("uchikado.Launcher");
        tap(2174, 180);                                    // Gmail in the upper right cell
        untilShown("com.google.android.gm");
        edgeApp = focus();
    }

    /** After every picture, video and log line of the page: what happens when Android takes parts away. */
    static void resilienceScenes() {
        adb("emu", "sensor", "set", "hinge-angle0", "180");   // flat again: the right edge as in edge-unfolded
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
            System.err.println("edge window over Clock: at first " + shown + ", gone with the service off " + removed
                    + ", back with it on " + restored);
        serviceToggles = shown && removed && restored;

        try {   // Android destroys every activity as soon as it is left: the launcher too
            sh("settings put global always_finish_activities 1");
            sh("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME");
            untilShown("uchikado.Launcher");
            sh("am start -W -n " + CLOCK);
            untilShown("deskclock");
            pause(500);
            motion("DOWN", 2160, 644);
            moveX(644, 2070, 1900, 1710);
            pause(500);
            String window = pickerWindow();
            motion("MOVE", 2160, 644);
            motion("CANCEL", 2160, 644);                   // no Back, no switch
            pause(400);
            survivesDestruction = window.contains("uchikado picker");
            if (!survivesDestruction) System.err.println("no picker over Clock after the launcher was destroyed");
        } finally {
            sh("settings put global always_finish_activities 0");
            sh("settings delete global always_finish_activities");
        }

        // Kill the whole app.uchikado process while Clock is in front (as lmkd does under memory pressure):
        // Android spawns a new PID for Back alone without starting Launcher, and Edge.fromDisk rebuilds the handle.
        clock();
        String oldPid = sh("pidof app.uchikado").strip();
        if (!oldPid.isEmpty()) sh("run-as app.uchikado kill -9 " + oldPid);
        boolean freshProcess = until(8000, () -> {
            String pid = sh("pidof app.uchikado").strip();
            return !pid.isEmpty() && !pid.equals(oldPid) && edgeWindows().contains("uchikado edge");
        });
        if (freshProcess) {
            motion("DOWN", 2160, 644);
            moveX(644, 2070, 1900, 1710);
            pause(500);
            String window = pickerWindow();
            motion("MOVE", 2160, 644);
            motion("CANCEL", 2160, 644);
            pause(400);
            survivesProcessKill = window.contains("uchikado picker");
        }
        if (!survivesProcessKill)
            System.err.println("after kill -9 (" + oldPid + " -> " + sh("pidof app.uchikado").strip()
                    + "): freshProcess=" + freshProcess + ", no picker over Clock");
    }

    // ------------------------------------------------------------------------------------------ checks and the page

    static final StringBuilder checksHtml = new StringBuilder();
    static boolean failed;

    static void check(String name, BooleanSupplier passes) {
        boolean ok;
        try {
            ok = passes.getAsBoolean();
        } catch (RuntimeException e) {
            System.err.println(name + ": " + e);
            ok = false;
        }
        String result = (ok ? "✓ " : "✗ ") + name;
        checksHtml.append(ok ? "<li>" : "<li class=bad>").append(html(result)).append("</li>");
        failed |= !ok;
        OUT_STREAM.println(result);
    }

    /** One of EdgeCheck's looks at the screenshots. What it saw instead goes to stderr. */
    static boolean edgeCheck(String name) {
        try {
            EdgeCheck.run(OUT, name);
            return true;
        } catch (AssertionError | RuntimeException e) {
            System.err.println("edge check " + (e instanceof AssertionError ? e.getMessage() : name + ": " + e));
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

    static boolean video(String name) {
        try {
            Path file = OUT.resolve(name + ".mp4");
            return Files.isRegularFile(file) && Files.size(file) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    static void runChecks(String log, String crash) {
        List<String> logLines = lines(log);
        check("No crash", crash::isEmpty);
        if (!crash.isEmpty()) OUT_STREAM.println(crash);
        check("Back requests gesture dispatch only and receives no accessibility events", () ->
                sh("cmd package query-services --components -a android.accessibilityservice.AccessibilityService"
                        + " -p app.uchikado").strip().equals("app.uchikado/.Back")
                && found(sh("dumpsys accessibility"), "label=Uchikado back,.*capabilities=32, eventTypes=,"));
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
                found(adb("logcat", "-d"), "START u0.*cmp=com\\.android\\.settings/\\.Settings"));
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
        check("Edge swipe: Back works near the bottom of the screen", () ->
                !bottomPicker.isEmpty() && !found(wentBack, "deskclock|uchikado picker"));
        check("After unfolding, Clock appears and opens at its new position", () ->
                has(unfoldedPicker, "uchikado picker") && has(unfoldedPick, "deskclock.DeskClock")
                        && edgeCheck("unfold"));
        check("All three videos recorded", () -> video("unfolded") && video("folded") && video("edge"));
        check("Disabling the Back service removes the edge window over apps, and re-enabling restores it", () ->
                serviceToggles);
        check("Edge swipes survive background Launcher destruction (always_finish_activities)", () ->
                survivesDestruction);
        check("Edge swipes recover after background process death without opening Home", () ->
                survivesProcessKill && pngErrors.isEmpty());
    }

    static String page(String log, String crash) {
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
                + (System.currentTimeMillis() / 1000 - START) + " s.</p>\n"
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
                + fig("edge-back", "Near the bottom", "Pull left for Back.") + "</div>\n"
                + "<pre>" + html(log) + "</pre>\n"
                + (crash.isEmpty() ? "" : "<h2>Crash</h2><pre>" + html(crash) + "</pre>") + "\n"
                + "</main></body></html>\n";
    }

    // -------------------------------------------------------------------------------------------------- the whole

    static boolean demo() {
        try {
            Path own = T.resolve("platform-tools/adb");
            adb = Files.isExecutable(own) ? own.toString() : "adb";
            prepareEmulator();
            Runtime.getRuntime().addShutdownHook(new Thread(Demo::stopEmulator, "stop-emulator"));
            if (!Files.isRegularFile(E.resolve("avd/fold.avd/snapshots/demo/snapshot.pb"))
                    || !Files.isRegularFile(E.resolve("avd/fold.avd/snapshots/demo/ram.bin"))) createSnapshot();
            // every run resumes that state in seconds and keeps no changes; the demo app is built meanwhile
            CompletableFuture<Void> booting = CompletableFuture.runAsync(() ->
                    boot("-read-only", "-snapshot", "demo", "-no-snapshot-save"));
            Path demoApk = buildDemoApp();
            try {
                booting.join();
            } catch (RuntimeException e) {
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
            System.out.println("emulator ready after " + (System.currentTimeMillis() / 1000 - START) + "s");
            install(demoApk);

            deleteTree(OUT);
            Files.createDirectories(OUT);
            unfoldedScenes();
            foldedScenes();
            edgeScenes();
            widgetScenes();
            Pattern shown = Pattern.compile("fold:|screen |swipe |notifications:|edge:");
            String log = String.join("\n", lines(uchikadoLog()).stream().filter(l -> shown.matcher(l).find())
                    .map(l -> l.replaceFirst(".*uchikado: ", "")).toList());
            resilienceScenes();

            try (Stream<Path> files = Files.list(OUT)) {   // the screenshots as half-size PNGs, all at once
                Png.convertAll(files.filter(f -> f.toString().endsWith(".raw")).sorted().toList());
            } catch (UncheckedIOException e) {
                pngErrors = e.getMessage();
                System.err.println("screenshot conversion: " + e);
            }
            String crash = String.join("\n", lines(adb("logcat", "-d", "-b", "crash")).stream().limit(40).toList())
                    .strip();
            runChecks(log, crash);
            Files.writeString(OUT.resolve("index.html"), page(log, crash));
            System.out.println("done in " + (System.currentTimeMillis() / 1000 - START) + "s: demo/index.html");
            String noOpen = System.getenv("NO_OPEN");
            if ((noOpen == null || noOpen.isEmpty()) && System.getProperty("os.name").startsWith("Mac"))
                run(0, 30, null, "open", OUT.resolve("index.html").toString());
            return !failed;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("could not sign the demo app: " + e, e);
        }
    }
}
