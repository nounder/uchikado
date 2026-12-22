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
import android.content.res.Configuration;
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
import android.util.SizeF;
import android.util.TypedValue;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * A minimal home screen.
 * Home: pages of apps and widgets, page dots, drag and drop; two pages side by side when unfolded.
 * Swipe up: search all apps, keyboard open. Dismissing the keyboard goes back home. Swipe down: the notifications.
 * Foldables: detected by their hinge sensor, which also gives the posture (folded, half open, open).
 * Hold an app: its app actions (shortcuts), add to / remove from home, uninstall. Hold and move: drag it.
 * Hold an empty spot: add a widget, toggle app names or edge swipes. Hold a widget to move or remove it.
 */
public class Launcher extends Activity {
    // One home page. Cells come out about square on a foldable's either screen, so icons are as far apart down as across.
    static final int COLS = HomeModel.COLS, ROWS = HomeModel.ROWS, PER = HomeModel.PER;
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
    TextView notice;      // over the page dots: edge swipes need their service turned on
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
    int densityDpi, uiMode;    // as of the last configuration: icons are reloaded when either changes
    float fontScale;
    SensorManager sensors;
    Sensor hinge;              // only foldables have one
    float hingeAngle = 180;    // 0 = closed, 180 = flat
    int loggedHinge = Integer.MIN_VALUE;
    Edge edge;                 // outlives this activity: Back.edge

