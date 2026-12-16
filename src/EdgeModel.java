package app.uchikado;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The edge picker's arithmetic, free of Android so it runs on a plain JVM (tools/Test.java): reading the recent
 * apps out of `dumpsys activity recents`, and where the picker puts its icons and the media card.
 */
public final class EdgeModel {
    /** Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS. */
    public static final int FLAG_EXCLUDE_FROM_RECENTS = 0x00800000;
    /** What a slot holds: a recent app, an app of the first home page, a media button, or the screenshot's. */
    public static final int RECENT = 0, HOME = 1, MEDIA = 2, TOOL = 3;
    /** The media card's buttons, left to right, the rest of it, the output card beside it, and the screenshot card: a
     * slot's sourceIndex. The bits of all but OPEN are planLayout's buttons. */
    public static final int PLAY_PAUSE = 0, NEXT = 1, OPEN = 2, OUTPUT = 3, SCREENSHOT = 4;

    /** componentName as dumped: "package/.ShortClass" or "package/full.Class", or the package alone. */
    public record RecentComponent(String packageName, String componentName) {
        /** The full class name, "" if the dump had none. */
        public String className() {
            int slash = componentName.indexOf('/');
            if (slash < 0 || slash == componentName.length() - 1) return "";
            String cls = componentName.substring(slash + 1);
            return cls.startsWith(".") ? packageName + cls : cls;
        }
    }

    /** One icon. sourceIndex: into the recent keys, a home slot or a media button, by kind. x, y is its centre. */
    public record PickerSlot(int sourceIndex, int kind, float x, float y, float pitch) {
        public boolean isRecent() { return kind == RECENT; }
    }

    /** media*: the 2×2 cells of the media card, its buttons in the bottom two. All 0 without one. Its slots: the
     * buttons, the output card's, then OPEN over the whole media card, so that the buttons are hit first. */
    public record PickerPlan(float cx, float cy, float top, float left, float size, float pitch, boolean homeFits,
            float glowTo, List<PickerSlot> slots, float mediaLeft, float mediaTop, float mediaRight,
            float mediaBottom) {
        public boolean hasMedia() { return mediaRight > mediaLeft; }
    }

    private EdgeModel() { }

