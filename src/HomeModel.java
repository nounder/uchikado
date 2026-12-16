package app.uchikado;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * The home screen's arithmetic, free of Android so it runs on a plain JVM (tools/Test.java): the saved layout, page
 * and cell geometry, app drops and widget placement. A slot is page * PER + row * COLS + col. Pages run right to
 * left, for the right thumb: the first is on the right, and scroll is the index of the rightmost visible page.
 */
public final class HomeModel {
    public static final int COLS = 5, ROWS = 7, PER = COLS * ROWS;

    /** A widget's size in cells. */
    public record CellSpan(int width, int height) {}

    /** What {@link #reconcileWidgets} found: widgets to show, host IDs to delete, and whether slots were scrubbed. */
    public record WidgetCleanup(List<Integer> validToShow, List<Integer> orphanIdsToDelete, boolean slotsModified) {}

    private HomeModel() { }

    // Slots and their migration

    public static String keyAt(List<String> slots, int s) { return s >= 0 && s < slots.size() ? slots.get(s) : ""; }

    public static void setSlot(List<String> slots, int s, String key) {
        while (slots.size() <= s) slots.add("");
        slots.set(s, key);
    }

    /** The saved, newline-separated layout on today's grid. One saved on a smaller grid keeps each item's page, row
     *  and column; the grid only ever grew. A nonsensical saved grid counts as the first one, 4×5. */
    public static List<String> migrateSlots(String raw, int savedCols, int savedRows) {
        List<String> slots = new ArrayList<>();
        if (raw == null) return slots;
        int cols = savedCols >= 1 && savedRows >= 1 ? savedCols : 4;
        int per = cols * (savedCols >= 1 && savedRows >= 1 ? savedRows : 5);
        String[] saved = raw.split("\n", -1);
        for (int s = 0; s < saved.length; s++) {
            if (saved[s].isEmpty()) continue;
            setSlot(slots, s / per * PER + s % per / cols * COLS + s % cols, saved[s]);
        }
        return slots;
    }

    public static int usedPages(int slotCount, IntPredicate occupied) {
        int n = 0;
        for (int s = 0; s < slotCount; s++) if (occupied.test(s)) n = s / PER + 1;
        return n;
    }

    /** While dragging there is one more, empty page to drop onto. Always whole screens of panes. */
    public static int pages(int usedPages, int panes, boolean dragging) {
        int n = Math.max(1, usedPages + (dragging ? 1 : 0));
        return (n + panes - 1) / panes * panes;
    }

    public static int clampScrollOnResize(float scroll, int panes, int pages) {
        return Math.min((int) scroll / panes * panes, pages - panes);
    }

    // Page and cell geometry

    /** A page's left edge. */
    public static float pageX(int page, int panes, float scroll, float pw) { return (panes - 1 - page + scroll) * pw; }

    public static float cellX(int slot, int panes, float scroll, float pw, float cw) {
        return pageX(slot / PER, panes, scroll, pw) + slot % COLS * cw;
    }

    public static float cellY(int slot, float ch) { return slot % PER / COLS * ch; }

    public static int slotAt(float x, float y, float width, int panes, float scroll, float pw, float cw, float ch,
            int pages) {
        if (!(pw > 0 && cw > 0 && ch > 0)) return -1;   // not laid out yet
        if (x < 0 || x >= width || y < 0 || y >= ROWS * ch) return -1;
        int page = (int) Math.ceil(panes + scroll - x / pw) - 1, row = (int) (y / ch);
        int col = Math.min(COLS - 1, (int) ((x - pageX(page, panes, scroll, pw)) / cw));
        return page < 0 || page >= pages ? -1 : page * PER + row * COLS + col;
    }

    /** Settle on a page (pair of pages when unfolded); a fling goes one further. */
    public static int flingSnapPage(float scroll, float velocityX, float minFlingPx, int panes) {
        float g = scroll / panes;
        return (int) (Math.abs(velocityX) < minFlingPx ? Math.round(g) : velocityX > 0 ? Math.ceil(g) : Math.floor(g))
                * panes;
    }

    // Apps

    public static int firstFree(int startSlot, IntPredicate occupied) {
        int s = startSlot;
        while (occupied.test(s)) s++;
        return s;
    }

    /** Drop the held app on a slot: swap with the app there, or, coming from search, spill onto that page's first
     *  free slot. heldFrom is -1 from search, appThereKey null if no app is there. True if slots changed. */
    public static boolean dropApp(List<String> slots, int heldFrom, String heldKey, int to, String appThereKey,
            boolean widgetThere, IntPredicate occupied) {
        if (to < 0 || to == heldFrom || widgetThere) return false;
        if (heldFrom >= 0) setSlot(slots, heldFrom, appThereKey == null ? "" : appThereKey);   // swap
        setSlot(slots, appThereKey == null || heldFrom >= 0 ? to : firstFree(to / PER * PER, occupied), heldKey);
        return true;
    }