    final IntPredicate occupied = this::occupied;
    final OnBackInvokedCallback onBack = () -> { if (searching) search(false); };
    final SensorEventListener hingeMoved = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            hingeAngle = e.values[0];
            int deg = Math.round(hingeAngle);
            if (deg == loggedHinge) return;
            loggedHinge = deg;
            Log.i("uchikado", "fold: " + foldState() + " (" + deg + "°)");
        }
        @Override public void onAccuracyChanged(Sensor s, int accuracy) { }
    };

    final LauncherApps.Callback appsChanged = new AppsChanged(this::loadApps);

    /** Reloads the apps: the changed package, or null for all of them. */
    static final class AppsChanged extends LauncherApps.Callback {
        final Consumer<String> load;

        AppsChanged(Consumer<String> load) { this.load = load; }

        @Override public void onPackageRemoved(String p, UserHandle u) { load.accept(p); }
        @Override public void onPackageAdded(String p, UserHandle u) { load.accept(p); }
        @Override public void onPackageChanged(String p, UserHandle u) { load.accept(p); }
        @Override public void onPackagesAvailable(String[] p, UserHandle u, boolean r) { load.accept(null); }
        @Override public void onPackagesUnavailable(String[] p, UserHandle u, boolean r) { load.accept(null); }
    }

    /** Knows nothing of the activity: the edge picker keeps the apps after Android destroys it. */
    static final class App {
        final LauncherActivityInfo info;
        final String key, label;
        Drawable icon, gridIcon;

        App(LauncherActivityInfo i) {
            info = i;
            key = i.getComponentName().flattenToShortString();
            label = i.getLabel().toString();
        }

        Drawable icon(int size) {   // loaded on first use. Only ever drawn straight onto the home canvas
            if (icon == null) icon = info.getIcon(0);
            icon.setBounds(0, 0, size, size);
            return icon;
        }

        /** A drawable of its own, for whoever sets a callback or an alpha on it: never the one Home draws. */
        Drawable ownIcon(int size) {
            Drawable.ConstantState state = icon(size).getConstantState();
            Drawable own = state != null ? state.newDrawable().mutate() : info.getIcon(0);
            own.setBounds(0, 0, size, size);
            return own;
        }

        Drawable gridIcon(int size) {   // the search grid's
            if (gridIcon == null) gridIcon = ownIcon(size);
            return gridIcon;
        }
    }

    /** One daemon thread for slow reads (the recent apps, widget previews), off the main thread. */
    static ExecutorService worker(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // From the application: the apps' LauncherActivityInfo must not hold on to this activity.
        la = getApplicationContext().getSystemService(LauncherApps.class);
        prefs = getPreferences(MODE_PRIVATE);
        loadSlots();
        names = prefs.getBoolean("names", false);
        iconSize = dp(56);
        slop = ViewConfiguration.get(this).getScaledTouchSlop();
        densityDpi = getResources().getConfiguration().densityDpi;
        uiMode = getResources().getConfiguration().uiMode;
        fontScale = getResources().getConfiguration().fontScale;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, onBack);
        sensors = getSystemService(SensorManager.class);
        hinge = sensors.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
        // The edge handle stays over other apps when Android destroys this activity: one per process.
        if (Back.edge == null) Back.edge = new Edge(getApplicationContext(), prefs);
        edge = Back.edge;
        edge.attach(this);

        edgeToEdge(getWindow());   // over the wallpaper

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
                t.setCompoundDrawables(null, results.get(i).gridIcon(iconSize), null, null);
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

        notice = new TextView(this);
        notice.setText("Edge swipes are off. Tap to turn on “Uchikado”");
        notice.setTextColor(Color.WHITE);
        notice.setTextSize(14);
        notice.setSingleLine();
        notice.setEllipsize(TextUtils.TruncateAt.END);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(dp(20), 0, dp(20), 0);
        GradientDrawable dark = new GradientDrawable();
        dark.setColor(0xE6202124);
        dark.setCornerRadius(dp(20));
        notice.setBackground(dark);
        notice.setVisibility(View.GONE);
        notice.setOnClickListener(v -> edge.openServices());

        root = new FrameLayout(this);
        root.addOnLayoutChangeListener((v, x, y, r, b, ox, oy, or, ob) -> edge.updateHomeEdge());
        root.addView(home = new Home());
        root.addView(notice, new FrameLayout.LayoutParams(-2, dp(40), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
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
        // Bring the layout and the host's widget IDs back in step: an uninstalled provider, a crash mid-way.
        AppWidgetManager manager = AppWidgetManager.getInstance(this);
        HomeModel.WidgetCleanup cleanup = HomeModel.reconcileWidgets(slots, host.getAppWidgetIds(),
                prefs.getInt("pendingWidget", 0), id -> manager.getAppWidgetInfo(id) != null);
        for (int id : cleanup.validToShow()) {
            AppWidgetProviderInfo info = manager.getAppWidgetInfo(id);
            if (info != null) showWidget(id, info);
        }
        for (int id : cleanup.orphanIdsToDelete()) host.deleteAppWidgetId(id);
        if (cleanup.slotsModified()) saveSlots();
        loadApps(null);
        la.registerCallback(appsChanged);
    }

    /** Always edge to edge: without the scrim Android puts behind three-button navigation. */
    static void edgeToEdge(Window w) {
        w.setNavigationBarContrastEnforced(false);
    }

    /** Dark mode and the other changes the manifest has us handle: reload the icons, which may be themed. */
    @Override public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        boolean density = cfg.densityDpi != densityDpi;
        boolean font = cfg.fontScale != fontScale;
        boolean night = ((cfg.uiMode ^ uiMode) & Configuration.UI_MODE_NIGHT_MASK) != 0;
        densityDpi = cfg.densityDpi;
        fontScale = cfg.fontScale;
        uiMode = cfg.uiMode;
        iconSize = dp(56);
        slop = ViewConfiguration.get(this).getScaledTouchSlop();
        if (density || font) {
            ViewGroup.LayoutParams lp = anchor.getLayoutParams();
            lp.width = lp.height = iconSize;
            anchor.setLayoutParams(lp);
            home.textMetrics();
            home.requestLayout();
        }
        if (density || night) {
            for (App a : apps.values()) a.icon = a.gridIcon = null;
            adapter.notifyDataSetChanged();
            home.invalidate();
        }
        edge.sync(this);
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
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(onBack);
        if (menu != null) menu.dismiss();
        if (picker != null) picker.dialog.dismiss();
        la.unregisterCallback(appsChanged);
        edge.detach(this);   // the handle stays, over other apps
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent intent) {   // home button while we are already open
        super.onNewIntent(intent);
        if (menu != null) menu.dismiss();
        if (picker != null) picker.dialog.dismiss();
        edge.cancelSwipes();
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
        } else {
            getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            query.clearFocus();
        }
        if (fade != null) fade.cancel();
        fade = ValueAnimator.ofFloat(shown, on ? 1 : 0).setDuration(200);
        fade.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            panel.setAlpha(shown);
            home.setAlpha(1 - shown);
            notice.setAlpha(1 - shown);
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
        String q = query.getText().toString().trim().toLowerCase(Locale.ROOT);
        results.clear();
        for (App a : sorted) if (a.label.toLowerCase(Locale.ROOT).contains(q)) results.add(a);
        results.sort(Comparator.comparing(a -> !a.label.toLowerCase(Locale.ROOT).startsWith(q)));
        adapter.notifyDataSetChanged();
        grid.setSelection(0);
    }

    void loadApps(String changedPackage) {
        loadCatalog(la, apps, sorted, changedPackage);
        if (held != null && !held.startsWith("widget:") && !apps.containsKey(held)) {   // uninstalled in our hand
            if (dragging) finishDrag(false);
            else held = null;
            if (menu != null) menu.dismiss();
        }
        filter();
        home.invalidate();
        edge.sync(this);
    }

    /** All apps with a launcher icon, into apps and sorted. Those already there keep their loaded icons, except
     *  the changed package's. */
    static void loadCatalog(LauncherApps la, Map<String, App> apps, List<App> sorted, String changedPackage) {
        Map<String, App> old = new HashMap<>(apps);
        apps.clear();
        sorted.clear();
        for (LauncherActivityInfo i : la.getActivityList(null, Process.myUserHandle())) {
            App a = old.get(i.getComponentName().flattenToShortString());
            if (a == null || i.getComponentName().getPackageName().equals(changedPackage)) a = new App(i);
            apps.put(a.key, a);
            sorted.add(a);
        }
        sorted.sort((x, y) -> x.label.compareToIgnoreCase(y.label));
    }

    void launch(App a, View from, Rect r) { launch(la, a, from, r); }

    static void launch(LauncherApps la, App a, View from, Rect r) {
        try {
            la.startMainActivity(a.info.getComponentName(), a.info.getUser(), null,
                    ActivityOptions.makeScaleUpAnimation(from, r.left, r.top, r.width(), r.height()).toBundle());
        } catch (RuntimeException ignored) { }   // uninstalled meanwhile
    }

    /** Popup for a held app: its app actions, add to / remove from home, uninstall. */
    void hold(String key, int from, View at) {
        App a = apps.get(key);
        if (a == null) return;   // uninstalled under the finger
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
        menu.getMenu().add("Edge swipes").setCheckable(true).setChecked(edge.wanted())
                .setOnMenuItemClickListener(i -> { edge.toggle(); return true; });
        menu.setOnDismissListener(p -> menu = null);
        menu.show();
    }

    void pickWidget(int slot, String pkg) {
        search(false);
        picker = new WidgetPicker(this, slot, pkg);   // forgets itself here when dismissed
        picker.dialog.show();
    }

    /** Allocate only after selection. Keep the ID and cell across Android's permission and setup screens. */
    @SuppressWarnings("deprecation")   // startActivityForResult: its replacement needs androidx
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

    @SuppressWarnings("deprecation")   // as above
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
        if (HomeModel.dropApp(slots, heldFrom, held, to, there == null ? null : there.key, widgetAt(to) != null,
                occupied)) saveSlots();
    }

    void finishDrag(boolean drop) {
        home.setDragEdge(0);
        if (home.dragWidget != null) {
            if (drop) home.dropWidget();
            home.dragWidget = null;
        } else if (drop && apps.containsKey(held)) dropApp();
        dragging = false;
        held = null;
        home.invalidate();
        home.snapTo(Math.round(home.scroll / home.panes) * home.panes);
    }

    String keyAt(int s) { return HomeModel.keyAt(slots, s); }
    App appAt(int s) { return apps.get(keyAt(s)); }
    AppWidgetHostView widgetAt(int s) { return widgets.get(keyAt(s)); }
    boolean occupied(int s) { return appAt(s) != null || widgetAt(s) != null; }

    int firstFree(int s) { return HomeModel.firstFree(s, occupied); }

    int usedPages() { return HomeModel.usedPages(slots.size(), occupied); }

    void put(int s, String key) {
        setSlot(s, key);
        saveSlots();
    }

    void setSlot(int s, String key) { HomeModel.setSlot(slots, s, key); }

    void saveSlots() {
        prefs.edit().putString("slots", String.join("\n", slots)).putInt("cols", COLS).putInt("rows", ROWS).apply();
        home.invalidate();
        edge.sync(this);
    }

    /** The saved home layout. One saved on a smaller grid (4×5, before "cols" and "rows" were saved too) keeps each
     *  app's page, row and column; the grid only ever grew. */
    void loadSlots() {
        slots.addAll(HomeModel.migrateSlots(prefs.getString("slots", null), prefs.getInt("cols", 4),
                prefs.getInt("rows", 5)));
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
        HomeModel.CellSpan dragSize;
        float grabX, grabY;
        int dragEdge;
        ValueAnimator snap;
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        VelocityTracker velocity;   // only during a touch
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
            textMetrics();
            paint.setColor(Color.WHITE);
        }

        void textMetrics() {   // again when the screen density changes
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics()));
            text.setShadowLayer(dp(3), 0, dp(1), 0x99000000);
        }

        void recycleVelocity() {
            if (velocity != null) velocity.recycle();
            velocity = null;
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(longPress);
            removeCallbacks(turnPage);
            recycleVelocity();
            super.onDetachedFromWindow();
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
            scroll = HomeModel.clampScrollOnResize(scroll, panes, pages());
            if (picker != null) picker.notifyDataSetChanged();
        }

        // The saved corners determine the actual footprint, even after a screen size change. Null: nothing there.
        HomeModel.CellSpan footprint(int start) { return HomeModel.footprint(slots, start); }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            float density = getResources().getDisplayMetrics().density;
            widgets.forEach((key, view) -> {
                int start = slots.indexOf(key);
                HomeModel.CellSpan size = start < 0 ? null : footprint(start);
                if (size == null) return;   // not in the layout (any more): leave it where it is
                int w = Math.round(size.width() * cw);
                int h = Math.round(size.height() * ch);
                if (w != view.getWidth() || h != view.getHeight())
                    view.updateAppWidgetSize(new Bundle(), List.of(new SizeF(w / density, h / density)));
                view.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                int x = Math.round(cellX(start) - scroll * pw), y = Math.round(cellY(start));  // scroll in dispatchDraw
                view.layout(x, y, x + w, y + h);
            });
        }

        HomeModel.CellSpan widgetSize(AppWidgetProviderInfo info) {
            return new HomeModel.CellSpan(HomeModel.span(info.targetCellWidth, info.minWidth, cw, COLS),
                    HomeModel.span(info.targetCellHeight, info.minHeight, ch, ROWS));
        }

        boolean widgetFits(int start, HomeModel.CellSpan size, String moving) {
            return HomeModel.widgetFits(slots, start, size, moving, occupied);
        }

        void writeWidget(String key, int start, HomeModel.CellSpan size) {
            for (int y = 0; y < size.height(); y++) for (int x = 0; x < size.width(); x++)
                setSlot(start + y * COLS + x, key);
            saveSlots();
            requestLayout();
        }

        // Prefer the nearest free rectangle on the pressed page, then try the other home pages. -1: no room.
        int widgetStart(int slot, HomeModel.CellSpan size) {
            return HomeModel.widgetStart(slots, slot, size, pages(), occupied);
        }

        void placeWidget(int id, AppWidgetProviderInfo info, int slot) {
            HomeModel.CellSpan size = widgetSize(info);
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

        // while dragging there is one more, empty page to drop onto
        int pages() { return HomeModel.pages(usedPages(), panes, dragging); }

        float cellX(int s) { return HomeModel.cellX(s, panes, scroll, pw, cw); }

        float cellY(int s) { return HomeModel.cellY(s, ch); }

        int slotAt(float x, float y) {
            return HomeModel.slotAt(x, y, getWidth(), panes, scroll, pw, cw, ch, pages());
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
                    c.drawRoundRect(x + dp(2), y + dp(2), x + dragSize.width() * cw - dp(2),
                            y + dragSize.height() * ch - dp(2), dp(16), dp(16), paint);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Color.WHITE);
                }
            } else if (dragging) {
                int t = slotAt(dragX, dragY);
                paint.setAlpha(40);
                if (t >= 0 && widgetAt(t) == null) c.drawRoundRect(cellX(t), cellY(t), cellX(t) + cw, cellY(t) + ch, dp(16), dp(16), paint);
                App dragged = apps.get(held);
                if (dragged != null) drawApp(c, dragged, dragX, dragY);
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
            a.icon(iconSize).draw(c);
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
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                recycleVelocity();
                velocity = VelocityTracker.obtain();
            }
            if (velocity != null) velocity.addMovement(e);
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
                    endTouch();
                    break;
                case MotionEvent.ACTION_CANCEL:
                    endTouch();
                    break;
                default:
            }
            super.dispatchTouchEvent(e);   // widgets handle their own taps and vertical scrolling
            return true;
        }

        void endTouch() {
            removeCallbacks(longPress);
            if (mode == 1) {   // settle on a page (pair of pages when unfolded); a fling goes one further
                float v = 0;
                if (velocity != null) {
                    velocity.computeCurrentVelocity(1000);
                    v = velocity.getXVelocity();
                }
                snapTo(HomeModel.flingSnapPage(scroll, v, dp(300), panes));
            }
            recycleVelocity();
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
            if (dragSize == null) {   // not in the layout: nothing to move
                dragWidget = null;
                return;
            }
            grabX = x0 - cellX(heldFrom);
            grabY = y0 - cellY(heldFrom);
            dragWidget.bringToFront();
        }

        // Snap the top left to the grid, keeping the entire widget on the page under the finger.
        int widgetTarget() {
            return HomeModel.widgetTarget(dragX, dragY, grabX, grabY, dragSize, getWidth(), panes, scroll, pw, cw, ch,
                    pages());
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