    /**
     * The tasks in Android's recents, newest first, one per package: without the one on screen (#0), without home
     * and the recents screen, and without those hidden from the recents screen. Null if the dump was refused.
     *
     * "  * Recent #0: Task{b79a369 #12 type=standard A=10170:com.google.android.deskclock}", newest first. Then,
     * among its lines, "intent={... flg=0x10000000 ...}" and "mActivityComponent=com.google.android.deskclock/..."
     */
    public static List<RecentComponent> parseRecentsDump(String dump) {
        if (dump == null || !dump.contains("RECENT TASKS")) return null;   // "Permission Denial: can't dump ..."
        Map<String, RecentComponent> out = new LinkedHashMap<>();
        boolean task = false, front = false, hidden = false;
        for (String line : dump.split("\n")) {
            line = line.trim();
            if (line.startsWith("* Recent #")) {
                task = hasToken(line, "type=standard");   // not home, not the recents screen
                front = recentIndex(line) == 0;            // the newest: an app here is the one on screen
                hidden = false;
            } else if (task && line.startsWith("intent={")) {   // hidden from the recents screen, as there
                hidden = (intentFlags(line) & FLAG_EXCLUDE_FROM_RECENTS) != 0;
            } else if (task && line.startsWith("mActivityComponent=")) {
                task = false;
                String component = line.substring(19).trim();
                for (int i = 0; i < component.length(); i++) if (Character.isWhitespace(component.charAt(i))) {
                    component = component.substring(0, i);
                    break;
                }
                int slash = component.indexOf('/');
                String pkg = slash < 0 ? component : component.substring(0, slash);
                if (front || hidden || pkg.isEmpty() || pkg.equals("null")) continue;
                out.putIfAbsent(pkg, new RecentComponent(pkg, component));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** The number after "* Recent #", -1 if there is none. */
    static int recentIndex(String line) {
        int i = 10, n = 0;
        if (i >= line.length() || !isDigit(line.charAt(i))) return -1;
        for (; i < line.length() && isDigit(line.charAt(i)); i++) n = Math.min(1_000_000, n * 10 + line.charAt(i) - '0');
        return n;
    }

    static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    static boolean boundary(char c) { return Character.isWhitespace(c) || c == '{' || c == '}' || c == ','; }

    /** The token on its own: not "type=standard2", not "xtype=standard". */
    static boolean hasToken(String line, String token) {
        for (int at = line.indexOf(token); at >= 0; at = line.indexOf(token, at + 1)) {
            int end = at + token.length();
            if ((at == 0 || boundary(line.charAt(at - 1))) && (end == line.length() || boundary(line.charAt(end))))
                return true;
        }
        return false;
    }

    /** The low 32 bits of "flg=0x...". 0 if absent or not a hex number: never throws. */
    static int intentFlags(String line) {
        for (int at = line.indexOf("flg=0x"); at >= 0; at = line.indexOf("flg=0x", at + 1)) {
            if (at > 0 && !boundary(line.charAt(at - 1))) continue;
            long value = 0;
            int i = at + 6, digits = 0;
            for (; i < line.length(); i++, digits++) {
                int d = Character.digit(line.charAt(i), 16);
                if (d < 0) break;
                value = (value << 4 | d) & 0xFFFFFFFFL;
            }
            if (digits == 0 || (i < line.length() && !boundary(line.charAt(i)))) return 0;
            return (int) value;
        }
        return 0;
    }

    /** planLayout without media or the screenshot card. */
    public static PickerPlan planLayout(int boundsLeft, int boundsTop, int boundsRight, int boundsBottom,
            int barLeft, int barTop, int barRight, int barBottom, float anchorY, float row, float cell,
            float margin8, float minPitch30, float glowPad200, boolean[] homeOccupiedPage0, String[] homeKeysPage0,
            List<String> recentKeys) {
        return planLayout(boundsLeft, boundsTop, boundsRight, boundsBottom, barLeft, barTop, barRight, barBottom,
                anchorY, row, cell, margin8, minPitch30, glowPad200, homeOccupiedPage0, homeKeysPage0, recentKeys, 0);
    }

    /**
     * Where the picker's icons rest, in screen pixels. Recent apps go up from the navigation row, at the right
     * edge, skipping those already on the first home page, until the top is reached. Below the row: the first home
     * page, only the rows and columns from its first app to its last, shrunk to fit; left out if that makes the
     * icons too small. The media card takes 2×2 cells above the row, beside the recents, its buttons level with the
     * first recent app; left out if it would reach the top. The output card: the cell left of its buttons, if there
     * is one, the screenshot card above it. Without the media card, the screenshot card is beside the first recent
     * app.
     *
     * bounds: the picker's window. bar: the system bar and cutout insets. anchorY: where the thumb came in.
     * row: half the height of the navigation row. cell: the full-size pitch. margin8, minPitch30, glowPad200: 8, 30
     * and 200 dp in pixels. homeOccupiedPage0: whether each slot of the first home page has an app.
     * homeKeysPage0: every key on that page, widgets too. buttons: the bits 1 << PLAY_PAUSE, NEXT, OUTPUT and
     * SCREENSHOT of the cards' buttons; without PLAY_PAUSE or NEXT, no media card.
     */
    public static PickerPlan planLayout(int boundsLeft, int boundsTop, int boundsRight, int boundsBottom,
            int barLeft, int barTop, int barRight, int barBottom, float anchorY, float row, float cell,
            float margin8, float minPitch30, float glowPad200, boolean[] homeOccupiedPage0, String[] homeKeysPage0,
            List<String> recentKeys, int buttons) {
        final int cols = HomeModel.COLS, per = HomeModel.PER;
        float cy = anchorY;
        float top = boundsTop + barTop + margin8;
        float left = boundsLeft + barLeft + margin8;
        float bottom = boundsBottom - barBottom - margin8;
        float cx = boundsRight - barRight - cell / 2 - margin8;
        int count = homeOccupiedPage0 == null ? 0 : Math.min(per, homeOccupiedPage0.length);
        int r0 = HomeModel.ROWS, r1 = -1, c0 = cols, c1 = -1;
        for (int s = 0; s < count; s++) if (homeOccupiedPage0[s]) {
            r0 = Math.min(r0, s / cols);
            r1 = Math.max(r1, s / cols);
            c0 = Math.min(c0, s % cols);
            c1 = Math.max(c1, s % cols);
        }
        float pitch = cell;
        if (r1 >= 0) pitch = Math.min(cell, Math.min((bottom - cy - row) / (r1 - r0 + 1),
                (cx - left) / (c1 - c0 + .5f)));
        // One resting size above and below. Keep recents usable even when there is no room below.
        boolean fits = pitch >= minPitch30;
        float size = (fits ? pitch : cell) * .82f;
        List<PickerSlot> slots = new ArrayList<>();
        float iy = cy - row - cell / 2;
        Set<String> first = new HashSet<>();
        if (homeKeysPage0 != null) for (int s = 0; s < Math.min(per, homeKeysPage0.length); s++)
            if (homeKeysPage0[s] != null) first.add(homeKeysPage0[s]);
        if (recentKeys != null) for (int i = 0; i < recentKeys.size(); i++) {
            if (iy - cell / 2 < top) break;
            if (first.contains(recentKeys.get(i))) continue;
            slots.add(new PickerSlot(i, RECENT, cx, iy, cell));
            iy -= cell;
        }
        if (fits) for (int s = 0; s < count; s++) {
            if (homeOccupiedPage0[s]) slots.add(new PickerSlot(s, HOME, cx - (c1 - s % cols) * pitch,
                    cy + row + (s / cols - r0 + .5f) * pitch, pitch));
        }
        // Over the second and third home columns from the right, beside the recents.
        float mediaLeft = 0, mediaTop = 0, mediaRight = 0, mediaBottom = 0, cardLeft = cx;
        float mp = Math.min(cell, (cx - cell / 2 - left) / 2);
        boolean card = (buttons & (1 << PLAY_PAUSE | 1 << NEXT)) != 0, shot = (buttons & 1 << SCREENSHOT) != 0;
        if (card && mp >= minPitch30 && cy - row - 2 * mp >= top) {
            mediaRight = cx - cell / 2;
            mediaLeft = mediaRight - 2 * mp;
            mediaBottom = cy - row;
            mediaTop = mediaBottom - 2 * mp;
            for (int b = PLAY_PAUSE; b <= NEXT; b++)
                if ((buttons & 1 << b) != 0)
                    slots.add(new PickerSlot(b, MEDIA, mediaLeft + (b + .5f) * mp, mediaBottom - mp / 2, mp));
            cardLeft = mediaLeft;
            if ((buttons & 1 << OUTPUT) != 0 && mediaLeft - mp >= left) {
                cardLeft = mediaLeft - mp;
                slots.add(new PickerSlot(OUTPUT, MEDIA, cardLeft + mp / 2, mediaBottom - mp / 2, mp));
                if (shot) slots.add(new PickerSlot(SCREENSHOT, TOOL, cardLeft + mp / 2, mediaTop + mp / 2, mp));
            }
            slots.add(new PickerSlot(OPEN, MEDIA, mediaLeft + mp, mediaTop + mp, 2 * mp));
        } else if (shot && mp >= minPitch30 && cy - row - mp >= top) {
            cardLeft = cx - cell / 2 - mp;
            slots.add(new PickerSlot(SCREENSHOT, TOOL, cardLeft + mp / 2, cy - row - mp / 2, mp));
        }
        // Keep the tint strongest behind the picker icons.
        float gridLeft = fits && r1 >= 0 ? cx - (c1 - c0 + .5f) * pitch : cx;
        float glowTo = Math.max(boundsLeft, Math.min(Math.min(gridLeft, cardLeft), cx - cell) - glowPad200);
        return new PickerPlan(cx, cy, top, left, size, pitch, fits, glowTo, Collections.unmodifiableList(slots),
                mediaLeft, mediaTop, mediaRight, mediaBottom);
    }

    /** The index of the slot under the finger, -1 if none. */
    public static int hitSlot(List<PickerSlot> slots, float cx, float x, float y) {
        // Include the margin at the right so going straight up the edge also selects recents.
        x = Math.min(cx, x);
        for (int i = 0; i < slots.size(); i++) {
            PickerSlot t = slots.get(i);
            if (Math.abs(x - t.x()) <= t.pitch() / 2 && Math.abs(y - t.y()) <= t.pitch() / 2) return i;
        }
        return -1;
    }

    /** Underdamped step. All the motion is based on elapsed time, independent of refresh rate. */
    public static float spring(long ms) {
        if (ms >= 300) return 1;
        double t = ms / 38.0;
        return (float) (1 - Math.exp(-.7 * t) * (Math.cos(t) + .7 * Math.sin(t)));
    }

    /** The tint's opacity from the right edge (0) to where it ends (1). */
    public static float falloff(float t) {
        float f = Math.max(0, (t - .3f) / .7f);
        return 1 - f * f * (3 - 2 * f);
    }
}
