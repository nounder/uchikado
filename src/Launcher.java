package app.uchikado;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.StatusBarManager;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.ShortcutInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.Size;
import android.util.SizeF;
import android.util.TypedValue;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.*;
import java.util.*;

/**
 * A minimal home screen.
 * Home: pages of apps and widgets, page dots, drag and drop; two pages side by side when unfolded.
 * Swipe up: search all apps, keyboard open. Dismissing the keyboard goes back home. Swipe down: the notifications.
 * Foldables: detected by their hinge sensor, which also gives the posture (folded, half open, open).
 * Hold an app: its app actions (shortcuts), add to / remove from home, uninstall. Hold and move: drag it.
 * Hold an empty spot: add a widget, toggle app names or edge swipes. Hold a widget to move or remove it.
 */
@SuppressWarnings("deprecation")
public class Launcher extends Activity {
    // One home page. Cells come out about square on a foldable's either screen, so icons are as far apart down as across.
    static final int COLS = 5, ROWS = 7, PER = COLS * ROWS;
    static final int BIND_WIDGET = 1, CONFIGURE_WIDGET = 2;

    final Map<String, App> apps = new HashMap<>();  // "package/.Activity" -> app
    final List<App> sorted = new ArrayList<>();     // all apps by label
    final List<App> results = new ArrayList<>();    // apps matching the search
    final List<String> slots = new ArrayList<>();   // home layout, index = page * PER + row * COLS + col
    final Map<String, AppWidgetHostView> widgets = new HashMap<>();   // "widget:id" in every cell it covers
    AppWidgetHost host;
    WidgetPicker picker;
    LauncherApps la;
    SharedPreferences prefs;
    FrameLayout root;
    Home home;
    LinearLayout panel;   // search mode: query + results
    EditText query;
    GridView grid;
    BaseAdapter adapter;
    View anchor;          // invisible view that a home icon's popup is anchored to
    PopupMenu menu;
    ValueAnimator fade;
    boolean searching, imeShown, dragging;
    boolean names;        // app names under the home icons: off unless turned on
    float shown, downX, downY;
    String held;          // app or widget being held (popup open) or dragged
    int heldFrom;         // its home slot, -1 if it comes from search
    int iconSize, slop;
    SensorManager sensors;
    Sensor hinge;              // only foldables have one
    float hingeAngle = 180;    // 0 = closed, 180 = flat
    Edge edge;