    // Widgets

    /** The saved corners determine the actual footprint, even after a screen size change. Null if nothing is there. */
    public static CellSpan footprint(List<String> slots, int start) {
        if (start < 0 || start >= slots.size() || slots.get(start).isEmpty()) return null;
        int end = slots.lastIndexOf(slots.get(start));
        return new CellSpan(end % COLS - start % COLS + 1, end / COLS - start / COLS + 1);
    }

    public static int span(int cells, int minPixels, float cellSize, int limit) {
        if (cells <= 0) cells = (int) Math.ceil(minPixels / cellSize);
        return Math.max(1, Math.min(cells, limit));
    }

    /** Whether the rectangle stays on one page and covers only free cells or the moving widget's own. */
    public static boolean widgetFits(List<String> slots, int start, CellSpan size, String movingKey,
            IntPredicate occupied) {
        if (start < 0 || size.width() < 1 || size.height() < 1 || start % COLS + size.width() > COLS
                || start % PER / COLS + size.height() > ROWS) return false;
        for (int y = 0; y < size.height(); y++) for (int x = 0; x < size.width(); x++) {
            int s = start + y * COLS + x;
            if (occupied.test(s) && !keyAt(slots, s).equals(movingKey)) return false;
        }
        return true;
    }

    /** Prefer the nearest free rectangle on the pressed page, then try the other existing pages. -1: no room. */
    public static int widgetStart(List<String> slots, int slot, CellSpan size, int pageCount, IntPredicate occupied) {
        int maxX = COLS - size.width(), maxY = ROWS - size.height();
        if (maxX < 0 || maxY < 0 || pageCount <= 0 || slot < 0) return -1;
        int col = Math.min(slot % COLS, maxX), row = Math.min(slot % PER / COLS, maxY);
        for (int i = 0; i < pageCount; i++) {
            int first = (slot / PER + i) % pageCount * PER;
            int best = -1, distance = Integer.MAX_VALUE;
            for (int y = 0; y <= maxY; y++) for (int x = 0; x <= maxX; x++) {
                int d = Math.abs(x - col) + Math.abs(y - row);
                int start = first + y * COLS + x;
                if (d >= distance || !widgetFits(slots, start, size, null, occupied)) continue;
                if (d == 0) return start;
                best = start;
                distance = d;
            }
            if (best >= 0) return best;
        }
        return -1;
    }

    /** Snap the top left to the grid, keeping the entire widget on the page under the finger. */
    public static int widgetTarget(float dragX, float dragY, float grabX, float grabY, CellSpan dragSize, float width,
            int panes, float scroll, float pw, float cw, float ch, int pages) {
        int slot = slotAt(dragX, dragY, width, panes, scroll, pw, cw, ch, pages);
        if (slot < 0) return -1;
        int page = slot / PER;
        int col = Math.round((dragX - grabX - pageX(page, panes, scroll, pw)) / cw);
        int row = Math.round((dragY - grabY) / ch);
        col = Math.max(0, Math.min(COLS - dragSize.width(), col));
        row = Math.max(0, Math.min(ROWS - dragSize.height(), row));
        return page * PER + row * COLS + col;
    }

    /**
     * Bring the saved layout and the widget host's IDs back in step. A host ID is shown if its provider still exists
     * and the layout has it. Any other, except the one waiting on Android's permission or setup screen
     * (pendingWidgetId, 0 if none), is an orphan to delete. "widget:..." cells of widgets not shown are emptied.
     */
    public static WidgetCleanup reconcileWidgets(List<String> slots, int[] hostWidgetIds, int pendingWidgetId,
            IntPredicate hasProviderInfo) {
        Set<Integer> valid = new LinkedHashSet<>(), orphans = new LinkedHashSet<>();
        for (int id : hostWidgetIds) {
            boolean show = hasProviderInfo.test(id) && slots.contains("widget:" + id);
            if (show) valid.add(id);
            else if (id != pendingWidgetId) orphans.add(id);
        }
        boolean modified = false;
        for (int s = 0; s < slots.size(); s++) {
            String key = slots.get(s);
            if (!key.startsWith("widget:")) continue;
            Integer id = null;
            try { id = Integer.valueOf(key.substring(7)); } catch (NumberFormatException e) { /* scrubbed below */ }
            // Only the canonical spelling is ever shown: "widget:07" would have no view.
            if (id != null && key.equals("widget:" + id) && (valid.contains(id) || id == pendingWidgetId)) continue;
            slots.set(s, "");
            modified = true;
        }
        return new WidgetCleanup(Collections.unmodifiableList(new ArrayList<>(valid)),
                Collections.unmodifiableList(new ArrayList<>(orphans)), modified);
    }
}
