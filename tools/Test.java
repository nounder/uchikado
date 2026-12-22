import app.uchikado.BackGesture;
import app.uchikado.EdgeModel;
import app.uchikado.EdgeModel.PickerPlan;
import app.uchikado.EdgeModel.PickerSlot;
import app.uchikado.EdgeModel.RecentComponent;
import app.uchikado.HomeModel;
import app.uchikado.HomeModel.CellSpan;
import app.uchikado.demo.EdgePixels;
import app.uchikado.demo.EdgePixels.Pixels;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntPredicate;

/** Host tests of the Android-free models: java -ea -cp build/... Test. Exits non-zero on any failure. */
public final class Test {
    static final int COLS = HomeModel.COLS, ROWS = HomeModel.ROWS, PER = HomeModel.PER;
    static int passed;
    static final List<String> failed = new ArrayList<>();

    private Test() { }

    static void suite(String name, Runnable body) {
        try {
            body.run();
            passed++;
        } catch (RuntimeException | Error e) {
            failed.add(name);
            System.err.println("FAIL " + name);
            e.printStackTrace();
        }
    }

    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    static void eq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }

    static void near(double expected, double actual) {
        if (!(Math.abs(expected - actual) <= 1e-3 * Math.max(1, Math.abs(expected))))
            throw new AssertionError("expected " + expected + ", got " + actual);
    }

    public static void main(String[] args) {
        long start = System.nanoTime();
        backGesture();
        homeModel();
        edgeModel();
        edgePixels();
        long ms = (System.nanoTime() - start) / 1_000_000;
        if (!failed.isEmpty()) {
            System.err.println("Test: " + failed.size() + " of " + (passed + failed.size()) + " suites FAILED: " + failed);
            System.exit(1);
        }
        System.out.println("Test: " + passed + " suites passed in " + ms + " ms");
    }

    // ---------------------------------------------------------------------------------------------- BackGesture

    /** density 1: threshold 16 px. Edge slop 12, touch slop 8, minimum fling 50 px/s. */
    static BackGesture gesture() { return new BackGesture(1f, 12, 8, 50); }

    /** Entered at 0, crossed at 5 at 1000 px/s, active at 16 with the finger 41 px in. */
    static BackGesture active() {
        BackGesture g = gesture();
        g.move(13, 0, 0, 1000);
        g.move(40, 0, 5, 1000);
        g.move(41, 0, 16, 0);
        eq(BackGesture.State.ACTIVE, g.state);
        return g;
    }

    /** As active(), then reversed past 2 × threshold after the 300 ms lock: inactive, 4 px in. */
    static BackGesture inactive() {
        BackGesture g = active();
        g.move(5, 0, 100, 0);
        g.move(4, 0, 301, 0);
        eq(BackGesture.State.INACTIVE, g.state);
        return g;
    }

    static void backGesture() {
        suite("back: entry threshold", () -> {
            BackGesture g = gesture();
            eq(16f, g.threshold);
            g.move(12, 0, 0, 0);
            eq(BackGesture.State.HIDDEN, g.state);
            eq(0f, g.distance);
            eq(-1L, g.remainingActivationDelay(0));
            check(!g.checkTimer(10_000), "hidden never activates");
            check(!g.commit(10_000), "hidden never commits");
            g.move(13, 0, 10, 0);
            eq(BackGesture.State.ENTRY, g.state);
            eq(10L, g.entered);
            eq(13f, g.distance);
            eq(-1L, g.crossed);
            g.move(16, 0, 20, 0);   // at the threshold, not past it
            eq(-1L, g.crossed);
            eq(-1L, g.remainingActivationDelay(20));
        });

        suite("back: velocity-interpolated delay", () -> {
            float[][] cases = {{0, 100}, {500, 100}, {750, 55}, {1000, 10}, {4000, 10}, {-1000, 10}, {-500, 100}};
            for (float[] c : cases) {
                BackGesture g = gesture();
                g.move(13, 0, 0, c[0]);
                g.move(20, 0, 100, c[0]);
                eq(100L, g.crossed);
                near(c[1], g.delay);
                long at = 100 + (long) c[1];
                g.move(21, 0, at, 0);   // exactly the delay: not yet
                eq(BackGesture.State.ENTRY, g.state);
                g.move(22, 0, at + 1, 0);
                eq(BackGesture.State.ACTIVE, g.state);
                eq(22f, g.activatedAt);
            }
        });

        suite("back: dropping under the threshold restarts the delay", () -> {
            BackGesture g = gesture();
            g.move(13, 0, 0, 0);
            g.move(20, 0, 10, 0);
            eq(10L, g.crossed);
            g.move(16, 0, 50, 0);
            eq(-1L, g.crossed);
            g.move(20, 0, 500, 0);
            eq(BackGesture.State.ENTRY, g.state);   // the delay starts again
            eq(500L, g.crossed);
        });

        suite("back: static hold timer", () -> {
            BackGesture g = gesture();
            g.move(13, 0, 0, 0);
            g.move(20, 0, 100, 500);
            eq(101L, g.remainingActivationDelay(100));
            eq(51L, g.remainingActivationDelay(150));
            eq(1L, g.remainingActivationDelay(200));
            eq(0L, g.remainingActivationDelay(201));
            eq(0L, g.remainingActivationDelay(5000));
            check(!g.checkTimer(150), "too early");
            check(!g.checkTimer(200), "exactly the delay: not yet, as on movement");
            eq(BackGesture.State.ENTRY, g.state);
            check(g.checkTimer(100 + g.remainingActivationDelay(100)), "the scheduled time activates");
            eq(BackGesture.State.ACTIVE, g.state);
            eq(20f, g.activatedAt);
            eq(-1L, g.remainingActivationDelay(300));
            check(!g.checkTimer(300), "already active");
            check(g.commit(0), "active commits");

            BackGesture fast = gesture();   // 10 ms at 1000 px/s
            fast.move(13, 0, 0, 1000);
            fast.move(30, 0, 8, 1000);
            eq(11L, fast.remainingActivationDelay(8));
            check(fast.checkTimer(19), "10 ms delay");

            BackGesture retry = inactive();   // the timer serves a retry too
            retry.move(40, 0, 400, 0);
            eq(-1L, retry.remainingActivationDelay(400));
            check(!retry.checkTimer(9999), "not far enough back in");
            retry.move(68, 0, 410, 0);
            eq(161L, retry.remainingActivationDelay(410));
            check(!retry.checkTimer(570), "160 ms");
            check(retry.checkTimer(571), "160 ms passed");
            eq(68f, retry.activatedAt);
        });

        suite("back: 300 ms active lock", () -> {
            BackGesture g = active();
            eq(41f, g.activatedAt);
            g.move(5, 0, 100, 0);   // reversed 36 px, but within 300 ms of entry
            eq(BackGesture.State.ACTIVE, g.state);
            eq(-36f, g.direction);
            g.move(5, 100, 300, 0);   // not horizontal either, at exactly 300 ms
            eq(BackGesture.State.ACTIVE, g.state);
            g.move(4, 0, 301, 0);
            eq(BackGesture.State.INACTIVE, g.state);
            eq(-32f, g.advance);
            eq(-1L, g.crossed);
        });

        suite("back: reversal needs 2 x threshold", () -> {
            BackGesture g = active();
            g.move(10, 0, 400, 0);   // 31 px back
            eq(BackGesture.State.ACTIVE, g.state);
            g.move(20, 0, 410, 0);   // forward again: the reversal is measured from the last turn
            g.move(0, 0, 420, 0);    // 20 px back
            eq(BackGesture.State.ACTIVE, g.state);
            g.move(41, 0, 430, 0);
            g.move(9, 0, 440, 0);    // 32 px back
            eq(BackGesture.State.INACTIVE, g.state);
        });

        suite("back: non-horizontal cancellation", () -> {
            BackGesture g = active();
            g.move(41, 82, 400, 0);   // 2 * inward == vertical: still horizontal
            eq(BackGesture.State.ACTIVE, g.state);
            g.move(41, 83, 401, 0);
            eq(BackGesture.State.INACTIVE, g.state);
            eq(-32f, g.advance);
            check(!g.commit(0), "inactive doesn't commit at rest");
        });

        suite("back: retry needs 2 x threshold and 160 ms", () -> {
            BackGesture g = inactive();
            g.move(30, 0, 400, 1000);
            eq(-6f, g.advance);       // -32 + 26, never under -slop afterwards
            eq(-1L, g.crossed);
            g.move(67, 0, 410, 1000);
            eq(31f, g.advance);
            eq(-1L, g.crossed);
            g.move(68, 200, 415, 1000);   // far enough, but not horizontal
            eq(-1L, g.crossed);
            g.move(68, 0, 420, 1000);
            eq(420L, g.crossed);
            eq(160f, g.delay);        // whatever the speed
            g.move(69, 0, 580, 0);
            eq(BackGesture.State.INACTIVE, g.state);
            g.move(70, 0, 581, 0);
            eq(BackGesture.State.ACTIVE, g.state);
            eq(70f, g.activatedAt);

            BackGesture low = inactive();   // advance never falls under -slop
            low.move(0, 0, 400, 0);
            eq(-8f, low.advance);
        });

        suite("back: commit on release", () -> {
            BackGesture g = gesture();
            g.move(13, 0, 0, 0);
            g.move(16, 0, 1, 0);
            check(!g.commit(0), "entry at the threshold");
            check(!g.commit(10_000), "a fling needs 3 x slop of travel");
            g.move(17, 0, 2, 0);
            check(g.commit(0), "quick flick: entry past the threshold");
            eq(BackGesture.State.ENTRY, g.state);

            BackGesture flick = inactive();   // 4 px in, turned inward for 26 px
            flick.move(30, 0, 400, 0);
            eq(26f, flick.direction);
            check(!flick.commit(50), "not above the minimum velocity");
            check(flick.commit(51), "high-velocity flick");
            flick.move(28, 0, 410, 0);        // turned back out
            check(!flick.commit(10_000), "flick outward");

            flick.reset();
            eq(BackGesture.State.HIDDEN, flick.state);
            eq(0f, flick.distance);
            eq(0f, flick.advance);
            eq(-1L, flick.crossed);
            check(!flick.commit(10_000), "reset");
        });

        suite("back: fuzz, timer agrees with movement", () -> {
            Random r = new Random(0x5eedL);
            for (int run = 0; run < 300; run++) {
                BackGesture g = gesture(), twin = gesture();
                long now = 0;
                for (int i = 0; i < 60; i++) {
                    now += 1 + r.nextInt(60);
                    float inward = r.nextInt(120), vertical = r.nextInt(60), v = r.nextInt(1500);
                    g.move(inward, vertical, now, v);
                    twin.move(inward, vertical, now, v);
                    check(g.advance >= -2 * g.threshold, "advance: " + g.advance);
                    eq(g.state == BackGesture.State.HIDDEN ? 0f : inward, g.distance);
                    long wait = g.remainingActivationDelay(now);
                    boolean pending = g.state != BackGesture.State.ACTIVE && g.state != BackGesture.State.HIDDEN
                            && g.crossed >= 0;
                    eq(pending, wait >= 0);
                    if (!pending) {
                        check(!g.checkTimer(now + 10_000), "nothing pending");
                        continue;
                    }
                    // The timer fires exactly when a movement in place would have activated.
                    if (wait > 0) check(!g.checkTimer(now + wait - 2), "before the delay");
                    twin.move(inward, vertical, now + wait, v);
                    check(g.checkTimer(now + wait), "after the delay");
                    eq(BackGesture.State.ACTIVE, twin.state);
                    eq(twin.activatedAt, g.activatedAt);
                    now += wait;
                }
            }
        });
    }

    // ------------------------------------------------------------------------------------------------ HomeModel

    static IntPredicate filled(List<String> slots) { return s -> !HomeModel.keyAt(slots, s).isEmpty(); }

    static List<String> layout(int size, Object... slotThenKey) {
        List<String> slots = new ArrayList<>(Collections.nCopies(size, ""));
        for (int i = 0; i < slotThenKey.length; i += 2)
            HomeModel.setSlot(slots, (Integer) slotThenKey[i], (String) slotThenKey[i + 1]);
        return slots;
    }

    static void write(List<String> slots, String key, int start, CellSpan size) {
        for (int y = 0; y < size.height(); y++) for (int x = 0; x < size.width(); x++)
            HomeModel.setSlot(slots, start + y * COLS + x, key);
    }

    static void homeModel() {
        suite("home: slots", () -> {
            eq(35, PER);
            List<String> slots = new ArrayList<>();
            HomeModel.setSlot(slots, 3, "a");
            eq(List.of("", "", "", "a"), slots);
            HomeModel.setSlot(slots, 1, "b");
            eq(List.of("", "b", "", "a"), slots);
            eq("a", HomeModel.keyAt(slots, 3));
            eq("", HomeModel.keyAt(slots, -1));
            eq("", HomeModel.keyAt(slots, 4));
        });

        suite("home: migrate 4x5 to 5x7", () -> {
            String[] old = new String[46];
            Arrays.fill(old, "");
            old[0] = "a";    // page 0, row 0, col 0
            old[3] = "b";    // page 0, row 0, col 3
            old[4] = "c";    // page 0, row 1, col 0
            old[19] = "d";   // page 0, row 4, col 3
            old[20] = "e";   // page 1, row 0, col 0
            old[27] = "f";   // page 1, row 1, col 3
            old[45] = "g";   // page 2, row 1, col 1
            List<String> slots = HomeModel.migrateSlots(String.join("\n", old), 4, 5);
            eq(layout(0, 0, "a", 3, "b", 5, "c", 23, "d", 35, "e", 43, "f", 76, "g"), slots);
            eq(77, slots.size());
            // Every item keeps its page, row and column.
            for (int s = 0; s < old.length; s++) {
                if (old[s].isEmpty()) continue;
                int to = slots.indexOf(old[s]);
                eq(s / 20, to / PER);
                eq(s % 20 / 4, to % PER / COLS);
                eq(s % 4, to % COLS);
            }
            eq(slots, HomeModel.migrateSlots(String.join("\n", slots), COLS, ROWS));   // today's grid: unchanged
            eq(List.of(), HomeModel.migrateSlots("", 4, 5));
            eq(List.of(), HomeModel.migrateSlots(null, 4, 5));
            eq(List.of(), HomeModel.migrateSlots("\n\n\n", 4, 5));
            eq(slots, HomeModel.migrateSlots(String.join("\n", old), 0, 5));    // a broken saved grid: the first one
            eq(slots, HomeModel.migrateSlots(String.join("\n", old), 4, -1));
        });

        suite("home: pages", () -> {
            List<String> slots = layout(0);
            eq(0, HomeModel.usedPages(slots.size(), filled(slots)));
            slots = layout(0, 0, "a", 34, "b");
            eq(1, HomeModel.usedPages(slots.size(), filled(slots)));
            slots = layout(0, 35, "a");
            eq(2, HomeModel.usedPages(slots.size(), filled(slots)));
            slots = layout(200, 70, "a");   // trailing empty slots don't count
            eq(3, HomeModel.usedPages(slots.size(), filled(slots)));
            eq(1, HomeModel.pages(0, 1, false));
            eq(2, HomeModel.pages(0, 2, false));
            eq(2, HomeModel.pages(1, 1, true));
            eq(2, HomeModel.pages(1, 2, true));
            eq(4, HomeModel.pages(3, 2, false));
            eq(4, HomeModel.pages(2, 2, true));
            eq(3, HomeModel.pages(3, 1, false));
            eq(2, HomeModel.clampScrollOnResize(3f, 2, 4));   // unfolding on page 3: the pair 2, 3
            eq(0, HomeModel.clampScrollOnResize(3f, 2, 2));
            eq(1, HomeModel.clampScrollOnResize(1.7f, 1, 5));
            eq(4, HomeModel.clampScrollOnResize(9f, 1, 5));
        });

        suite("home: RTL geometry, folded", () -> roundTrip(1, 1080f, 2100f));
        suite("home: RTL geometry, unfolded", () -> roundTrip(2, 2208f, 1700f));

        suite("home: slotAt bounds", () -> {
            float pw = 1000, cw = 200, ch = 100;
            eq(-1, HomeModel.slotAt(-1, 50, 1000, 1, 0, pw, cw, ch, 1));
            eq(-1, HomeModel.slotAt(1000, 50, 1000, 1, 0, pw, cw, ch, 1));
            eq(-1, HomeModel.slotAt(500, -1, 1000, 1, 0, pw, cw, ch, 1));
            eq(-1, HomeModel.slotAt(500, 700, 1000, 1, 0, pw, cw, ch, 1));   // the dots
            eq(34, HomeModel.slotAt(999, 699, 1000, 1, 0, pw, cw, ch, 1));
            eq(0, HomeModel.slotAt(0, 0, 1000, 1, 0, pw, cw, ch, 1));
            eq(-1, HomeModel.slotAt(500, 50, 1000, 1, 0, 0, 0, 0, 1));       // before the first layout
            eq(-1, HomeModel.slotAt(500, 50, 1000, 1, 0, pw, cw, 0, 1));
            eq(-1, HomeModel.slotAt(500, 50, 2000, 2, 0, pw, cw, ch, 1));    // left pane, but no second page
            eq(PER + 2, HomeModel.slotAt(500, 50, 2000, 2, 0, pw, cw, ch, 2));
            eq(2, HomeModel.slotAt(1500, 50, 2000, 2, 0, pw, cw, ch, 2));     // the first page is on the right
        });

        suite("home: fling snap", () -> {
            eq(1, HomeModel.flingSnapPage(1.4f, 0, 300, 1));
            eq(2, HomeModel.flingSnapPage(1.6f, 0, 300, 1));
            eq(1, HomeModel.flingSnapPage(1.4f, 299, 300, 1));       // just under a fling: nearest
            eq(2, HomeModel.flingSnapPage(1.4f, 300, 300, 1));       // pulled right: one further
            eq(1, HomeModel.flingSnapPage(1.6f, -300, 300, 1));
            eq(3, HomeModel.flingSnapPage(3f, 900, 300, 1));         // already settled
            eq(2, HomeModel.flingSnapPage(1.2f, 0, 300, 2));
            eq(0, HomeModel.flingSnapPage(0.9f, 0, 300, 2));
            eq(0, HomeModel.flingSnapPage(1.2f, -400, 300, 2));
            eq(2, HomeModel.flingSnapPage(0.2f, 400, 300, 2));
            eq(2, HomeModel.flingSnapPage(1f, 0, 300, 2));           // halfway rounds up
        });

        suite("home: firstFree", () -> {
            List<String> slots = layout(0, 0, "a", 1, "b", 3, "c");
            eq(2, HomeModel.firstFree(0, filled(slots)));
            eq(4, HomeModel.firstFree(3, filled(slots)));
            eq(35, HomeModel.firstFree(35, filled(slots)));   // past the end
        });

        suite("home: dropApp", () -> {
            List<String> slots = layout(0, 0, "a", 1, "b");
            check(HomeModel.dropApp(slots, 0, "a", 1, "b", false, filled(slots)), "swap");
            eq(List.of("b", "a"), slots);

            check(HomeModel.dropApp(slots, 1, "a", 7, null, false, filled(slots)), "empty drop");
            eq(layout(0, 0, "b", 7, "a"), slots);

            check(HomeModel.dropApp(slots, -1, "c", 3, null, false, filled(slots)), "from search onto an empty cell");
            eq(layout(0, 0, "b", 3, "c", 7, "a"), slots);

            check(HomeModel.dropApp(slots, -1, "d", 3, "c", false, filled(slots)), "from search onto an app: spill");
            eq(layout(0, 0, "b", 1, "d", 3, "c", 7, "a"), slots);

            HomeModel.setSlot(slots, 36, "e");
            check(HomeModel.dropApp(slots, -1, "f", 36, "e", false, filled(slots)), "spill stays on that page");
            eq("f", slots.get(35));
            eq("e", slots.get(36));

            List<String> before = new ArrayList<>(slots);
            check(!HomeModel.dropApp(slots, 7, "a", 7, "a", false, filled(slots)), "onto itself");
            check(!HomeModel.dropApp(slots, 7, "a", -1, null, false, filled(slots)), "off the grid");
            check(!HomeModel.dropApp(slots, 7, "a", 20, null, true, filled(slots)), "onto a widget");
            eq(before, slots);

            List<String> full = new ArrayList<>(Collections.nCopies(PER, "x"));   // a full page spills to the next
            check(HomeModel.dropApp(full, -1, "y", 4, "x", false, filled(full)), "full page");
            eq(PER, full.indexOf("y"));
        });

        suite("home: footprint", () -> {
            List<String> slots = layout(0, 0, "app");
            write(slots, "widget:1", 6, new CellSpan(2, 3));
            write(slots, "widget:2", PER + 30, new CellSpan(5, 1));
            eq(new CellSpan(2, 3), HomeModel.footprint(slots, 6));
            eq(new CellSpan(5, 1), HomeModel.footprint(slots, PER + 30));
            eq(new CellSpan(1, 1), HomeModel.footprint(slots, 0));
            eq(null, HomeModel.footprint(slots, 1));
            eq(null, HomeModel.footprint(slots, -1));
            eq(null, HomeModel.footprint(slots, slots.size()));
            eq(null, HomeModel.footprint(new ArrayList<>(), 0));
        });

        suite("home: span", () -> {
            eq(3, HomeModel.span(3, 0, 100f, COLS));
            eq(3, HomeModel.span(0, 250, 100f, COLS));     // from the minimum size
            eq(2, HomeModel.span(0, 200, 100f, COLS));
            eq(1, HomeModel.span(0, 0, 100f, COLS));
            eq(5, HomeModel.span(9, 0, 100f, COLS));
            eq(7, HomeModel.span(-1, 5000, 100f, ROWS));
        });

        suite("home: widgetFits", () -> {
            List<String> slots = layout(0, 12, "app");
            write(slots, "widget:1", 20, new CellSpan(2, 2));   // cells 20, 21, 25, 26
            IntPredicate occ = filled(slots);
            CellSpan two = new CellSpan(2, 2);
            check(HomeModel.widgetFits(slots, 0, two, null, occ), "free");
            check(!HomeModel.widgetFits(slots, 6, two, null, occ), "over an app");
            check(!HomeModel.widgetFits(slots, 21, two, null, occ), "over a widget");
            check(HomeModel.widgetFits(slots, 21, two, "widget:1", occ), "over itself");
            check(!HomeModel.widgetFits(slots, 11, two, "widget:1", occ), "over an app, moving");
            check(!HomeModel.widgetFits(slots, 4, two, null, occ), "past the right edge");
            check(!HomeModel.widgetFits(slots, 30, two, null, occ), "past the bottom");
            check(HomeModel.widgetFits(slots, 28, two, null, occ), "bottom right corner");
            check(HomeModel.widgetFits(slots, PER + 28, two, null, occ), "a page with no slots yet");
            check(!HomeModel.widgetFits(slots, -1, two, null, occ), "negative");
            check(!HomeModel.widgetFits(slots, 0, new CellSpan(0, 1), null, occ), "no width");
            check(!HomeModel.widgetFits(slots, 0, new CellSpan(1, 0), null, occ), "no height");
            check(HomeModel.widgetFits(layout(0), 0, new CellSpan(COLS, ROWS), null, s -> false), "a whole page");
            check(!HomeModel.widgetFits(layout(0), 0, new CellSpan(COLS + 1, 1), null, s -> false), "too wide");
        });

        suite("home: widgetStart", () -> {
            List<String> slots = layout(0);
            CellSpan one = new CellSpan(1, 1), two = new CellSpan(2, 2);
            eq(12, HomeModel.widgetStart(slots, 12, two, 1, filled(slots)));
            eq(13, HomeModel.widgetStart(slots, 14, two, 1, filled(slots)));    // kept on the page: a column left
            eq(28, HomeModel.widgetStart(slots, 34, two, 1, filled(slots)));    // and a row up
            eq(0, HomeModel.widgetStart(slots, 23, new CellSpan(COLS, ROWS), 1, filled(slots)));

            slots = layout(0, 12, "app");
            eq(7, HomeModel.widgetStart(slots, 12, one, 1, filled(slots)));     // nearest: the first at distance 1
            slots = layout(0, 12, "a", 7, "b", 11, "c");
            eq(13, HomeModel.widgetStart(slots, 12, one, 1, filled(slots)));
            slots = layout(0, 12, "a", 7, "b", 11, "c", 13, "d", 17, "e");
            eq(2, HomeModel.widgetStart(slots, 12, one, 1, filled(slots)));     // distance 2, straight up
            slots = layout(0, 12, "a");
            eq(13, HomeModel.widgetStart(slots, 12, two, 1, filled(slots)));    // a 2x2 clear of slot 12

            List<String> full = new ArrayList<>(Collections.nCopies(PER, "x"));
            eq(-1, HomeModel.widgetStart(full, 12, one, 1, filled(full)));      // no new page is made for it
            eq(PER + 12, HomeModel.widgetStart(full, 12, one, 2, filled(full)));   // the same cell a page on
            eq(PER + 13, HomeModel.widgetStart(full, 14, two, 2, filled(full)));

            List<String> second = layout(0);                                     // wraps from the last page
            for (int s = PER; s < 2 * PER; s++) HomeModel.setSlot(second, s, "x");
            eq(12, HomeModel.widgetStart(second, PER + 12, one, 2, filled(second)));
            HomeModel.setSlot(second, PER + 3, "");
            eq(PER + 3, HomeModel.widgetStart(second, PER + 12, one, 2, filled(second)));   // its own page first
            eq(0, HomeModel.widgetStart(second, PER + 12, two, 2, filled(second)) / PER);

            List<String> both = new ArrayList<>(Collections.nCopies(2 * PER, "x"));
            eq(-1, HomeModel.widgetStart(both, 12, one, 2, filled(both)));
            eq(2 * PER + 12, HomeModel.widgetStart(both, 12, one, 3, filled(both)));
            both.set(40, "");
            eq(-1, HomeModel.widgetStart(both, 12, two, 2, filled(both)));      // one free cell is no 2x2

            eq(-1, HomeModel.widgetStart(slots, 12, new CellSpan(COLS + 1, 1), 1, filled(slots)));
            eq(-1, HomeModel.widgetStart(slots, 12, new CellSpan(1, ROWS + 1), 1, filled(slots)));
            eq(-1, HomeModel.widgetStart(slots, 12, one, 0, filled(slots)));
            eq(-1, HomeModel.widgetStart(slots, -1, one, 1, filled(slots)));
            eq(5, HomeModel.widgetStart(layout(0), 4 * PER + 5, one, 2, s -> false));   // a slot past the pages
        });

        suite("home: widgetTarget", () -> {
            float pw = 1000, cw = 200, ch = 100;
            CellSpan two = new CellSpan(2, 2);
            eq(6, HomeModel.widgetTarget(310, 120, 100, 30, two, 1000, 1, 0, pw, cw, ch, 1));   // snaps to 1, 1
            eq(3, HomeModel.widgetTarget(990, 20, 0, 0, two, 1000, 1, 0, pw, cw, ch, 1));       // right edge
            eq(0, HomeModel.widgetTarget(5, 20, 150, 0, two, 1000, 1, 0, pw, cw, ch, 1));       // left edge
            eq(2, HomeModel.widgetTarget(410, 10, 0, 90, two, 1000, 1, 0, pw, cw, ch, 1));      // top edge
            eq(27, HomeModel.widgetTarget(410, 690, 0, 0, two, 1000, 1, 0, pw, cw, ch, 1));     // bottom edge
            eq(28, HomeModel.widgetTarget(999, 699, 0, 0, two, 1000, 1, 0, pw, cw, ch, 1));     // the corner
            eq(0, HomeModel.widgetTarget(999, 699, 0, 0, new CellSpan(COLS, ROWS), 1000, 1, 0, pw, cw, ch, 1));
            eq(-1, HomeModel.widgetTarget(500, 700, 0, 0, two, 1000, 1, 0, pw, cw, ch, 1));     // over the dots
            eq(-1, HomeModel.widgetTarget(-1, 20, 0, 0, two, 1000, 1, 0, pw, cw, ch, 1));
            // Unfolded: stays on the page under the finger, even grabbed by its far side.
            eq(PER, HomeModel.widgetTarget(90, 20, 0, 0, two, 2000, 2, 0, pw, cw, ch, 2));
            eq(PER + 3, HomeModel.widgetTarget(990, 20, 0, 0, two, 2000, 2, 0, pw, cw, ch, 2));
            eq(0, HomeModel.widgetTarget(1010, 20, 300, 0, two, 2000, 2, 0, pw, cw, ch, 2));
            eq(-1, HomeModel.widgetTarget(90, 20, 0, 0, two, 2000, 2, 2, pw, cw, ch, 2));       // no page 3
        });

        suite("home: reconcileWidgets", () -> {
            List<String> slots = new ArrayList<>(List.of("app/.Main", "widget:1", "widget:1", "widget:2", "widget:3",
                    "widget:xyz", "", "widget:9", "widget:5", "widget:07", "widget:99999999999"));
            int[] host = {1, 2, 4, 5, 7};
            HomeModel.WidgetCleanup c = HomeModel.reconcileWidgets(slots, host, 5, id -> id != 2);
            eq(List.of(1, 5), c.validToShow());
            eq(List.of(2, 4, 7), c.orphanIdsToDelete());   // no provider; not on home; only misspelt on home
            check(c.slotsModified(), "scrubbed");
            eq(List.of("app/.Main", "widget:1", "widget:1", "", "", "", "", "", "widget:5", "", ""), slots);

            c = HomeModel.reconcileWidgets(slots, new int[]{1, 5}, 5, id -> true);   // nothing left to do
            eq(List.of(1, 5), c.validToShow());
            eq(List.of(), c.orphanIdsToDelete());
            check(!c.slotsModified(), "clean");

            c = HomeModel.reconcileWidgets(slots, new int[]{1, 5}, 0, id -> id == 1);   // setup was abandoned
            eq(List.of(1), c.validToShow());
            eq(List.of(5), c.orphanIdsToDelete());
            check(c.slotsModified() && !slots.contains("widget:5"), "pending no more");

            c = HomeModel.reconcileWidgets(slots, new int[0], 0, id -> true);   // the host lost everything
            eq(List.of(), c.validToShow());
            check(c.slotsModified(), "scrubbed");
            eq(List.of("app/.Main"), slots.stream().filter(k -> !k.isEmpty()).toList());

            c = HomeModel.reconcileWidgets(new ArrayList<>(), new int[]{3, 3}, 3, id -> false);
            eq(List.of(), c.orphanIdsToDelete());   // still waiting on its setup screen
        });

        suite("home: fuzz, placement keeps items apart", Test::fuzzHome);
    }

    /** Every cell of pages 0..5, at whole and fractional scroll offsets: its centre maps back to it if on screen. */
    static void roundTrip(int panes, float width, float height) {
        float pw = width / panes, cw = pw / COLS, ch = height / ROWS;
        int pages = 6;
        near((panes - 1) * pw, HomeModel.pageX(0, panes, 0, pw));   // the first page is on the right
        for (float scroll : new float[]{0, .25f, .5f, 1, 1.9f, 2.75f, 4, 4.5f, 5}) {
            int seen = 0;
            for (int s = 0; s < pages * PER; s++) {
                int page = s / PER, row = s % PER / COLS, col = s % COLS;
                float x = HomeModel.cellX(s, panes, scroll, pw, cw), y = HomeModel.cellY(s, ch);
                near((panes - 1 - page + scroll) * pw + col * cw, x);
                near(row * ch, y);
                near(HomeModel.pageX(page, panes, scroll, pw) + col * cw, x);
                if (page > 0) near(pw, HomeModel.cellX(s - PER, panes, scroll, pw, cw) - x);   // the next is to the left
                float mx = x + cw / 2, my = y + ch / 2;
                boolean visible = mx >= 0 && mx < width;
                eq(visible ? s : -1, HomeModel.slotAt(mx, my, width, panes, scroll, pw, cw, ch, pages));
                if (visible) {
                    seen++;
                    for (float fx : new float[]{.1f, .9f}) for (float fy : new float[]{.1f, .9f}) {
                        float px = x + fx * cw, py = y + fy * ch;
                        if (px >= 0 && px < width)
                            eq(s, HomeModel.slotAt(px, py, width, panes, scroll, pw, cw, ch, pages));
                    }
                    // A 1x1 widget held by its middle targets the cell it is over.
                    eq(s, HomeModel.widgetTarget(mx, my, cw / 2, ch / 2, new CellSpan(1, 1), width, panes, scroll,
                            pw, cw, ch, pages));
                }
                eq(-1, HomeModel.slotAt(mx, my, width, panes, scroll, pw, cw, ch, page));   // its page doesn't exist
            }
            // Settled on existing pages, every pane is full. Pages past the last one scroll in empty.
            check(seen > 0 && seen <= (panes + 1) * PER, "cells on screen: " + seen);
            if (scroll == (int) scroll && scroll + panes <= pages) eq(panes * PER, seen);
        }
    }

    static void fuzzHome() {
        Random r = new Random(0x5eedL);
        List<String> slots = new ArrayList<>();
        Set<String> apps = new HashSet<>();
        Map<String, CellSpan> widgets = new HashMap<>();
        IntPredicate occ = filled(slots);
        float pw = 1000, cw = pw / COLS, ch = 100;
        int next = 0, placed = 0, moved = 0, swapped = 0, noRoom = 0;
        for (int step = 0; step < 500; step++) {
            int panes = 1 + r.nextInt(2);
            float width = panes * pw;
            int used = HomeModel.usedPages(slots.size(), occ);
            int pages = HomeModel.pages(used, panes, true);   // while dragging
            float scroll = r.nextInt(pages - panes + 1) + (r.nextInt(4) == 0 ? r.nextFloat() * .5f : 0);
            float x = r.nextFloat() * width, y = r.nextFloat() * ROWS * ch;
            switch (r.nextInt(8)) {
                case 0 -> {   // "Add to home"
                    String key = "app:" + next++;
                    HomeModel.setSlot(slots, HomeModel.firstFree(r.nextInt(Math.max(1, used)) * PER, occ), key);
                    apps.add(key);
                }
                case 1 -> {   // dragged from search
                    String key = "app:" + next++;
                    int to = HomeModel.slotAt(x, y, width, panes, scroll, pw, cw, ch, pages);
                    String there = HomeModel.keyAt(slots, to);
                    if (HomeModel.dropApp(slots, -1, key, to, apps.contains(there) ? there : null,
                            widgets.containsKey(there), occ)) apps.add(key);
                }
                case 2, 3 -> {   // a new widget, mostly small
                    CellSpan size = r.nextInt(5) == 0 ? new CellSpan(1 + r.nextInt(COLS), 1 + r.nextInt(ROWS))
                            : new CellSpan(1 + r.nextInt(3), 1 + r.nextInt(3));
                    int count = HomeModel.pages(used, panes, false);
                    int slot = r.nextInt(count * PER);
                    int start = HomeModel.widgetStart(slots, slot, size, count, occ);
                    checkStart(slots, slot, size, count, start, occ);
                    if (start < 0) { noRoom++; break; }
                    String key = "widget:" + next++;
                    write(slots, key, start, size);
                    widgets.put(key, size);
                    placed++;
                }
                case 4, 5 -> {   // move a widget
                    if (widgets.isEmpty()) break;
                    String key = pick(r, widgets.keySet());
                    int from = slots.indexOf(key);
                    CellSpan size = HomeModel.footprint(slots, from);
                    eq(widgets.get(key), size);
                    float grabX = r.nextFloat() * size.width() * cw, grabY = r.nextFloat() * size.height() * ch;
                    int to = HomeModel.widgetTarget(x, y, grabX, grabY, size, width, panes, scroll, pw, cw, ch, pages);
                    if (to >= 0) {   // always entirely on the page under the finger
                        eq(HomeModel.slotAt(x, y, width, panes, scroll, pw, cw, ch, pages) / PER, to / PER);
                        check(to % COLS + size.width() <= COLS && to % PER / COLS + size.height() <= ROWS, "on its page");
                    }
                    if (to < 0 || to == from || !HomeModel.widgetFits(slots, to, size, key, occ)) break;
                    Collections.replaceAll(slots, key, "");
                    write(slots, key, to, size);
                    moved++;
                }
                case 6 -> {   // move an app: onto an empty cell, or swap
                    if (apps.isEmpty()) break;
                    String key = pick(r, apps);
                    int to = HomeModel.slotAt(x, y, width, panes, scroll, pw, cw, ch, pages);
                    String there = HomeModel.keyAt(slots, to);
                    boolean swap = apps.contains(there);
                    if (HomeModel.dropApp(slots, slots.indexOf(key), key, to, swap ? there : null,
                            widgets.containsKey(there), occ) && swap) swapped++;
                }
                default -> {   // remove something
                    if (apps.isEmpty() && widgets.isEmpty()) break;
                    boolean app = widgets.isEmpty() || (!apps.isEmpty() && r.nextBoolean());
                    String key = pick(r, app ? apps : widgets.keySet());
                    Collections.replaceAll(slots, key, "");
                    apps.remove(key);
                    widgets.remove(key);
                }
            }
            checkLayout(slots, apps, widgets, occ);
        }
        check(placed > 50 && moved > 10 && swapped > 0, "the fuzzer exercised placing (" + placed + "), moving ("
                + moved + "), swapping (" + swapped + "), no room (" + noRoom + ")");
    }

    static String pick(Random r, Set<String> keys) {
        List<String> sorted = new ArrayList<>(keys);
        Collections.sort(sorted);   // hash order must not decide the run
        return sorted.get(r.nextInt(sorted.size()));
    }

    /** widgetStart against brute force: the first page in order with room, and nothing nearer on it. */
    static void checkStart(List<String> slots, int slot, CellSpan size, int count, int start, IntPredicate occ) {
        int col = Math.min(slot % COLS, COLS - size.width()), row = Math.min(slot % PER / COLS, ROWS - size.height());
        for (int i = 0; i < count; i++) {
            int page = (slot / PER + i) % count, best = Integer.MAX_VALUE;
            for (int s = page * PER; s < (page + 1) * PER; s++) if (HomeModel.widgetFits(slots, s, size, null, occ))
                best = Math.min(best, Math.abs(s % COLS - col) + Math.abs(s % PER / COLS - row));
            if (best == Integer.MAX_VALUE) continue;
            check(start >= 0 && start / PER == page, "first page with room: " + page + ", got " + start);
            check(HomeModel.widgetFits(slots, start, size, null, occ), "fits");
            eq(best, Math.abs(start % COLS - col) + Math.abs(start % PER / COLS - row));
            return;
        }
        eq(-1, start);
    }

    /** Every app in exactly one cell, every widget a full rectangle on one page, and nothing else on home. */
    static void checkLayout(List<String> slots, Set<String> apps, Map<String, CellSpan> widgets, IntPredicate occ) {
        Map<String, Integer> cells = new LinkedHashMap<>();
        for (String key : slots) if (!key.isEmpty()) cells.merge(key, 1, Integer::sum);
        Set<String> all = new HashSet<>(apps);
        all.addAll(widgets.keySet());
        eq(all, cells.keySet());
        for (String key : apps) eq(1, cells.get(key));
        widgets.forEach((key, size) -> {
            int start = slots.indexOf(key);
            eq(size, HomeModel.footprint(slots, start));
            eq(size.width() * size.height(), cells.get(key));   // no cell lost to another item, none left behind
            check(HomeModel.widgetFits(slots, start, size, key, occ), "on one page, over nothing else");
            for (int y = 0; y < size.height(); y++) for (int x = 0; x < size.width(); x++)
                eq(key, slots.get(start + y * COLS + x));
        });
    }

    // ------------------------------------------------------------------------------------------------ EdgeModel

    static final String HEADER = "ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)\n"
            + "  mRecentsUid=10210\n"
            + "  mRecentsComponent=ComponentInfo{com.google.android.apps.nexuslauncher/com.android.quickstep.RecentsActivity}\n"
            + "  mFreezeTaskListReordering=false\n"
            + "  mFreezeTaskListReorderingPendingTimeout=false\n";

    /** A task as Android 16 dumps it. */
    static String task(int n, String type, String flags, String component) {
        String pkg = component.split("/")[0];
        return "  * Recent #" + n + ": Task{b79a36" + n + " #" + (12 + n) + " type=" + type + " A=10170:" + pkg + "}\n"
                + "    userId=0 effectiveUid=u0a170 mCallingUid=u0a210 mUserSetupComplete=true mCallingPackage=app.uchikado mCallingFeatureId=null\n"
                + "    affinity=10170:" + pkg + "\n"
                + "    intent={act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] flg=" + flags
                + " cmp=" + component + "}\n"
                + "    mActivityComponent=" + component + "\n"
                + "    autoRemoveRecents=false isPersistable=true activityType=1\n"
                + "    rootWasReset=true mNeverRelinquishIdentity=true mReuseTask=false mLockTaskAuth=LOCK_TASK_AUTH_PINNABLE\n"
                + "    Activities=[ActivityRecord{6b1b0b2 u0 " + component + " t" + (12 + n) + "}]\n"
                + "    askedCompatMode=false inRecents=true isAvailable=true\n"
                + "    mRootProcess=ProcessRecord{2d5d2e0 4242:" + pkg + "/u0a170}\n"
                + "    taskId=" + (12 + n) + " rootTaskId=" + (12 + n) + "\n"
                + "    hasChildPipActivity=false\n"
                + "    mHasBeenVisible=true\n"
                + "    mResizeMode=RESIZE_MODE_RESIZEABLE mSupportsPictureInPicture=false isResizeable=true\n"
                + "    lastActiveTime=9001 (inactive for 12s)\n";
    }

    static List<String> packages(String dump) {
        return EdgeModel.parseRecentsDump(dump).stream().map(RecentComponent::packageName).toList();
    }

    static boolean[] apps(int... at) {
        boolean[] occupied = new boolean[PER];
        for (int s : at) occupied[s] = true;
        return occupied;
    }

    static boolean[] allApps() {
        boolean[] occupied = new boolean[PER];
        Arrays.fill(occupied, true);
        return occupied;
    }

    static final List<String> RECENT = List.of("r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7");

    /** A 1080x2400 screen at density 3: 100 px status bar, 50 px navigation bar. */
    static PickerPlan plan(int right, float anchorY, boolean[] occupied, String[] keys, List<String> recent) {
        return EdgeModel.planLayout(0, 0, right, 2400, 0, 100, 0, 50, anchorY, 132, 168, 24, 90, 600, occupied, keys,
                recent);
    }

    static PickerPlan media(int right, float anchorY, boolean[] occupied, int buttons) {
        return EdgeModel.planLayout(0, 0, right, 2400, 0, 100, 0, 50, anchorY, 132, 168, 24, 90, 600, occupied,
                new String[0], RECENT, buttons);
    }

    static List<PickerSlot> mediaSlots(PickerPlan p) {
        return p.slots().stream().filter(s -> s.kind() == EdgeModel.MEDIA).toList();
    }

    static void edgeModel() {
        suite("edge: flag constant", () -> eq(0x00800000, EdgeModel.FLAG_EXCLUDE_FROM_RECENTS));

        suite("edge: stock Android 16 dump", () -> {
            String dump = HEADER
                    + task(0, "standard", "0x10200000", "com.android.chrome/com.google.android.apps.chrome.Main")
                    + task(1, "standard", "0x10200000", "com.google.android.deskclock/com.android.deskclock.DeskClock")
                    + task(2, "home", "0x10000100", "app.uchikado/.Launcher")
                    + task(3, "standard", "0x10000000", "org.mozilla.firefox/.App")
                    + "\n  Visible recent tasks (most recent first):\n"
                    + "    id=13 userId=0 hasTask=true lastActiveTime=9001\n";
            List<RecentComponent> recent = EdgeModel.parseRecentsDump(dump);
            eq(List.of(new RecentComponent("com.google.android.deskclock",
                            "com.google.android.deskclock/com.android.deskclock.DeskClock"),
                    new RecentComponent("org.mozilla.firefox", "org.mozilla.firefox/.App")), recent);
            eq("com.android.deskclock.DeskClock", recent.get(0).className());
            eq("org.mozilla.firefox.App", recent.get(1).className());   // short class names
            eq("", new RecentComponent("a.b", "a.b").className());
            eq(recent, EdgeModel.parseRecentsDump(dump.replace("\n", "\r\n")));
        });

        suite("edge: permission denied", () -> {
            eq(null, EdgeModel.parseRecentsDump(null));
            eq(null, EdgeModel.parseRecentsDump(""));
            eq(null, EdgeModel.parseRecentsDump("Permission Denial: can't dump ActivityManager from from pid=4242, "
                    + "uid=10170 without permission android.permission.DUMP\n"));
            eq(List.of(), EdgeModel.parseRecentsDump(HEADER));   // allowed, but nothing open
            eq(List.of(), EdgeModel.parseRecentsDump("ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)"));
        });

        suite("edge: front task excluded", () -> {
            eq(List.of(), packages(HEADER + task(0, "standard", "0x10200000", "a.front/.Main")));
            eq(List.of("b.back"), packages(HEADER + task(0, "standard", "0x10200000", "a.front/.Main")
                    + task(1, "standard", "0x10200000", "b.back/.Main")));
            // On home, #0 is the launcher itself; #10 is not #0.
            eq(List.of("b.back", "c.old"), packages(HEADER + task(0, "home", "0x10000100", "app.uchikado/.Launcher")
                    + task(1, "standard", "0x10200000", "b.back/.Main")
                    + task(10, "standard", "0x10200000", "c.old/.Main")));
        });

        suite("edge: only standard tasks", () -> {
            String front = task(0, "standard", "0x10200000", "a.front/.Main");
            eq(List.of("d.app"), packages(HEADER + front
                    + task(1, "home", "0x10000100", "b.home/.Launcher")
                    + task(2, "recents", "0x10804000", "c.recents/.RecentsActivity")
                    + task(3, "standard", "0x10200000", "d.app/.Main")
                    + task(4, "undefined", "0x10200000", "e.undefined/.Main")
                    + task(5, "assistant", "0x10200000", "f.assistant/.Main")
                    + task(6, "standardish", "0x10200000", "g.other/.Main")));
            // Other builds may end or separate the token differently.
            eq(List.of("b.app", "c.app"), packages(HEADER + front
                    + "  * Recent #1: Task{1 #13 A=10170:b.app type=standard}\n    mActivityComponent=b.app/.Main\n"
                    + "  * Recent #2: Task{2 #14 type=standard, A=10170:c.app}\n    mActivityComponent=c.app/.Main\n"
                    + "  * Recent #3: Task{3 #15 mtype=standard A=10170:d.app}\n    mActivityComponent=d.app/.Main\n"));
        });

        suite("edge: excluded from recents", () -> {
            String front = task(0, "standard", "0x10200000", "a.front/.Main");
            eq(List.of("c.shown", "e.shown"), packages(HEADER + front
                    + task(1, "standard", "0x10800000", "b.hidden/.Main")
                    + task(2, "standard", "0x10000000", "c.shown/.Main")
                    + task(3, "standard", "0x00800000", "d.hidden/.Main")
                    + task(4, "standard", "0x107fffff", "e.shown/.Main")
                    + task(5, "standard", "0x10A04000", "f.hidden/.Main")));
            // The flag doesn't carry over to the next task, nor to one whose intent has no flags.
            eq(List.of("c.shown", "d.shown"), packages(HEADER + front
                    + task(1, "standard", "0x10800000", "b.hidden/.Main")
                    + "  * Recent #2: Task{2 #14 type=standard A=10170:c.shown}\n    mActivityComponent=c.shown/.Main\n"
                    + "  * Recent #3: Task{3 #15 type=standard A=10170:d.shown}\n"
                    + "    intent={act=android.intent.action.MAIN cmp=d.shown/.Main}\n"
                    + "    mActivityComponent=d.shown/.Main\n"));
            // Flags as the only or the last part of the intent.
            eq(List.of(), packages(HEADER + front
                    + "  * Recent #1: Task{1 #13 type=standard A=10170:b.hidden}\n    intent={flg=0x800000}\n"
                    + "    mActivityComponent=b.hidden/.Main\n"
                    + "  * Recent #2: Task{2 #14 type=standard A=10170:c.hidden}\n    intent={act=x flg=0x10800000}\n"
                    + "    mActivityComponent=c.hidden/.Main\n"));
        });

        suite("edge: malformed dumps never throw", () -> {
            String front = task(0, "standard", "0x10200000", "a.front/.Main");
            eq(List.of("b.zzz", "c.empty", "d.huge", "f.junk", "g.minus"), packages(HEADER + front
                    + task(1, "standard", "0xZZZ", "b.zzz/.Main")
                    + task(2, "standard", "0x", "c.empty/.Main")
                    + task(3, "standard", "0xFFFFFFFFFFFFFFFFFFFFFFFF10000000", "d.huge/.Main")
                    + task(4, "standard", "0xFFFFFFFFFFFFFFFFFFFFFFFF10800000", "e.hugehidden/.Main")
                    + task(5, "standard", "0x108000zz", "f.junk/.Main")
                    + task(6, "standard", "0x-800000", "g.minus/.Main")));
            // No slash, nothing at all, or no package: at most a package to look up.
            eq(List.of("b.noslash", "f.ok", "g.trailing"), packages(HEADER + front
                    + "  * Recent #1: Task{1 #13 type=standard A=10170:b.noslash}\n    mActivityComponent=b.noslash\n"
                    + "  * Recent #2: Task{2 #14 type=standard A=10170:c}\n    mActivityComponent=\n"
                    + "  * Recent #3: Task{3 #15 type=standard A=10170:d}\n    mActivityComponent=/.Main\n"
                    + "  * Recent #4: Task{4 #16 type=standard A=10170:e}\n    mActivityComponent=null\n"
                    + "  * Recent #5: Task{5 #17 type=standard A=10170:f.ok}\n    mActivityComponent=f.ok/.Main extra\n"
                    + "  * Recent #6: Task{6 #18 type=standard A=10170:g.trailing}\n    mActivityComponent=g.trailing/\n"
                    + "  * Recent #: Task{}\n    intent={\n    mActivityComponent\n"
                    + "  * Recent #99999999999999999999: Task{7 type=standard}\n  intent={ flg=0x }\n"
                    + "  * Recent #x: type=standard\n"));
            eq(List.of(), EdgeModel.parseRecentsDump("RECENT TASKS\n* Recent #\n* Recent #0\nintent={\n\n\nflg=0x\n"));
            // Every prefix of a real dump, as if cut off mid-line.
            String dump = HEADER + front + task(1, "standard", "0x10800000", "b.hidden/.Main")
                    + task(2, "standard", "0x10000000", "c.shown/.Main");
            for (int end = 0; end <= dump.length(); end++) {
                List<RecentComponent> recent = EdgeModel.parseRecentsDump(dump.substring(0, end));
                check(recent == null || recent.size() <= 1, "cut at " + end + ": " + recent);
            }
            Random r = new Random(0x5eedL);   // and random damage
            for (int i = 0; i < 2000; i++) {
                StringBuilder b = new StringBuilder(dump);
                for (int n = 1 + r.nextInt(6); n > 0; n--) {
                    int at = r.nextInt(b.length());
                    if (r.nextBoolean()) b.setCharAt(at, "x/=# {}\n0:f".charAt(r.nextInt(11)));
                    else b.delete(at, Math.min(b.length(), at + r.nextInt(40)));
                }
                List<RecentComponent> recent = EdgeModel.parseRecentsDump(b.toString());
                if (recent != null) for (RecentComponent c : recent) check(!c.packageName().isEmpty(), "a package");
            }
        });

        suite("edge: one entry per app, newest first", () -> {
            String dump = HEADER + task(0, "standard", "0x10200000", "a.front/.Main")
                    + task(1, "standard", "0x10200000", "c.app/.Main")
                    + task(2, "standard", "0x10200000", "b.app/.Main")
                    + task(3, "standard", "0x10200000", "c.app/.Settings")    // a second task of the same app
                    + task(4, "standard", "0x10200000", "a.front/.Other")     // and one of the app on screen
                    + task(5, "standard", "0x10800000", "b.app/.Hidden")
                    + task(6, "standard", "0x10200000", "d.app/.Main");
            eq(List.of(new RecentComponent("c.app", "c.app/.Main"), new RecentComponent("b.app", "b.app/.Main"),
                    new RecentComponent("a.front", "a.front/.Other"), new RecentComponent("d.app", "d.app/.Main")),
                    EdgeModel.parseRecentsDump(dump));
        });

        suite("edge: layout, empty home page", () -> {
            PickerPlan p = plan(1080, 1200, apps(), new String[0], RECENT);
            near(972, p.cx());
            near(1200, p.cy());
            near(124, p.top());
            near(24, p.left());
            near(168, p.pitch());
            near(168 * .82f, p.size());
            check(p.homeFits(), "nothing to fit");
            near(972 - 168 - 600, p.glowTo());
            eq(5, p.slots().size());   // as many as fit under the status bar
            for (int i = 0; i < 5; i++) {
                eq(new PickerSlot(i, EdgeModel.RECENT, 972, 984 - 168 * i, 168), p.slots().get(i));
                check(p.slots().get(i).y() - 84 >= p.top(), "under the top");
            }
            eq(List.of(), plan(1080, 1200, null, null, null).slots());        // no permission, nothing on home
            eq(2, plan(1080, 1200, apps(), null, RECENT.subList(0, 2)).slots().size());
            near(0, plan(400, 1200, apps(), null, RECENT).glowTo());          // never past the screen's left
        });

        suite("edge: layout, compaction to the used rows and columns", () -> {
            String[] keys = new String[PER];
            Arrays.fill(keys, "");
            keys[7] = "r1";            // row 1, col 2: also a recent app
            keys[13] = "home";         // row 2, col 3
            keys[20] = "widget:4";     // widgets take no part in the grid, but a key is a key
            PickerPlan p = plan(1080, 1200, apps(7, 13), keys, RECENT);
            near(168, p.pitch());
            check(p.homeFits(), "fits");
            List<PickerSlot> recents = p.slots().stream().filter(PickerSlot::isRecent).toList();
            eq(List.of(0, 2, 3, 4, 5), recents.stream().map(PickerSlot::sourceIndex).toList());   // r1 is below
            near(984, recents.get(0).y());
            near(984 - 168, recents.get(1).y());   // no gap where r1 was skipped
            List<PickerSlot> home = p.slots().stream().filter(s -> !s.isRecent()).toList();
            eq(List.of(new PickerSlot(7, EdgeModel.HOME, 972 - 168, 1200 + 132 + 84, 168),
                    new PickerSlot(13, EdgeModel.HOME, 972, 1200 + 132 + 84 + 168, 168)), home);
            near(972 - 1.5f * 168 - 600, p.glowTo());
            eq(p.slots().size() - 2, p.slots().indexOf(home.get(0)));   // recents first, then home in slot order

            PickerPlan one = plan(1080, 1200, apps(34), keys, List.of());   // a single app: right under the row
            eq(List.of(new PickerSlot(34, EdgeModel.HOME, 972, 1200 + 132 + 84, 168)), one.slots());
        });

        suite("edge: layout, near the top bezel", () -> {
            PickerPlan p = plan(1080, 300, allApps(), new String[0], RECENT);
            near(168, p.pitch());      // the whole first page fits below, full size
            check(p.homeFits(), "fits");
            eq(PER, p.slots().size()); // and there is no room for recents above
            check(p.slots().stream().noneMatch(PickerSlot::isRecent), "no recents");
            eq(new PickerSlot(0, EdgeModel.HOME, 972 - 4 * 168, 300 + 132 + 84, 168), p.slots().get(0));
            eq(new PickerSlot(34, EdgeModel.HOME, 972, 300 + 132 + 6.5f * 168, 168), p.slots().get(34));
            near(0, p.glowTo());   // the tint reaches the left of the screen

            PickerPlan just = plan(1080, 124 + 168 + 132, apps(), null, RECENT);   // room for exactly one
            eq(1, just.slots().size());
            near(124 + 84, just.slots().get(0).y());
            eq(0, plan(1080, 124 + 168 + 131, apps(), null, RECENT).slots().size());
        });

        suite("edge: layout, rim constraints", () -> {
            float bottom = 2400 - 50 - 24;
            PickerPlan p = plan(1080, 1400, allApps(), new String[0], RECENT);   // squeezed by the bottom
            near((bottom - 1400 - 132) / 7, p.pitch());
            near(p.pitch() * .82f, p.size());
            check(p.homeFits() && p.pitch() < 168 && p.pitch() >= 90, "shrunk to fit");
            for (PickerSlot s : p.slots()) {
                eq(s.isRecent() ? 168f : p.pitch(), s.pitch());
                check(s.y() + s.pitch() / 2 <= bottom + .01f && s.y() - s.pitch() / 2 >= p.top() - .01f, "inside: " + s);
                check(s.x() - s.pitch() / 2 >= p.left() - .01f && s.x() <= p.cx(), "inside: " + s);
            }
            eq(PER, (int) p.slots().stream().filter(s -> !s.isRecent()).count());

            PickerPlan narrow = plan(600, 600, allApps(), new String[0], RECENT);   // squeezed by the left
            near((492 - 24) / 4.5f, narrow.pitch());
            check(narrow.homeFits(), "fits");
            PickerSlot leftmost = narrow.slots().stream().filter(s -> !s.isRecent()).findFirst().orElseThrow();
            near(narrow.left(), leftmost.x() - leftmost.pitch() / 2);
        });

        suite("edge: layout, near the bottom bezel", () -> {
            PickerPlan p = plan(1080, 2100, allApps(), new String[0], RECENT);
            check(!p.homeFits() && p.pitch() < 90, "too small to use: " + p.pitch());
            near(168 * .82f, p.size());   // recents keep their full size
            eq(8, p.slots().size());
            check(p.slots().stream().allMatch(PickerSlot::isRecent), "recents only");
            near(2100 - 132 - 84, p.slots().get(0).y());
            near(972 - 168 - 600, p.glowTo());

            PickerPlan below = plan(1080, 2390, allApps(), new String[0], RECENT);   // under the safe area
            check(!below.homeFits() && below.pitch() < 0, "no room at all");
            check(below.slots().stream().allMatch(PickerSlot::isRecent), "recents only");

            PickerPlan few = plan(1080, 2100, apps(2, 3), new String[0], RECENT);    // one row still fits
            check(few.homeFits(), "one row");
            near(2400 - 50 - 24 - 2100 - 132, few.pitch());
        });

        suite("edge: hitSlot", () -> {
            PickerPlan p = plan(1080, 1200, apps(7, 13), new String[0], RECENT.subList(0, 2));
            List<PickerSlot> s = p.slots();   // r0, r1, home 7, home 13
            eq(4, s.size());
            eq(0, EdgeModel.hitSlot(s, p.cx(), 972, 984));
            eq(1, EdgeModel.hitSlot(s, p.cx(), 972, 984 - 168));
            eq(0, EdgeModel.hitSlot(s, p.cx(), 1079, 984));        // the margin at the right, up the very edge
            eq(1, EdgeModel.hitSlot(s, p.cx(), 5000, 984 - 85));
            eq(3, EdgeModel.hitSlot(s, p.cx(), 1079, 1200 + 132 + 84 + 168));
            eq(0, EdgeModel.hitSlot(s, p.cx(), 972 - 84, 984 + 84));   // its corner, inclusive
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 85, 984));       // left of the recents
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972, 1200));           // the navigation row
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972, 984 - 168 - 85)); // above the last recent
            eq(2, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 1200 + 132 + 84));
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972, 1200 + 132 + 80));   // the empty cell right of home 7
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 1200 + 132 + 84 + 168));
            eq(-1, EdgeModel.hitSlot(List.of(), 972, 972, 984));
            // A shared border belongs to the first: recents before home, home in slot order.
            eq(0, EdgeModel.hitSlot(s, p.cx(), 972, 984 - 84));
            // Every slot is hit at its own centre, by its own index.
            PickerPlan full = plan(1080, 1400, allApps(), new String[0], RECENT);
            for (int i = 0; i < full.slots().size(); i++)
                eq(i, EdgeModel.hitSlot(full.slots(), full.cx(), full.slots().get(i).x(), full.slots().get(i).y()));
        });

        suite("edge: layout, media card", () -> {
            int both = 1 << EdgeModel.PLAY_PAUSE | 1 << EdgeModel.NEXT;
            PickerPlan p = media(1080, 1200, apps(7, 13), both);
            // 2×2 cells over the home columns 2 and 3, beside the recents, its bottom on the row.
            check(p.hasMedia(), "a card");
            near(972 - 2.5f * 168, p.mediaLeft());
            near(972 - .5f * 168, p.mediaRight());
            near(1200 - 132 - 2 * 168, p.mediaTop());
            near(1200 - 132, p.mediaBottom());
            // Its buttons fill the bottom half, level with the first recent. The whole card opens the player.
            eq(List.of(new PickerSlot(EdgeModel.PLAY_PAUSE, EdgeModel.MEDIA, 972 - 2 * 168, 984, 168),
                    new PickerSlot(EdgeModel.NEXT, EdgeModel.MEDIA, 972 - 168, 984, 168),
                    new PickerSlot(EdgeModel.OPEN, EdgeModel.MEDIA, 972 - 1.5f * 168, 984 - 84, 336)), mediaSlots(p));
            // After the recents and home, which stay where they were.
            PickerPlan without = plan(1080, 1200, apps(7, 13), new String[0], RECENT);
            eq(without.slots(), p.slots().subList(0, p.slots().size() - 3));
            check(!without.hasMedia(), "no card");
            near(972 - 1.5f * 168 - 600, without.glowTo());
            near(0, p.glowTo());
            near(2292 - 2.5f * 168 - 600, media(2400, 1200, apps(), both).glowTo());   // the tint reaches past it
            // The buttons first, then the rest of the card; nothing around it.
            List<PickerSlot> s = p.slots();
            int play = s.size() - 3, next = s.size() - 2, open = s.size() - 1;
            eq(play, EdgeModel.hitSlot(s, p.cx(), 972 - 2 * 168, 984));
            eq(next, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 984));
            eq(play, EdgeModel.hitSlot(s, p.cx(), 972 - 1.5f * 168, 984));        // their shared border: play's
            eq(open, EdgeModel.hitSlot(s, p.cx(), 972 - 2 * 168, 984 - 168));       // the top half
            eq(open, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 984 - 168));
            eq(open, EdgeModel.hitSlot(s, p.cx(), 972 - 2.5f * 168, 984 - 85));     // its left edge
            eq(0, EdgeModel.hitSlot(s, p.cx(), 972 - 84, 984));                     // the border with the recents
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 2.5f * 168 - 1, 984));
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 1.5f * 168, 1200 - 132 - 2 * 168 - 1));
            // Without next: the same card, its right half opens the player.
            PickerPlan alone = media(1080, 1200, apps(), 1 << EdgeModel.PLAY_PAUSE);
            eq(List.of(EdgeModel.PLAY_PAUSE, EdgeModel.OPEN), mediaSlots(alone).stream().map(PickerSlot::sourceIndex)
                    .toList());
            eq(alone.slots().size() - 1, EdgeModel.hitSlot(alone.slots(), alone.cx(), 972 - 168, 984));
            near(p.mediaLeft(), alone.mediaLeft());
            check(!media(1080, 1200, apps(), 0).hasMedia() && mediaSlots(media(1080, 1200, apps(), 0)).isEmpty(),
                    "none");
            // With a full first page too, every app and button is hit at its centre.
            PickerPlan full = media(1080, 1400, allApps(), both | 1 << EdgeModel.OUTPUT);
            eq(4, mediaSlots(full).size());
            for (int i = 0; i < full.slots().size() - 1; i++)
                eq(i, EdgeModel.hitSlot(full.slots(), full.cx(), full.slots().get(i).x(), full.slots().get(i).y()));
        });

        suite("edge: layout, the output card", () -> {
            int all = 1 << EdgeModel.PLAY_PAUSE | 1 << EdgeModel.NEXT | 1 << EdgeModel.OUTPUT;
            PickerPlan p = media(1080, 1200, apps(7, 13), all);
            // Output sits to the right of the cover, above the screenshot position.
            eq(List.of(new PickerSlot(EdgeModel.PLAY_PAUSE, EdgeModel.MEDIA, 972 - 3 * 168, 984, 168),
                    new PickerSlot(EdgeModel.NEXT, EdgeModel.MEDIA, 972 - 2 * 168, 984, 168),
                    new PickerSlot(EdgeModel.OUTPUT, EdgeModel.MEDIA, 972 - 168, 816, 168),
                    new PickerSlot(EdgeModel.OPEN, EdgeModel.MEDIA, 972 - 2.5f * 168, 984 - 84, 336)), mediaSlots(p));
            near(972 - 3.5f * 168, p.mediaLeft());
            near(1200 - 132 - 2 * 168, p.mediaTop());
            List<PickerSlot> s = p.slots();
            int output = s.size() - 2;
            eq(output, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 816));
            eq(output, EdgeModel.hitSlot(s, p.cx(), 972 - 1.5f * 168, 732));
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 984));
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 168, 731));
            eq(-1, EdgeModel.hitSlot(s, p.cx(), 972 - 3.5f * 168 - 1, 984));
            near(2292 - 3.5f * 168 - 600, media(2400, 1200, apps(), all).glowTo());   // the tint reaches past it
            // Without room for a third column: the media card alone.
            eq(List.of(EdgeModel.PLAY_PAUSE, EdgeModel.NEXT, EdgeModel.OPEN),
                    mediaSlots(media(400, 1200, apps(), all)).stream().map(PickerSlot::sourceIndex).toList());
        });

        suite("edge: layout, the screenshot card", () -> {
            int shot = 1 << EdgeModel.SCREENSHOT, all = 1 << EdgeModel.PLAY_PAUSE | 1 << EdgeModel.NEXT
                    | 1 << EdgeModel.OUTPUT | shot;
            // With media: below output, beside the first recent app.
            PickerPlan p = media(1080, 1200, apps(7, 13), all);
            List<PickerSlot> tools = p.slots().stream().filter(t -> t.kind() == EdgeModel.TOOL).toList();
            eq(List.of(new PickerSlot(EdgeModel.SCREENSHOT, EdgeModel.TOOL, 972 - 168, 984, 168)), tools);
            eq(p.slots().indexOf(tools.get(0)), EdgeModel.hitSlot(p.slots(), p.cx(), 972 - 168, 984));
            eq(mediaSlots(media(1080, 1200, apps(7, 13), all & ~shot)), mediaSlots(p));   // the rest stays
            // Without media: beside the first recent app, level with it.
            PickerPlan alone = media(1080, 1200, apps(), shot);
            check(!alone.hasMedia(), "no media card");
            eq(List.of(new PickerSlot(EdgeModel.SCREENSHOT, EdgeModel.TOOL, 972 - 168, 1200 - 132 - 84, 168)),
                    alone.slots().stream().filter(t -> t.kind() == EdgeModel.TOOL).toList());
            near(972 - 84 - 168 - 600, alone.glowTo());
            near(2292 - 84 - 168 - 600, media(2400, 1200, apps(), shot).glowTo());   // the tint reaches past it
            // Too near the top for the media card: the screenshot card alone, beside the recents.
            PickerPlan high = media(1080, 124 + 168 + 132, apps(), all);
            check(!high.hasMedia(), "no room for the media card");
            eq(List.of(EdgeModel.SCREENSHOT), high.slots().stream().filter(t -> t.kind() != EdgeModel.RECENT)
                    .map(PickerSlot::sourceIndex).toList());
            check(media(1080, 124 + 168 + 131, apps(), all).slots().stream()
                    .noneMatch(t -> t.kind() == EdgeModel.TOOL), "nor for it");
            // A player arriving or disappearing cannot move or occlude Screenshot.
            for (int width : new int[] {400, 480, 620, 1080, 2400}) {
                PickerPlan off = media(width, 1200, apps(), shot);
                PickerPlan on = media(width, 1200, apps(), all);
                PickerSlot fixed = off.slots().stream().filter(t -> t.kind() == EdgeModel.TOOL).findFirst().orElseThrow();
                eq(fixed, on.slots().get(EdgeModel.hitSlot(on.slots(), on.cx(), fixed.x(), fixed.y())));
                if (on.hasMedia()) near(fixed.x() - fixed.pitch() / 2, on.mediaRight());
            }
            // Without the bit: none.
            check(media(1080, 1200, apps(), 0).slots().stream().noneMatch(t -> t.kind() == EdgeModel.TOOL), "off");
        });

        suite("edge: layout, media card near the top and on narrow screens", () -> {
            int both = 1 << EdgeModel.PLAY_PAUSE | 1 << EdgeModel.NEXT;
            PickerPlan just = media(1080, 124 + 2 * 168 + 132, apps(), both);   // just fits under the status bar
            check(just.hasMedia(), "fits");
            near(124, just.mediaTop());
            PickerPlan over = media(1080, 124 + 2 * 168 + 131, apps(), both);
            check(!over.hasMedia() && mediaSlots(over).isEmpty(), "no room above");
            // Narrower: smaller cells, the card's left on the margin, its right still at the recents.
            PickerPlan narrow = media(400, 1200, apps(), both);
            near((292 - 84 - 24) / 2f, mediaSlots(narrow).get(0).pitch());
            near(narrow.left(), narrow.mediaLeft());
            near(292 - 84, narrow.mediaRight());
            // Too narrow for the minimum size: none.
            check(!media(380, 1200, apps(), both).hasMedia(), "too small");
        });

        suite("edge: spring", () -> {
            near(0, EdgeModel.spring(0));
            eq(1f, EdgeModel.spring(300));
            eq(1f, EdgeModel.spring(100_000));
            check(Math.abs(EdgeModel.spring(299) - 1) < .01f, "no jump at 300 ms");
            check(EdgeModel.spring(38) > .3f && EdgeModel.spring(38) < 1, "rising");
            float peak = 0;
            for (long ms = 0; ms <= 300; ms++) {
                float v = EdgeModel.spring(ms);
                check(v >= 0 && v < 1.2f, "bounded: " + v);
                peak = Math.max(peak, v);
            }
            check(peak > 1.05f, "underdamped: overshoots, " + peak);
            near(peak, EdgeModel.spring(119));   // at t = pi
        });

        suite("edge: falloff", () -> {
            eq(1f, EdgeModel.falloff(0));
            eq(1f, EdgeModel.falloff(.3f));     // full strength behind the icons
            near(.5, EdgeModel.falloff(.65f));
            near(0, EdgeModel.falloff(1));
            eq(1f, EdgeModel.falloff(-1));
            for (int i = 1; i <= 110; i++) {
                float a = EdgeModel.falloff((i - 1) / 110f), b = EdgeModel.falloff(i / 110f);
                check(b <= a + 1e-6f && b >= -1e-6f && b <= 1, "smooth, never rising: " + b);
            }
        });
    }

    // ----------------------------------------------------------------------------------------------- EdgePixels

    /** A raw screenshot: w, h, format (and a colour space after a 16-byte header), then one RGBA pixel per int. */
    static byte[] raw(int headerBytes, int w, int h, int... rgba) {
        ByteBuffer b = ByteBuffer.allocate(headerBytes + 4 * rgba.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, w).putInt(4, h).putInt(8, 1);
        b.order(ByteOrder.BIG_ENDIAN);   // 0xRRGGBBAA: R is the first byte
        for (int i = 0; i < rgba.length; i++) b.putInt(headerBytes + 4 * i, rgba[i]);
        return b.array();
    }

    static List<Integer> ints(int[] values) { return Arrays.stream(values).boxed().toList(); }

    static String invalidRaw(String label, byte[] bytes) {
        try {
            EdgePixels.downsampleRaw(label, bytes);
        } catch (IOException e) {
            return e.getMessage();
        }
        throw new AssertionError("expected an IOException for " + bytes.length + " bytes");
    }

    static Pixels flat(int w, int h, int rgb) {
        int[] pixels = new int[w * h];
        Arrays.fill(pixels, rgb);
        return new Pixels(w, h, pixels);
    }

    /** As flat(), with a checkerboard of the two colours in the square around cx, cy. */
    static Pixels checkered(int w, int h, int rgb, int other, int cx, int cy, int radius) {
        Pixels p = flat(w, h, rgb);
        for (int y = cy - radius; y <= cy + radius; y++) for (int x = cx - radius; x <= cx + radius; x++)
            if (x % 2 == 0) p.rgb()[y * w + x] = other;
        return p;
    }

    static String failures(Function<String, Pixels> loader, String... checks) {
        try {
            EdgePixels.run(loader, checks);
        } catch (AssertionError e) {
            return e.getMessage();
        }
        throw new AssertionError("expected failures from " + List.of(checks));
    }

    static void edgePixels() {
        suite("pixels: raw headers", () -> {
            int[] rgba = {0x10203040, 0x30405060, 0x50607080, 0x7080900a};
            for (int header : new int[]{12, 16}) {
                Pixels p = unchecked(() -> EdgePixels.downsampleRaw("x.raw", raw(header, 2, 2, rgba)));
                eq(1, p.width());
                eq(1, p.height());
                eq(List.of(0xFF405060), ints(p.rgb()));   // R, G, B in that order; opaque, whatever the alpha
            }
            Pixels wide = unchecked(() -> EdgePixels.downsampleRaw("x.raw", raw(16, 4, 2,
                    0xff000000, 0xff000000, 0x00ff0000, 0x00ff0000, 0xff000000, 0xff000000, 0x00ff0000, 0x0000ff00)));
            eq(2, wide.width());
            eq(List.of(0xFFFF0000, 0xFF00BF40), ints(wide.rgb()));   // (4 * 255 + 2) / 4, (3 * 255 + 2) / 4, 257 / 4
            // An odd size: the last column and row are dropped.
            int[] odd = new int[15];
            Arrays.fill(odd, 0x0a0b0cff);
            Pixels dropped = unchecked(() -> EdgePixels.downsampleRaw("x.raw", raw(12, 5, 3, odd)));
            eq(2, dropped.width());
            eq(1, dropped.height());
            eq(List.of(0xFF0A0B0C, 0xFF0A0B0C), ints(dropped.rgb()));
            Pixels single = unchecked(() -> EdgePixels.downsampleRaw("x.raw", raw(16, 1, 1, 0xffffffff)));
            eq(List.of(0xFF000000), ints(single.rgb()));   // nothing to average: 1x1, black
        });

        suite("pixels: rounded average", () -> {
            // (0 + 0 + 0 + 2 + 2) / 4 == 1, (0 + 0 + 1 + 2 + 2) / 4 == 1, (0 + 0 + 0 + 1 + 2) / 4 == 0
            Pixels p = unchecked(() -> EdgePixels.downsampleRaw("x.raw",
                    raw(16, 2, 2, 0x000000ff, 0x000000ff, 0x000100ff, 0x020201ff)));
            eq(List.of(0xFF010100), ints(p.rgb()));
            p = unchecked(() -> EdgePixels.downsampleRaw("x.raw",
                    raw(16, 2, 2, 0xff0001ff, 0xff0001ff, 0xff0001ff, 0xfe0003ff)));
            eq(List.of(0xFFFF0002), ints(p.rgb()));   // 1021 / 4 rounds to 255; no carry between channels
        });

        suite("pixels: invalid raw screenshots", () -> {
            eq("Invalid raw screenshot a.raw (0 bytes, header w=0 h=0)", invalidRaw("a.raw", new byte[0]));
            eq("Invalid raw screenshot a.raw (15 bytes, header w=0 h=0)", invalidRaw("a.raw", new byte[15]));
            eq("Invalid raw screenshot a.raw (16 bytes, header w=0 h=0)", invalidRaw("a.raw", new byte[16]));
            byte[] ok = raw(16, 2, 2, 1, 2, 3, 4);
            eq("Invalid raw screenshot b (31 bytes, header w=2 h=2)", invalidRaw("b", Arrays.copyOf(ok, 31)));
            eq("Invalid raw screenshot b (33 bytes, header w=2 h=2)", invalidRaw("b", Arrays.copyOf(ok, 33)));
            eq("Invalid raw screenshot b (24 bytes, header w=2 h=2)", invalidRaw("b", raw(8, 2, 2, 1, 2, 3, 4)));
            eq("Invalid raw screenshot b (32 bytes, header w=-2 h=2)", invalidRaw("b", raw(16, -2, 2, 1, 2, 3, 4)));
            eq("Invalid raw screenshot b (32 bytes, header w=2 h=0)", invalidRaw("b", raw(16, 2, 0, 1, 2, 3, 4)));
            eq("Invalid raw screenshot b (32 bytes, header w=16385 h=1)", invalidRaw("b", raw(16, 16385, 1, 1, 2, 3, 4)));
            eq("Invalid raw screenshot b (32 bytes, header w=65536 h=65536)",
                    invalidRaw("b", raw(16, 65536, 65536, 1, 2, 3, 4)));   // w * h * 4 overflows an int
        });

        suite("pixels: ARGB agrees with raw RGBA", () -> {
            Random r = new Random(0x5eedL);
            for (int run = 0; run < 200; run++) {
                int w = 1 + r.nextInt(9), h = 1 + r.nextInt(9);
                int[] rgba = new int[w * h], argb = new int[w * h];
                for (int i = 0; i < rgba.length; i++) {
                    rgba[i] = r.nextInt();
                    argb[i] = rgba[i] << 24 | rgba[i] >>> 8;   // the same pixel, alpha first
                }
                Pixels fromRaw = unchecked(() -> EdgePixels.downsampleRaw("x.raw", raw(r.nextBoolean() ? 12 : 16, w, h, rgba)));
                Pixels fromArgb = EdgePixels.downsampleArgb(w, h, argb);
                eq(Math.max(1, w / 2), fromArgb.width());
                eq(Math.max(1, h / 2), fromArgb.height());
                eq(fromRaw.width(), fromArgb.width());
                eq(fromRaw.height(), fromArgb.height());
                eq(ints(fromRaw.rgb()), ints(fromArgb.rgb()));
                for (int p : fromArgb.rgb()) eq(0xFF, p >>> 24);
            }
            eq(List.of(0xFF405060), ints(EdgePixels.downsampleArgb(2, 2,
                    new int[]{0x40102030, 0x60304050, 0x80506070, 0x0a708090, 0x12345678}).rgb()));   // a longer array
            for (int[] bad : new int[][]{{0, 2, 4}, {2, 0, 4}, {-1, 2, 4}, {2, 2, 3}, {65536, 65536, 4}})
                try {
                    EdgePixels.downsampleArgb(bad[0], bad[1], new int[bad[2]]);
                    throw new AssertionError("expected an IllegalArgumentException for " + Arrays.toString(bad));
                } catch (IllegalArgumentException expected) { }
        });

        suite("pixels: checks", () -> {
            eq(10, EdgePixels.CHECKS.size());
            Pixels plain = flat(520, 300, 0xFF202020);
            Pixels detailed = checkered(520, 300, 0xFF202020, 0xFFE0E0E0, 497, 96, 5);
            Map<String, Pixels> shots = new HashMap<>(Map.of("enabled", plain, "disabled", detailed));
            EdgePixels.run(shots::get, "change");
            EdgePixels.run(shots::get);   // no checks: nothing to load
            shots.put("disabled", plain);
            eq("change: System blur change, contrast enabled 0 → disabled 0 (expected enabled ≤ 15, disabled ≥ enabled"
                    + " + 12)", failures(shots::get, "change"));
            // Only green counts.
            shots.put("disabled", checkered(520, 300, 0xFF202020, 0xFFE020E0, 497, 96, 5));
            check(failures(shots::get, "change").startsWith("change: "), "red and blue are not measured");
            shots.put("disabled", checkered(520, 300, 0xFF202020, 0xFF20E020, 497, 96, 5));
            EdgePixels.run(shots::get, "change");
            try {
                EdgePixels.run(shots::get, "change", "nope");
                throw new AssertionError("expected an IllegalArgumentException");
            } catch (IllegalArgumentException e) {
                eq("Unknown check nope: expected all or one of " + EdgePixels.CHECKS, e.getMessage());
            }
        });

        suite("pixels: every failure is collected", () -> {
            Function<String, Pixels> missing = name -> {
                throw new UncheckedIOException(new IOException("Missing screenshot edge-" + name + ".png"));
            };
            String[] lines = failures(missing, "all").split("\n");
            eq(EdgePixels.CHECKS.size(), lines.length);
            for (int i = 0; i < lines.length; i++)
                check(lines[i].startsWith(EdgePixels.CHECKS.get(i) + ": Missing screenshot edge-"), lines[i]);
            eq("native: Missing screenshot edge-near.png", lines[0]);
            eq("pull: Missing screenshot edge-peek.png\nnative: Missing screenshot edge-near.png",
                    failures(missing, "pull", "native"));
            eq("unfold: Missing screenshot edge-unfolded.png", failures(name -> null, "unfold"));
            // One passes, one fails: only the failure is reported.
            Map<String, Pixels> shots = Map.of("enabled", flat(520, 300, 0xFF202020),
                    "disabled", checkered(520, 300, 0xFF202020, 0xFFE0E0E0, 497, 96, 5));
            eq("unfold: Missing screenshot edge-unfolded.png", failures(shots::get, "change", "unfold", "change"));
        });

        suite("pixels: bounds", () -> {
            Function<String, Pixels> tiny = name -> flat(10, 10, 0xFFFFFFFF);
            eq("native: Pixel 0, 500 is outside the 10x10 screenshot", failures(tiny, "native"));
            eq("activity: Pixel 260, 190 is outside the 10x10 screenshot", failures(tiny, "activity"));
            eq("change: Area 497, 96 ±20 is outside the 10x10 screenshot", failures(tiny, "change"));
            eq("anchor: Area 493, 523 ±10 is outside the 10x10 screenshot", failures(tiny, "anchor"));
            eq("unfold: Area 983, 417 ±20 is outside the 520x1200 screenshot",
                    failures(name -> flat(520, 1200, 0xFF000000), "unfold"));   // the cover display's size
            // A square partly on the image is measured where it is: here, the last two columns.
            Function<String, Pixels> edge = name -> name.equals("enabled") ? flat(479, 300, 0xFF202020)
                    : checkered(479, 300, 0xFF202020, 0xFFE0E0E0, 477, 96, 1);
            EdgePixels.run(edge, "change");
            eq("change: Area 497, 96 ±20 is outside the 478x300 screenshot",
                    failures(name -> flat(478, 300, 0xFF202020), "change"));
            for (int[] bad : new int[][]{{0, 1, 0}, {1, 0, 0}, {2, 2, 3}, {2, 2, 5}})
                try {
                    new Pixels(bad[0], bad[1], new int[bad[2]]);
                    throw new AssertionError("expected an IllegalArgumentException for " + Arrays.toString(bad));
                } catch (IllegalArgumentException expected) { }
        });

        suite("pixels: each screenshot is loaded once per run", () -> {
            List<String> loaded = new ArrayList<>();
            Function<String, Pixels> loader = name -> {
                loaded.add(name);
                return flat(520, 600, 0xFF000000);
            };
            String[] lines = failures(loader, "anchor", "pull", "anchor").split("\n");
            eq(3, lines.length);
            eq(List.of("peek", "pull", "home"), loaded);
            failures(loader, "pull");   // a new run loads again
            eq(List.of("peek", "pull", "home", "peek", "pull"), loaded);
        });
    }

    interface RawCall { Pixels get() throws IOException; }

    static Pixels unchecked(RawCall call) {
        try {
            return call.get();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