    final OnBackInvokedCallback closeSearch = () -> search(false);
    final SensorEventListener hingeMoved = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            hingeAngle = e.values[0];
            Log.i("uchikado", "fold: " + foldState() + " (" + Math.round(hingeAngle) + "°)");
        }
        @Override public void onAccuracyChanged(Sensor s, int accuracy) { }
    };

    final LauncherApps.Callback appsChanged = new LauncherApps.Callback() {
        @Override public void onPackageRemoved(String p, UserHandle u) { loadApps(p); }
        @Override public void onPackageAdded(String p, UserHandle u) { loadApps(p); }
        @Override public void onPackageChanged(String p, UserHandle u) { loadApps(p); }
        @Override public void onPackagesAvailable(String[] p, UserHandle u, boolean r) { loadApps(null); }
        @Override public void onPackagesUnavailable(String[] p, UserHandle u, boolean r) { loadApps(null); }
    };

    class App {
        final LauncherActivityInfo info;
        final String key, label;
        Drawable icon;

        App(LauncherActivityInfo i) {
            info = i;
            key = i.getComponentName().flattenToShortString();
            label = i.getLabel().toString();
        }

        Drawable icon() {   // loaded on first use
            if (icon == null) {
                icon = info.getIcon(0);
                icon.setBounds(0, 0, iconSize, iconSize);
            }
            return icon;
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        la = getSystemService(LauncherApps.class);
        prefs = getPreferences(MODE_PRIVATE);
        loadSlots();
        names = prefs.getBoolean("names", false);
        iconSize = dp(56);
        slop = ViewConfiguration.get(this).getScaledTouchSlop();
        sensors = getSystemService(SensorManager.class);
        hinge = sensors.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
        edge = new Edge(this);
        Back.edge = edge;

        Window w = getWindow();   // draw edge to edge, over the wallpaper
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(0);
        w.setNavigationBarColor(0);
        w.setNavigationBarContrastEnforced(false);

        query = new EditText(this);
        query.setHint("Search apps");
        query.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        query.setImeOptions(EditorInfo.IME_ACTION_GO);
        query.setTextColor(Color.WHITE);
        query.setHintTextColor(0x99FFFFFF);
        query.setPadding(dp(20), dp(12), dp(20), dp(12));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0x33FFFFFF);
        pill.setCornerRadius(dp(24));
        query.setBackground(pill);
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable s) { filter(); }
        });
        query.setOnEditorActionListener((v, id, e) -> {   // "Go" opens the best match
            if (!results.isEmpty()) launch(results.get(0), v, new Rect(0, 0, v.getWidth(), v.getHeight()));
            return true;
        });

        grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(88));
        grid.setVerticalScrollBarEnabled(false);
        grid.setAdapter(adapter = new BaseAdapter() {
            public int getCount() { return results.size(); }
            public Object getItem(int i) { return results.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View v, ViewGroup parent) {
                TextView t = v != null ? (TextView) v : label(Launcher.this);
                t.setText(results.get(i).label);
                t.setCompoundDrawables(null, results.get(i).icon(), null, null);
                return t;
            }
        });
        grid.setOnItemClickListener((p, v, i, id) -> launch(results.get(i), v, new Rect(0, 0, v.getWidth(), v.getHeight())));
        grid.setOnItemLongClickListener((p, v, i, id) -> { hold(results.get(i).key, -1, v); return true; });
        grid.setOnTouchListener((v, e) -> {   // a tap between icons closes search
            if (e.getActionMasked() == MotionEvent.ACTION_UP && Math.hypot(e.getRawX() - downX, e.getRawY() - downY) < slop
                    && grid.pointToPosition((int) e.getX(), (int) e.getY()) < 0) search(false);
            return false;
        });

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setVisibility(View.GONE);
        panel.setAlpha(0);
        panel.setOnClickListener(v -> search(false));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(16), dp(16), dp(16), dp(8));
        panel.addView(query, lp);
        panel.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));

        root = new FrameLayout(this);
        root.addOnLayoutChangeListener((v, x, y, r, b, ox, oy, or, ob) -> edge.updateHomeEdge());
        root.addView(home = new Home());
        root.addView(panel);
        root.addView(anchor = new View(this), new FrameLayout.LayoutParams(iconSize, iconSize));
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            panel.setPadding(0, 0, 0, Math.max(0, in.getInsets(WindowInsets.Type.ime()).bottom - bars.bottom));
            boolean ime = in.isVisible(WindowInsets.Type.ime());
            if (imeShown && !ime && menu == null && !dragging) search(false);   // keyboard dismissed: back home
            imeShown = ime;
            return in;
        });
        setContentView(root);

        host = new AppWidgetHost(this, 1) {
            @Override public void onAppWidgetRemoved(int id) { removeWidget(id); }
        };
        for (int id : host.getAppWidgetIds()) {
            AppWidgetProviderInfo info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id);
            if (info != null && slots.contains("widget:" + id)) showWidget(id, info);
        }
        loadApps(null);
        la.registerCallback(appsChanged);
    }

    @Override protected void onStart() {
        super.onStart();
        host.startListening();
    }

    @Override protected void onStop() {
        host.stopListening();
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (picker != null) picker.dialog.dismiss();
        la.unregisterCallback(appsChanged);
        if (Back.edge == edge) Back.edge = null;
        edge.remove();
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent intent) {   // home button while we are already open
        super.onNewIntent(intent);
        if (menu != null) menu.dismiss();
        if (picker != null) picker.dialog.dismiss();
        edge.close(false);
        if (searching) search(false);
        else if (hasWindowFocus()) home.snapTo(0);
    }

    @Override protected void onResume() {
        super.onResume();
        if (hinge != null) sensors.registerListener(hingeMoved, hinge, SensorManager.SENSOR_DELAY_NORMAL);
        edge.onHome = true;
        edge.update();   // the permission may have just been given
    }

    @Override protected void onPause() {   // an app was opened: come back to the home screen
        super.onPause();
        if (dragging) finishDrag(false);
        edge.onHome = false;
        edge.update();
        sensors.unregisterListener(hingeMoved);
        search(false);
    }

    /** Thresholds as Android's own foldable postures: closed below 30°, half open up to 150°, then open. */
    String foldState() {
        return hinge == null ? "not foldable" : hingeAngle < 30 ? "folded" : hingeAngle < 150 ? "half open" : "open";
    }

    /** Hold and move: take over the gesture from Home, a widget or the search grid. */
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        boolean end = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        if (action == MotionEvent.ACTION_DOWN) { downX = e.getRawX(); downY = e.getRawY(); }
        if (edge.homeTouch(e)) return true;
        if (held != null && !dragging && action == MotionEvent.ACTION_MOVE
                && Math.hypot(e.getRawX() - downX, e.getRawY() - downY) > 2 * slop) {
            dragging = true;
            if (menu != null) menu.dismiss();
            search(false);
            if (heldFrom < 0) heldFrom = slots.indexOf(held);   // already on home: move it
            cancelTouch(e);
            home.startDrag();
        }
        if (dragging) {
            if (action != MotionEvent.ACTION_CANCEL) home.dragTo(e.getRawX(), e.getRawY());
            if (end) finishDrag(action == MotionEvent.ACTION_UP);
            return true;
        }
        if (end) held = null;   // released without moving: the popup stays
        return super.dispatchTouchEvent(e);
    }

    void cancelTouch(MotionEvent e) {
        MotionEvent cancel = MotionEvent.obtain(e);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    void search(boolean on) {
        if (on == searching) return;
        searching = on;
        if (on) {
            query.setText("");
            panel.setVisibility(View.VISIBLE);
            showKeyboard();
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, closeSearch);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeSearch);
            getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            query.clearFocus();
        }
        if (fade != null) fade.cancel();
        fade = ValueAnimator.ofFloat(shown, on ? 1 : 0).setDuration(200);
        fade.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            panel.setAlpha(shown);
            home.setAlpha(1 - shown);
            root.setBackgroundColor(Color.argb((int) (shown * 170), 0, 0, 0));
            if (shown == 0 && !searching) panel.setVisibility(View.GONE);
        });
        fade.start();
    }

    /** The notification shade, as a swipe down from the status bar opens it. Not public API, but launchers have long
     *  used it and Android lets apps call it (with the EXPAND_STATUS_BAR permission). */
    void notifications() {
        try {
            StatusBarManager.class.getMethod("expandNotificationsPanel").invoke(getSystemService(StatusBarManager.class));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w("uchikado", "notifications: " + e);
        }
    }

    void showKeyboard() {
        query.requestFocus();
        query.post(() -> { if (searching) getWindow().getInsetsController().show(WindowInsets.Type.ime()); });
    }

    void filter() {   // name matches, those starting with the query first
        String q = query.getText().toString().trim().toLowerCase();
        results.clear();
        for (App a : sorted) if (a.label.toLowerCase().contains(q)) results.add(a);
        results.sort(Comparator.comparing(a -> !a.label.toLowerCase().startsWith(q)));
        adapter.notifyDataSetChanged();
        grid.setSelection(0);
    }

    void loadApps(String changedPackage) {
        Map<String, App> old = new HashMap<>(apps);
        apps.clear();
        sorted.clear();
        for (LauncherActivityInfo i : la.getActivityList(null, Process.myUserHandle())) {
            App a = old.get(i.getComponentName().flattenToShortString());   // keeps loaded icons
            if (a == null || i.getComponentName().getPackageName().equals(changedPackage)) a = new App(i);
            apps.put(a.key, a);
            sorted.add(a);
        }
        sorted.sort((x, y) -> x.label.compareToIgnoreCase(y.label));
        filter();
        home.invalidate();
    }

    void launch(App a, View from, Rect r) {
        try {
            la.startMainActivity(a.info.getComponentName(), a.info.getUser(), null,
                    ActivityOptions.makeScaleUpAnimation(from, r.left, r.top, r.width(), r.height()).toBundle());
        } catch (RuntimeException ignored) { }   // uninstalled meanwhile
    }

    /** Popup for a held app: its app actions, add to / remove from home, uninstall. */
    void hold(String key, int from, View at) {
        App a = apps.get(key);
        String pkg = a.info.getComponentName().getPackageName();
        held = key;
        heldFrom = from;
        menu = new PopupMenu(this, at);
        Menu m = menu.getMenu();
        try {   // app shortcuts, readable only while this is the default home app
            List<ShortcutInfo> actions = new ArrayList<>(la.getShortcuts(new LauncherApps.ShortcutQuery()
                    .setPackage(pkg).setActivity(a.info.getComponentName())
                    .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST | LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC),
                    a.info.getUser()));
            actions.sort(Comparator.comparingInt(ShortcutInfo::getRank));
            for (ShortcutInfo s : actions)
                m.add(s.getShortLabel()).setIcon(la.getShortcutIconDrawable(s, 0)).setOnMenuItemClickListener(i -> {
                    try { la.startShortcut(s, null, null); } catch (RuntimeException ignored) { }
                    return true;
                });
        } catch (RuntimeException ignored) { }
        if (from < 0 && !slots.contains(key))
            m.add("Add to home").setOnMenuItemClickListener(i -> { put(firstFree(Math.round(home.scroll) * PER), key); return true; });
        if (from >= 0)
            m.add("Remove from home").setOnMenuItemClickListener(i -> { put(from, ""); return true; });
        if (AppWidgetManager.getInstance(this).getInstalledProvidersForPackage(pkg, a.info.getUser())
                .stream().anyMatch(WidgetPicker::visible))
            m.add("Widgets").setOnMenuItemClickListener(i -> {
                pickWidget(from >= 0 ? from : Math.round(home.scroll) * PER, pkg);
                return true;
            });
        if ((a.info.getApplicationInfo().flags & ApplicationInfo.FLAG_SYSTEM) == 0)
            m.add("Uninstall").setOnMenuItemClickListener(i -> {
                startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg)));
                return true;
            });
        if (m.size() == 0) { menu = null; return; }
        menu.setOnDismissListener(p -> {
            menu = null;
            if (searching && !dragging) showKeyboard();   // the popup may have taken the keyboard away
        });
        menu.setForceShowIcon(true);
        menu.show();
    }

    void homeMenu(int slot) {
        menu = new PopupMenu(this, anchor);
        if (slot >= 0) menu.getMenu().add("Add widget").setOnMenuItemClickListener(i -> { pickWidget(slot, null); return true; });
        menu.getMenu().add("App names").setCheckable(true).setChecked(names).setOnMenuItemClickListener(i -> {
            names = !names;
            prefs.edit().putBoolean("names", names).apply();
            home.invalidate();
            return true;
        });
        menu.getMenu().add("Edge swipes").setCheckable(true).setChecked(edge.enabled)
                .setOnMenuItemClickListener(i -> { edge.toggle(); return true; });
        menu.setOnDismissListener(p -> menu = null);
        menu.show();
    }

    void pickWidget(int slot, String pkg) {
        search(false);
        picker = new WidgetPicker(this, slot, pkg);
        picker.dialog.setOnDismissListener(d -> picker = null);
        picker.dialog.show();
    }

    /** Allocate only after selection. Keep the ID and cell across Android's permission and setup screens. */
    void bindWidget(AppWidgetProviderInfo info, int slot) {
        int id = host.allocateAppWidgetId();
        prefs.edit().putInt("pendingWidget", id).putInt("widgetSlot", slot).apply();
        try {
            if (AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(id, info.provider)) {
                widgetResult(BIND_WIDGET, RESULT_OK);
            } else {
                startActivityForResult(new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider), BIND_WIDGET);
            }
        } catch (ActivityNotFoundException | SecurityException e) {
            widgetResult(BIND_WIDGET, RESULT_CANCELED);
            Toast.makeText(this, "Couldn't add widget", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request == BIND_WIDGET || request == CONFIGURE_WIDGET) widgetResult(request, result);
    }

    void widgetResult(int request, int result) {
        int id = prefs.getInt("pendingWidget", 0);
        if (id == 0) return;
        AppWidgetProviderInfo info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id);
        if (result == RESULT_OK && info != null && request == BIND_WIDGET && info.configure != null) {
            try {
                host.startAppWidgetConfigureActivityForResult(this, id, 0, CONFIGURE_WIDGET, null);
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                Toast.makeText(this, "Widget setup unavailable", Toast.LENGTH_SHORT).show();
                result = RESULT_CANCELED;
            }
        }
        int slot = prefs.getInt("widgetSlot", 0);
        prefs.edit().remove("pendingWidget").remove("widgetSlot").apply();
        if (result == RESULT_OK && info != null) home.post(() -> home.placeWidget(id, info, slot));
        else host.deleteAppWidgetId(id);
    }

    void showWidget(int id, AppWidgetProviderInfo info) {
        AppWidgetHostView view = host.createView(this, id, info);
        widgets.put("widget:" + id, view);
        home.addView(view);
    }

    void removeWidget(int id) {
        String key = "widget:" + id;
        if (key.equals(held)) {
            if (dragging) finishDrag(false);
            else held = null;
            if (menu != null) menu.dismiss();
        }
        AppWidgetHostView view = widgets.remove(key);
        if (view == null) return;
        home.removeView(view);
        Collections.replaceAll(slots, key, "");
        saveSlots();
        home.snapTo(Math.round(home.scroll / home.panes) * home.panes);
    }

    void dropApp() {
        int to = home.slotAt(home.dragX, home.dragY);
        App there = appAt(to);
        if (to >= 0 && to != heldFrom && widgetAt(to) == null) {
            if (heldFrom >= 0) put(heldFrom, there == null ? "" : there.key);   // swap
            put(there == null || heldFrom >= 0 ? to : firstFree(to / PER * PER), held);
        }
    }

    void finishDrag(boolean drop) {
        home.setDragEdge(0);
        if (home.dragWidget != null) {
            if (drop) home.dropWidget();
            home.dragWidget = null;
        } else if (drop) dropApp();
        dragging = false;
        held = null;
        home.invalidate();
        home.snapTo(Math.round(home.scroll / home.panes) * home.panes);
    }

    String keyAt(int s) { return s >= 0 && s < slots.size() ? slots.get(s) : ""; }
    App appAt(int s) { return apps.get(keyAt(s)); }
    AppWidgetHostView widgetAt(int s) { return widgets.get(keyAt(s)); }
    boolean occupied(int s) { return appAt(s) != null || widgetAt(s) != null; }

    int firstFree(int s) {
        while (occupied(s)) s++;
        return s;
    }

    int usedPages() {
        int n = 0;
        for (int s = 0; s < slots.size(); s++) if (occupied(s)) n = s / PER + 1;
        return n;
    }

    void put(int s, String key) {
        setSlot(s, key);
        saveSlots();
    }

    void setSlot(int s, String key) {
        while (slots.size() <= s) slots.add("");
        slots.set(s, key);
    }

    void saveSlots() {
        prefs.edit().putString("slots", String.join("\n", slots)).putInt("cols", COLS).putInt("rows", ROWS).apply();
        home.invalidate();
    }

    /** The saved home layout. One saved on a smaller grid (4×5, before "cols" and "rows" were saved too) keeps each
     *  app's page, row and column; the grid only ever grew. */
    void loadSlots() {
        String[] saved = prefs.getString("slots", "").split("\n", -1);
        int cols = prefs.getInt("cols", 4), per = cols * prefs.getInt("rows", 5);
        for (int s = 0; s < saved.length; s++) {
            if (saved[s].isEmpty()) continue;
            int to = s / per * PER + s % per / cols * COLS + s % cols;
            setSlot(to, saved[s]);
        }
    }

    TextView label(Context c) {
        TextView t = new TextView(c);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setCompoundDrawablePadding(dp(6));
        t.setPadding(dp(4), dp(12), dp(4), dp(12));
        return t;
    }

    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /**
     * The home screen, drawn directly: one page per pane, two panes (adjacent pages) on wide screens. Pages run right
     * to left, for the right thumb: the first is on the right, unfolded too, and the next ones come in from the left.
     */
    class Home extends ViewGroup {
        int panes = 1, mode;   // mode of the current touch: 0 undecided, 1 paging, 2 vertical, 3 holding, 4 swiped
        float pw, cw, ch;      // page, cell width and cell height
        float scroll;          // index of the rightmost visible page
        float x0, y0, scroll0, dragX, dragY;
        AppWidgetHostView dragWidget;
        Size dragSize;
        float grabX, grabY;
        int dragEdge;
        ValueAnimator snap;
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final VelocityTracker velocity = VelocityTracker.obtain();
        final Runnable longPress = () -> {
            int s = slotAt(x0, y0);
            mode = 3;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            AppWidgetHostView widget = widgetAt(s);
            if (widget != null) {
                held = slots.get(s);
                heldFrom = slots.indexOf(held);
                menu = new PopupMenu(Launcher.this, widget);
                menu.getMenu().add("Remove from home").setOnMenuItemClickListener(i -> {
                    int id = widget.getAppWidgetId();
                    host.deleteAppWidgetId(id);
                    removeWidget(id);
                    return true;
                });
                menu.setOnDismissListener(p -> menu = null);
                menu.show();
                return;
            }
            if (appAt(s) == null) {   // an empty spot
                anchor.setTranslationX(x0 - iconSize / 2f);
                anchor.setTranslationY(y0 - iconSize / 2f);
                homeMenu(s);
                return;
            }
            anchor.setTranslationX(cellX(s) + (cw - iconSize) / 2);
            anchor.setTranslationY(cellY(s) + (ch - iconSize) / 2);
            hold(slots.get(s), s, anchor);
        };

        Home() {
            super(Launcher.this);
            text.setColor(Color.WHITE);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics()));
            text.setShadowLayer(dp(3), 0, dp(1), 0x99000000);
            paint.setColor(Color.WHITE);
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            if (dragging) finishDrag(false);
            if (snap != null) snap.cancel();
            // Two pages side by side on a big screen: an unfolded foldable (or a tablet). Folding moves us to the
            // cover screen, a new, narrower size: the window size is what tells which screen we are on.
            panes = w >= dp(600) && h >= dp(500) ? 2 : 1;
            Log.i("uchikado", "screen " + w + "x" + h + ": " + panes + " page(s), " + foldState());
            pw = (float) w / panes;
            cw = pw / COLS;
            ch = (h - dp(40)) / (float) ROWS;              // room for the dots
            scroll = Math.min((int) scroll / panes * panes, pages() - panes);
            if (picker != null) picker.notifyDataSetChanged();
        }

        // The saved corners determine the actual footprint, even after a screen size change.
        Size footprint(int start) {
            int end = slots.lastIndexOf(slots.get(start));
            return new Size(end % COLS - start % COLS + 1, end / COLS - start / COLS + 1);
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            float density = getResources().getDisplayMetrics().density;
            widgets.forEach((key, view) -> {
                int start = slots.indexOf(key);
                Size size = footprint(start);
                int w = Math.round(size.getWidth() * cw);
                int h = Math.round(size.getHeight() * ch);
                if (w != view.getWidth() || h != view.getHeight())
                    view.updateAppWidgetSize(new Bundle(), List.of(new SizeF(w / density, h / density)));
                view.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                int x = Math.round(cellX(start) - scroll * pw), y = Math.round(cellY(start));  // scroll in dispatchDraw
                view.layout(x, y, x + w, y + h);
            });
        }

        int span(int cells, int minPixels, float cellSize, int limit) {
            if (cells <= 0) cells = (int) Math.ceil(minPixels / cellSize);
            return Math.max(1, Math.min(cells, limit));
        }

        Size widgetSize(AppWidgetProviderInfo info) {
            return new Size(span(info.targetCellWidth, info.minWidth, cw, COLS),
                    span(info.targetCellHeight, info.minHeight, ch, ROWS));
        }

        boolean widgetFits(int start, Size size, String moving) {
            for (int y = 0; y < size.getHeight(); y++) for (int x = 0; x < size.getWidth(); x++) {
                int s = start + y * COLS + x;
                if (occupied(s) && !keyAt(s).equals(moving)) return false;
            }
            return true;
        }

        void writeWidget(String key, int start, Size size) {
            for (int y = 0; y < size.getHeight(); y++) for (int x = 0; x < size.getWidth(); x++)
                setSlot(start + y * COLS + x, key);
            saveSlots();
            requestLayout();
        }

        // Prefer the nearest free rectangle on the pressed page, then try the other home pages.
        int widgetStart(int slot, Size size) {
            int maxX = COLS - size.getWidth(), maxY = ROWS - size.getHeight();
            int col = Math.min(slot % COLS, maxX), row = Math.min(slot % PER / COLS, maxY);
            int count = pages();
            for (int i = 0; i < count; i++) {
                int first = (slot / PER + i) % count * PER;
                int best = -1, distance = Integer.MAX_VALUE;
                for (int y = 0; y <= maxY; y++) for (int x = 0; x <= maxX; x++) {
                    int d = Math.abs(x - col) + Math.abs(y - row);
                    int start = first + y * COLS + x;
                    if (d >= distance || !widgetFits(start, size, null)) continue;
                    if (d == 0) return start;
                    best = start;
                    distance = d;
                }
                if (best >= 0) return best;
            }
            return -1;
        }

        void placeWidget(int id, AppWidgetProviderInfo info, int slot) {
            Size size = widgetSize(info);
            int start = widgetStart(slot, size);
            if (start < 0) {
                Toast.makeText(Launcher.this, "No room on home screen", Toast.LENGTH_SHORT).show();
                host.deleteAppWidgetId(id);
                return;
            }
            writeWidget("widget:" + id, start, size);
            showWidget(id, info);
            int page = start / PER / panes * panes;
            if (page != scroll) snapTo(page);
        }

        int pages() {   // while dragging there is one more, empty page to drop onto
            int n = Math.max(1, usedPages() + (dragging ? 1 : 0));
            return (n + panes - 1) / panes * panes;
        }

        float pageX(int page) { return (panes - 1 - page + scroll) * pw; }   // its left edge

        float cellX(int s) { return pageX(s / PER) + s % COLS * cw; }

        float cellY(int s) { return s % PER / COLS * ch; }

        int slotAt(float x, float y) {
            if (x < 0 || x >= getWidth() || y < 0 || y >= ROWS * ch) return -1;
            int page = (int) Math.ceil(panes + scroll - x / pw) - 1, row = (int) (y / ch);
            int col = Math.min(COLS - 1, (int) ((x - pageX(page)) / cw));
            return page < 0 || page >= pages() ? -1 : page * PER + row * COLS + col;
        }

        @Override protected void dispatchDraw(Canvas c) {
            int first = (int) Math.max(0, scroll);
            for (int s = first * PER; s < (first + panes + 1) * PER; s++) {
                App a = appAt(s);
                if (a != null && !(dragging && s == heldFrom)) drawApp(c, a, cellX(s) + cw / 2, cellY(s) + ch / 2);
            }
            for (AppWidgetHostView view : widgets.values()) {
                boolean moving = view == dragWidget;
                view.setTranslationX(moving ? dragX - grabX - view.getLeft() : scroll * pw);
                view.setTranslationY(moving ? dragY - grabY - view.getTop() : 0);
                view.setAlpha(moving ? .82f : 1f);
            }
            super.dispatchDraw(c);
            if (dragWidget != null) {
                int t = widgetTarget();
                if (t >= 0) {
                    float x = cellX(t), y = cellY(t);
                    paint.setColor(widgetFits(t, dragSize, held) ? Color.WHITE : 0xffff6868);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(2));
                    c.drawRoundRect(x + dp(2), y + dp(2), x + dragSize.getWidth() * cw - dp(2),
                            y + dragSize.getHeight() * ch - dp(2), dp(16), dp(16), paint);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.WHITE);
                }
            } else if (dragging) {
                int t = slotAt(dragX, dragY);
                paint.setAlpha(40);
                if (t >= 0 && widgetAt(t) == null) c.drawRoundRect(cellX(t), cellY(t), cellX(t) + cw, cellY(t) + ch, dp(16), dp(16), paint);
                drawApp(c, apps.get(held), dragX, dragY);
            }
            int n = pages(), on = Math.round(scroll);
            for (int i = 0; i < n; i++) {
                paint.setAlpha(i >= on && i < on + panes ? 255 : 100);
                c.drawCircle(getWidth() / 2f + ((n - 1) / 2f - i) * dp(16), getHeight() - dp(20), dp(3.5f), paint);
            }
        }

        void drawApp(Canvas c, App a, float cx, float cy) {   // the icon, and its name under it if names are on
            float k = Math.min(1, Math.min(cw * .75f, ch * (names ? .6f : .75f)) / iconSize), size = iconSize * k;
            float top = cy - (size + (names ? dp(6) + text.getTextSize() : 0)) / 2;
            c.save();
            c.translate(cx - size / 2, top);
            c.scale(k, k);
            a.icon().draw(c);
            c.restore();
            if (!names) return;
            CharSequence name = TextUtils.ellipsize(a.label, text, cw - dp(8), TextUtils.TruncateAt.END);
            c.drawText(name, 0, name.length(), cx, top + size + dp(4) + text.getTextSize(), text);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            return mode == 1 || mode == 3;   // take paging and long presses from widgets
        }

        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) velocity.clear();
            velocity.addMovement(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (snap != null) snap.cancel();
                    x0 = x;
                    y0 = y;
                    scroll0 = scroll;
                    mode = 0;
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (mode == 0 && Math.hypot(x - x0, y - y0) > slop) {
                        removeCallbacks(longPress);
                        mode = Math.abs(x - x0) > Math.abs(y - y0) ? 1 : 2;
                    }
                    if (mode == 2 && widgetAt(slotAt(x0, y0)) == null && Math.abs(y - y0) > dp(80)) {
                        mode = 4;
                        Log.i("uchikado", y < y0 ? "swipe up: search" : "swipe down: notifications");
                        if (y < y0) search(true);
                        else notifications();
                    }
                    if (mode == 1) {
                        // pulled right: the pages on the left come in. Never past the first or last: with one
                        // page (or pair) it stays still, no bounce. Dragging adds a page to go to
                        scroll = Math.max(0, Math.min(pages() - panes, scroll0 + (x - x0) / pw));
                        invalidate();
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    int s = slotAt(x, y);
                    if (mode == 0 && appAt(s) != null)
                        launch(appAt(s), this, new Rect((int) cellX(s), (int) cellY(s), (int) (cellX(s) + cw), (int) (cellY(s) + ch)));
                    // fall through
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(longPress);
                    if (mode == 1) {   // settle on a page (pair of pages when unfolded); a fling goes one further
                        velocity.computeCurrentVelocity(1000);
                        float v = velocity.getXVelocity(), g = scroll / panes;
                        snapTo((int) (Math.abs(v) < dp(300) ? Math.round(g) : v > 0 ? Math.ceil(g) : Math.floor(g)) * panes);
                    }
            }
            super.dispatchTouchEvent(e);   // widgets handle their own taps and vertical scrolling
            return true;
        }

        void snapTo(int page) {
            if (snap != null) snap.cancel();
            snap = ValueAnimator.ofFloat(scroll, Math.max(0, Math.min(page, pages() - panes))).setDuration(250);
            snap.addUpdateListener(a -> {
                scroll = (float) a.getAnimatedValue();
                invalidate();
            });
            snap.start();
        }

        void startDrag() {
            dragWidget = widgets.get(held);
            if (dragWidget == null) return;
            dragSize = footprint(heldFrom);
            grabX = x0 - cellX(heldFrom);
            grabY = y0 - cellY(heldFrom);
            dragWidget.bringToFront();
        }

        // Snap the top left to the grid, keeping the entire widget on the page under the finger.
        int widgetTarget() {
            int slot = slotAt(dragX, dragY);
            if (slot < 0) return -1;
            int page = slot / PER;
            int col = Math.round((dragX - grabX - pageX(page)) / cw);
            int row = Math.round((dragY - grabY) / ch);
            col = Math.max(0, Math.min(COLS - dragSize.getWidth(), col));
            row = Math.max(0, Math.min(ROWS - dragSize.getHeight(), row));
            return page * PER + row * COLS + col;
        }

        void dropWidget() {
            int to = widgetTarget();
            if (to < 0 || to == heldFrom || !widgetFits(to, dragSize, held)) return;
            Collections.replaceAll(slots, held, "");
            writeWidget(held, to, dragSize);
        }

        // Keep turning pages while the finger rests at the edge, even without more MOVE events.
        final Runnable turnPage = new Runnable() {
            @Override public void run() {
                int page = Math.round(scroll / panes) * panes + dragEdge * panes;
                if (page < 0 || page > pages() - panes) return;
                snapTo(page);
                postDelayed(this, 700);
            }
        };

        void setDragEdge(int edge) {
            if (dragEdge == edge) return;
            dragEdge = edge;
            removeCallbacks(turnPage);
            if (edge != 0) postDelayed(turnPage, 500);
        }

        void dragTo(float rawX, float rawY) {
            int[] at = new int[2];
            getLocationOnScreen(at);
            dragX = rawX - at[0];
            dragY = rawY - at[1];
            setDragEdge(dragX < cw / 3 ? 1 : dragX > getWidth() - cw / 3 ? -1 : 0);
            invalidate();
        }
    }
}
