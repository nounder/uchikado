import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Runs the launcher on an Android 16 Pixel Fold emulator and records it: demo/index.html with screenshots, videos and
 * checks. Every run starts from the same saved emulator state, so it produces the same pictures. This is the host's
 * part: the emulator, the three APKs, the hinge, and fetching the result. The scenario itself runs on the emulator
 * (tools/device/DemoDevice.java). Started by demo.sh, from the project folder, after build.sh made build/uchikado.apk
 * and build/device-tools:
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
    static final String RUNNER = "app.uchikado.demo/.DemoDevice";
    static final String STAGE = "/data/local/tmp/uchikado-demo";   // where the runner leaves the result
    static final long RUNNER_SECONDS = 360;                        // longer: it is stuck
    static final Map<String, String> ENV = new LinkedHashMap<>();
    static final int MUST = 1, QUIET = 2;   // run(): fail on a non-zero exit; drop stderr

    static String adb;                          // .tools/platform-tools/adb, or the one on PATH
    static volatile Process emulator;

    private Demo() { }

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "true");   // no Dock icon on macOS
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

    /** Runs a host command for at most timeoutSec and returns what it printed. */
    static String run(int mode, long timeoutSec, String... cmd) {
        ProcessBuilder pb = process(cmd);
        pb.redirectError((mode & QUIET) != 0 ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.INHERIT);
        pb.redirectInput(DEV_NULL);
        try {
            Process p = pb.start();
            CompletableFuture<byte[]> printed = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = p.getInputStream()) {
                    return in.readAllBytes();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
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

    static String adb(String... args) { return run(0, 120, adbCommand(args)).replace("\r", ""); }

    /** As adb(), but it has to succeed. */
    static String adbMust(String... args) { return run(MUST, 300, adbCommand(args)).replace("\r", ""); }

    /** Runs a command line on the emulator and returns what it printed. */
    static String sh(String command) { return adb("shell", command); }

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
            run(MUST, 1800, "unzip", "-q", zip.toString(), "-d", unpacked.toString());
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
            run(MUST | QUIET, 1800, "unzip", "-tq", zip.toString());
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
        String system = run(MUST, 10, "uname", "-s").strip(), machine = run(MUST, 10, "uname", "-m").strip();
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
        if (run(QUIET, 5, adbCommand("get-state")).strip().equals("device")) {
            run(QUIET, 5, adbCommand("emu", "kill"));
            until(10000, () -> !run(QUIET, 5, adbCommand("get-state")).strip().equals("device"));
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
                    booted = run(QUIET, 20, adbCommand("shell", "getprop", "sys.boot_completed")).strip();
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

    /** At exit, however it comes. */
    static void stopEmulator() {
        Process emu = emulator;
        if (emu == null || !emu.isAlive()) return;
        try {
            run(QUIET, 10, adbCommand("emu", "kill"));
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
            run(MUST | QUIET, 60, adbCommand("shell", "cmd bluetooth_manager wait-for-state:STATE_OFF"));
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

    /** Asks every 0.2 s, for at most timeoutMs. False: it never came. */
    static boolean until(long timeoutMs, BooleanSupplier condition) {
        long giveUp = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= giveUp) return false;
            pause(200);
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------ the two APKs

    /** An app that can be uninstalled, signed like the launcher. */
    static Path buildDemoApp() throws Exception {
        Path dir = ROOT.resolve("build/demo-app");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("AndroidManifest.xml"), """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.demo">
                  <uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/>
                  <application android:label="Demo App" android:icon="@android:drawable/sym_def_app_icon" android:hasCode="false">
                    <activity android:name="android.app.Activity" android:exported="true">
                      <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
                    </activity>
                  </application>
                </manifest>
                """);
        run(MUST, 120, T.resolve("aapt2").toString(), "link", "--manifest",
                dir.resolve("AndroidManifest.xml").toString(), "-I", T.resolve("android.jar").toString(), "-o",
                dir.resolve("unsigned.apk").toString());
        Sign.sign(ROOT.resolve("debug.p12"), "android", dir.resolve("unsigned.apk"), dir.resolve("demo.apk"));
        return dir.resolve("demo.apk");
    }

    /** The scenario's runner, from the classes build.sh compiled. Debuggable: it copies its pictures out with run-as. */
    static Path buildRunner() throws Exception {
        Path dir = ROOT.resolve("build/demo-runner"), classes = ROOT.resolve("build/device-tools");
        if (!Files.isDirectory(classes)) throw new IllegalStateException("no build/device-tools: run ./build.sh first");
        deleteTree(dir);
        Files.createDirectories(dir);
        String android = T.resolve("android.jar").toString(), unsigned = dir.resolve("unsigned.apk").toString();
        run(MUST, 120, T.resolve("aapt2").toString(), "link", "--debug-mode", "--manifest",
                ROOT.resolve("tools/device/AndroidManifest.xml").toString(), "-I", android, "-o", unsigned);
        List<String> d8 = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", T.resolve("r8.jar").toString(), "com.android.tools.r8.D8", "--release", "--min-api", "36",
                "--lib", android, "--output", dir.toString()));
        try (Stream<Path> all = Files.walk(classes)) {
            all.filter(f -> f.toString().endsWith(".class")).sorted().forEach(f -> d8.add(f.toString()));
        }
        run(MUST, 300, d8.toArray(String[]::new));
        run(MUST, 60, "zip", "-q", "-j", unsigned, dir.resolve("classes.dex").toString());
        Sign.sign(ROOT.resolve("debug.p12"), "android", dir.resolve("unsigned.apk"), dir.resolve("runner.apk"));
        return dir.resolve("runner.apk");
    }

    // -------------------------------------------------------------------------------------------------- the runner

    /**
     * Starts the scenario on the emulator and follows what it prints, line by line as it runs: the checks and notes
     * go to the terminal, and "HOST:n:command" asks for the hinge, which only the host can move. True: it ended with
     * DEMO_RESULT:PASS and nothing failed. am prints the lines as they are; with -r each would come as
     * "INSTRUMENTATION_STATUS: stream=line", and both are understood.
     */
    static boolean runScenario() throws IOException {
        long elapsed = Math.max(0, System.currentTimeMillis() / 1000 - START);
        Process p = process(adbCommand("shell", "am", "instrument", "-w", "-e", "elapsedSec", Long.toString(elapsed),
                RUNNER)).redirectInput(DEV_NULL).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        AtomicBoolean stuck = new AtomicBoolean();
        Thread watchdog = new Thread(() -> {
            try {
                if (!p.waitFor(RUNNER_SECONDS, TimeUnit.SECONDS)) {
                    stuck.set(true);
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                // the run is over
            }
        }, "runner-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        boolean passed = false, failed = false, result = false, inError = false;
        List<String> other = new ArrayList<>();   // am's own lines: shown if the run ends without a result
        try (BufferedReader from = new BufferedReader(new InputStreamReader(p.getInputStream(),
                StandardCharsets.UTF_8))) {
            for (String line; (line = from.readLine()) != null; ) {
                line = line.replace("\r", "");
                for (String prefix : List.of("INSTRUMENTATION_STATUS: stream=", "INSTRUMENTATION_RESULT: stream="))
                    if (line.startsWith(prefix)) line = line.substring(prefix.length());
                if (line.startsWith("HOST:")) {
                    inError = false;
                    answer(line);
                } else if (line.startsWith("DEMO_RESULT:")) {
                    inError = false;
                    result = true;
                    passed = line.equals("DEMO_RESULT:PASS");
                } else if (line.startsWith("DEMO_ERROR:")) {
                    inError = true;
                    failed = true;
                    System.err.println(line);
                } else if (line.startsWith("✓ ") || line.startsWith("✗ ")) {
                    inError = false;
                    if (line.startsWith("✗ ")) failed = true;
                    OUT_STREAM.println(line);
                } else if (inError) {
                    System.err.println(line);   // the rest of its stack trace
                } else if (line.startsWith("INSTRUMENTATION_") || line.startsWith("OK (")) {
                    other.add(line);
                } else if (!line.isBlank()) {
                    OUT_STREAM.println(line);
                }
            }
        } finally {
            p.destroyForcibly();   // also if the host could not answer
            watchdog.interrupt();
        }
        if (stuck.get()) throw new IllegalStateException("the demo did not end in " + RUNNER_SECONDS + " s");
        if (!result) {
            other.forEach(System.err::println);
            System.err.println("demo.sh: the runner ended without a result");
        }
        return result && passed && !failed;
    }

    /** "HOST:n:fold", "HOST:n:unfold" or "HOST:n:hinge DEGREES": done with the emulator's console, then answered. */
    static void answer(String line) {
        String[] part = line.split(":", 3);
        if (part.length < 3 || !part[1].matches("\\d+")) throw new IllegalStateException("not understood: " + line);
        String command = part[2].strip();
        if (command.equals("fold") || command.equals("unfold")) adbMust("emu", command);
        else if (command.startsWith("hinge "))
            adbMust("emu", "sensor", "set", "hinge-angle0", command.substring("hinge ".length()).strip());
        else throw new IllegalStateException("not understood: " + line);
        adbMust("shell", "settings put global uchikado_ack " + part[1]);
    }

    /** demo/ anew, with everything the runner left: one tar stream, or file by file if that fails. */
    static void fetchResult(boolean requireHtml) throws IOException, InterruptedException {
        Path staging = ROOT.resolve("build/demo-out");
        deleteTree(staging);
        Files.createDirectories(staging);
        List<Process> pipe = ProcessBuilder.startPipeline(List.of(
                process(adbCommand("exec-out", "tar -cf - -C " + STAGE + " .")).redirectInput(DEV_NULL)
                        .redirectError(ProcessBuilder.Redirect.INHERIT),
                process("tar", "-xf", "-", "-C", staging.toString()).redirectOutput(ProcessBuilder.Redirect.INHERIT)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)));
        boolean ok = true;
        for (Process p : pipe) {
            if (!p.waitFor(120, TimeUnit.SECONDS)) p.destroyForcibly().waitFor();
            ok &= p.exitValue() == 0;
        }
        if (!ok || (requireHtml && !Files.isRegularFile(staging.resolve("index.html")))) {
            deleteTree(staging);
            Files.createDirectories(staging);
            run(QUIET, 300, adbCommand("pull", STAGE + "/.", staging.toString()));
        }
        boolean hasAny;
        try (Stream<Path> s = Files.list(staging)) { hasAny = s.findAny().isPresent(); }
        if (hasAny) {
            deleteTree(OUT);
            Files.move(staging, OUT, StandardCopyOption.REPLACE_EXISTING);
        } else {
            deleteTree(staging);
        }
        if (requireHtml && !Files.isRegularFile(OUT.resolve("index.html")))
            throw new IllegalStateException("no index.html in " + STAGE + " on the emulator");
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
            // every run resumes that state in seconds and keeps no changes; both demo APKs are built meanwhile
            CompletableFuture<Void> booting = CompletableFuture.runAsync(() ->
                    boot("-read-only", "-snapshot", "demo", "-no-snapshot-save"));
            Path demoApk, runnerApk;
            try {
                demoApk = buildDemoApp();
                runnerApk = buildRunner();
            } catch (Throwable t) {
                try { booting.join(); } catch (RuntimeException ignored) { }
                throw t;
            }
            try {
                booting.join();
            } catch (RuntimeException e) {
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
            System.out.println("emulator ready after " + (System.currentTimeMillis() / 1000 - START) + "s");
            for (Path apk : List.of(ROOT.resolve("build/uchikado.apk"), demoApk, runnerApk))
                adbMust("install", "-r", apk.toString());

            boolean passed = runScenario();
            fetchResult(passed);
            System.out.println("done in " + (System.currentTimeMillis() / 1000 - START) + "s: demo/index.html");
            String noOpen = System.getenv("NO_OPEN");
            if (passed && (noOpen == null || noOpen.isEmpty()) && System.getProperty("os.name").startsWith("Mac"))
                run(0, 30, "open", OUT.resolve("index.html").toString());
            return passed;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("could not build the demo's APKs: " + e, e);
        }
    }
}
