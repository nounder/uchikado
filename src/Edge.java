package app.uchikado;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.LauncherApps;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Home detects swipes directly. Over other apps a transparent input window detects the same gesture.
 * The picker itself exists only during a swipe and its dismissal.
 * Both are accessibility overlays, windows of the Back service: Android posts no "displaying over other apps"
 * notification for those, and they need no permission of their own. They lie above the keyboard, the system bars,
 * the notification shade and the lock screen.
 * One per process (Back.edge), on the application's context: the handle stays over other apps when Android destroys
 * the stopped launcher activity, which attaches itself here while it exists. */
class Edge {
    static final int BACK_LIT = -2, HOME_LIT = -3;  // straight in: back once pulled in a little, then home
    static final int DARK = 0x202124;
    final Context app;
    final LauncherApps la;
    SharedPreferences prefs;     // the launcher's own: opened there, never here
    Launcher home;               // null while Android has destroyed the activity
    // What the picker shows, as of the launcher's last change. Each is replaced whole, never modified: the recent
    // apps are matched against sorted on another thread.
    volatile List<Launcher.App> sorted = List.of();
    Map<String, Launcher.App> apps = Map.of();
    List<String> slots = List.of();
    int iconSize, slop;
    Context c;                   // window context for our overlay windows: they live on when the launcher is behind
    WindowManager wm;
    Back owner;                  // the service c is from: its windows go with it, and the next one has another token
    int displayId = Display.INVALID_DISPLAY;   // the screen c and wm are for
    boolean onHome, enabled;
    final Swipe homeSwipe = new Swipe();
    Handle handle;   // input only, while another app is in front
    Picker picker, closing;      // the current picker and any unfinished dismissal
    Outputs outputs;             // the output panel, while open
    final ExecutorService reader = Launcher.worker("uchikado-recents");
    Future<Seen> fetching;                      // the recent apps and media being read, or read and not yet shown
    List<Launcher.App> recents = List.of();     // as last read. Null: not allowed
    Media.Playing playing;                      // as last read. Null: nothing playing, or not allowed
    // Without an activity nobody else hears of installed and removed apps.
    final LauncherApps.Callback appsChanged = new Launcher.AppsChanged(this::reloadApps);

    Edge(Context app, SharedPreferences prefs) {
        this.app = app;
        this.prefs = prefs;
        la = app.getSystemService(LauncherApps.class);
    }

    /** Built when Android starts the process for Back alone, before Launcher has opened. */
    static Edge fromDisk(Context app) {
        SharedPreferences prefs = app.getSharedPreferences("Launcher", Context.MODE_PRIVATE);
        Edge e = new Edge(app, prefs);
        e.iconSize = Math.round(56 * app.getResources().getDisplayMetrics().density);
        e.slop = ViewConfiguration.get(app).getScaledTouchSlop();
        e.slots = List.copyOf(HomeModel.migrateSlots(prefs.getString("slots", null),
                prefs.getInt("cols", 4), prefs.getInt("rows", 5)));
        e.reloadApps(null);
        e.la.registerCallback(e.appsChanged);
        return e;
    }

    void attach(Launcher l) {
        if (home == l) return;
        if (home != null) clearHomeEffects();
        else la.unregisterCallback(appsChanged);   // no-op if it never was
        homeSwipe.cancel();
        home = l;
        onHome = false;
        sync(l);
    }

    /** The launcher's apps, layout and sizes changed. */
    void sync(Launcher l) {
        if (home != l) return;
        prefs = l.prefs;
        apps = Map.copyOf(l.apps);
        sorted = List.copyOf(l.sorted);
        slots = List.copyOf(l.slots);
        iconSize = l.iconSize;
        slop = l.slop;
    }

    /** The activity is being destroyed. Over other apps the handle and the picker carry on without it. */
    void detach(Launcher l) {
        if (home != l) return;
        homeSwipe.cancel();
        clearHomeEffects();
        home = null;
        onHome = false;
        la.registerCallback(appsChanged);
        update();
    }

    void reloadApps(String changedPackage) {
        Map<String, Launcher.App> all = new HashMap<>(apps);
        List<Launcher.App> byLabel = new ArrayList<>();
        Launcher.loadCatalog(la, all, byLabel, changedPackage);
        apps = Map.copyOf(all);
        sorted = List.copyOf(byLabel);
    }

    /** Undo the blur a picker put on the launcher's own views. */
    void clearHomeEffects() {
        if (home != null && home.root != null) home.root.setRenderEffect(null);
        if (picker != null) picker.homeBlur = 0;
        if (closing != null) closing.homeBlur = 0;
    }

    // The overlay can move to another screen while the launcher's activity is stopped.
    int dp(float value) {   // c goes with the service: a window on its way out may still ask
        return Math.round(value * (c != null ? c : app).getResources().getDisplayMetrics().density);
    }

    boolean wanted() { return prefs.getBoolean("edge", true); }

    /** Edge swipes are turned on, but the service they need is not: only the user can turn it on again. */
    boolean needsService() { return wanted() && Back.on == null && !Back.allowed(app); }

    /** The launcher's screen, or the default one without it. */
    Display target() {
        Display d = home != null ? home.getDisplay() : null;
        return d != null ? d : app.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
    }

    void update() {
        Back service = Back.on;
        enabled = wanted() && service != null;
        if (home != null) home.notice.setVisibility(needsService() ? View.VISIBLE : View.GONE);
        if (!enabled) {
            remove();
            return;
        }
        Display target = target();
        if (c != null && (service != owner || (target != null && target.getDisplayId() != displayId))) {
            removeWindows();   // on the old screen or of the last service, through its window manager
            c = null;
            wm = null;
        }
        if (c == null) {
            if (target == null) {   // no screen at all
                remove();
                return;
            }
            // Only the service's own context carries the token Android wants on an accessibility overlay.
            c = service.createWindowContext(target, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
            wm = c.getSystemService(WindowManager.class);
            displayId = target.getDisplayId();
            owner = service;
        }
        if (onHome) {
            removeHandle();
        } else if (handle == null) {
            homeSwipe.cancel();
            Handle h = new Handle();
            try {
                wm.addView(h, h.lp);
                handle = h;
            } catch (RuntimeException e) {
                remove();
                return;
            }
        }
        updateHomeEdge();
    }

    void updateHomeEdge() {
        if (home == null || home.root == null) return;
        int w = home.root.getWidth();
        home.root.setSystemGestureExclusionRects(enabled && onHome
                ? List.of(new Rect(w - dp(Handle.WIDTH), 0, w, home.root.getHeight())) : List.of());
    }

    void removeHandle() {
        if (handle == null) return;
        Handle h = handle;
        handle = null;
        h.swipe.cancel();
        try { h.wm.removeView(h); } catch (RuntimeException ignored) { }
    }

    void cancelSwipes() {
        homeSwipe.cancel();
        if (handle != null) handle.swipe.cancel();
        close(false);
    }

    void removeWindows() {
        homeSwipe.cancel();
        removeHandle();
        close(false);
        if (closing != null) closing.fade.end();
        if (outputs != null) outputs.remove();
    }

    /** Where the phone plays its media: a panel out of the picker's output card. from: the card, on the screen. */
    void openOutputs(Media.Playing playing, RectF from) {
        if (outputs != null) outputs.remove();
        Outputs o = new Outputs(c, wm, playing, from);
        o.gone = () -> {
            if (outputs == o) outputs = null;
        };
        try {
            wm.addView(o, o.lp);
            outputs = o;
        } catch (RuntimeException e) {
            o.remove();
        }
    }

    /** Only when turned off or not allowed: never because the activity went away. */
    void remove() {
        enabled = false;
        removeWindows();
        if (Back.on != owner) {   // the service is gone: so are its context and window token
            c = null;
            wm = null;
            owner = null;
        }
        updateHomeEdge();
    }

    void start(Intent i) {
        if (home != null) home.startActivity(i);
        else app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    void toggle() {
        prefs.edit().putBoolean("edge", !wanted()).apply();
        if (needsService()) openServices();
        update();
    }

    /** Settings → Accessibility, which lists the service. Its own page is for system apps only. */
    void openServices() { start(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }

    /** Back in the app on screen, through our accessibility service. Off: Settings → Accessibility, to turn it on. */
    void goBack() {
        if (Back.on != null) {
            Log.i("uchikado", "edge: back");
            Back.on.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            return;
        }
        Log.i("uchikado", "edge: back needs the accessibility service");
        start(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Android's own screenshot, through our accessibility service, once the picker has left the screen. */
    void screenshot() {
        Back service = Back.on;
        if (service == null) return;
        new Handler(Looper.getMainLooper()).postDelayed(() -> Log.i("uchikado", "edge: screenshot"
                + (service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT) ? "" : " refused")),
                150);
    }

    /** Home, as the home button does it: through our accessibility service, else by opening the home screen (us). */
    void goHome() {
        Log.i("uchikado", "edge: home");
        if (Back.on != null) Back.on.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        else start(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** What `adb shell dumpsys activity recents` prints, a few ms. Null if it cannot be run. */
    static String dumpRecents() {
        Process p = null;
        try {
            p = new ProcessBuilder("dumpsys", "-t", "2", "activity", "recents").redirectErrorStream(true).start();
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /**
     * The apps in Android's recent apps, newest first, as its recents screen has them: one swiped away there is gone
     * here too. Without the one on screen and without home. Android keeps that list to itself and the recents screen,
     * except in its dump, which an app may read with the DUMP and PACKAGE_USAGE_STATS permissions; only adb can grant
     * those (install.sh does). Null without them. Off the main thread: catalog is never modified.
     */
    static List<Launcher.App> recent(List<Launcher.App> catalog) {
        List<EdgeModel.RecentComponent> tasks = EdgeModel.parseRecentsDump(dumpRecents());
        if (tasks == null) return null;
        // Apps with an icon to open: the very activity of the task if it has one, else the package's first.
        Map<String, Launcher.App> byComponent = new HashMap<>(), byPackage = new HashMap<>();
        for (Launcher.App a : catalog) {
            ComponentName name = a.info.getComponentName();
            byComponent.put(name.getPackageName() + "/" + name.getClassName(), a);
            byPackage.putIfAbsent(name.getPackageName(), a);
        }
        LinkedHashSet<Launcher.App> out = new LinkedHashSet<>();
        for (EdgeModel.RecentComponent task : tasks) {
            Launcher.App a = byComponent.get(task.packageName() + "/" + task.className());
            if (a == null) a = byPackage.get(task.packageName());
            if (a != null) out.add(a);
        }
        return new ArrayList<>(out);
    }

    /** What the reader found. recent: null if not allowed. playing: null if nothing plays, or not allowed. */
    record Seen(List<Launcher.App> recent, Media.Playing playing) {}

    /** Start reading the recent apps and media as the finger lands, so they are there when it has moved. */
    void prefetch() {
        if (!enabled || (fetching != null && !fetching.isDone())) return;
        List<Launcher.App> catalog = sorted;
        var tokens = MediaNotifications.tokens;
        fetching = reader.submit(() -> new Seen(recent(catalog), Media.now(app, tokens)));
    }

    /** Invalidate even a completed prefetch: the finger may not have moved yet. */
    void mediaChanged() {
        if (fetching != null) fetching.cancel(false);
        fetching = null;
        if (playing != null && !MediaNotifications.tokens.contains(playing.controller().getSessionToken())) {
            playing = null;
            if (picker != null) {
                picker.arrived(recents, null);
                Log.i("uchikado", "edge: media notification removed");
            }
        }
        if (picker != null && enabled) {
            prefetch();
            Future<Seen> reading = fetching;
            reader.execute(() -> app.getMainExecutor().execute(() -> arrived(reading)));
        }
    }

    void read(Seen seen) {
        recents = seen.recent();
        playing = seen.playing();
        Log.i("uchikado", "edge: " + (recents == null ? "no recent apps: no DUMP permission" : recents.size() + " recent app(s)")
                + (playing == null ? "" : ", media " + (playing.playing() ? "playing" : "paused") + " in "
                        + playing.controller().getPackageName() + (playing.art() != null ? " with its cover" : "")));
    }

    /** Open only when the finger has moved beyond touch slop. */
    void open(float x, float y) {
        if (picker != null || !enabled) return;
        if (closing != null) closing.fade.end();
        if (fetching == null) prefetch();
        Future<Seen> reading = fetching;
        boolean late = false;
        try {
            // Normally long done. A busy phone gets the last list now, and the new one as soon as it is read.
            read(reading.get(40, TimeUnit.MILLISECONDS));
            fetching = null;
        } catch (TimeoutException e) {
            late = true;
        } catch (InterruptedException | ExecutionException | CancellationException e) {
            fetching = null;   // keep the last list
        }
        Picker p = new Picker(recents, playing, x, y);
        try {
            wm.addView(p, p.lp);
            picker = p;
        } catch (RuntimeException e) {
            p.reveal(0);
            return;
        }
        // The reader has one thread: this runs right after the read.
        if (late) reader.execute(() -> app.getMainExecutor().execute(() -> arrived(reading)));
    }

    /** The recent apps and media came after the picker opened. */
    void arrived(Future<Seen> reading) {
        if (fetching != reading) return;   // a later swipe has shown them already
        fetching = null;
        try {
            read(reading.get());
        } catch (InterruptedException | ExecutionException | CancellationException e) {
            return;
        }
        if (picker != null) picker.arrived(recents, playing);
    }

    void close(boolean animate) {
        if (picker == null) return;
        Picker p = picker;
        picker = null;
        p.removeCallbacks(p.backTimer);
        if (animate) {
            p.lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            p.wm.updateViewLayout(p, p.lp);
            closing = p;
            p.fadeOut(() -> {
                closing = null;
                p.wm.removeView(p);
            });
        } else {
            p.reveal(0);
            p.wm.removeView(p);
        }
    }

    /** A fixed grid, and the media card. Only the app or media button under the finger lifts out of its place. */
    class Picker extends View {
        final WindowManager.LayoutParams lp;
        final WindowManager wm = Edge.this.wm;   // its own screen's, even once the overlay has moved to another
        List<Launcher.App> recent;         // null without permission
        Media.Playing playing;             // null: no media card
        EdgeModel.PickerPlan plan;         // where the items rest: one item per slot
        final RectF card = new RectF();    // the media card as drawn, inside its 2×2 cells
        String title = "", artist = "";    // cut to fit on it
        float cardOpacity = 1;
        final float rightInset, heightFraction;
        Rect bounds;
        Insets bars;
        float x0, cx, cy, top, left, size;
        float density, row, cell, homeAt, liftedSize, hoverOffset;
        boolean ignoreRelease;
        final List<Item> items = new ArrayList<>();
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(), shadow = new Paint();
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG), titleText = new TextPaint(Paint.ANTI_ALIAS_FLAG),
                artistText = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final int surface, ink;            // the Back arrow's and the media buttons' colours
        // The card: its cover, or a plain fill without one, a shade over both for the title and buttons, and a rim.
        final Paint cover = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG),
                cardFill = new Paint(Paint.ANTI_ALIAS_FLAG), scrim = new Paint(Paint.ANTI_ALIAS_FLAG),
                rim = new Paint(Paint.ANTI_ALIAS_FLAG), symbol = new Paint(Paint.ANTI_ALIAS_FLAG);
        float cardScale = 1;               // the card grows while selected, to open the player
        final int[] at = new int[2];
        BackGesture gesture;
        final Indicator indicator;
        int homeBlur;
        final Consumer<Boolean> blurChanged = enabled -> {
            if (isOpen()) setNativeBlur(enabled);
        };
        boolean nativeBlur, passToHandle;
        int lit = -1;   // original cell, BACK_LIT, HOME_LIT or nothing
        float fingerX, fingerY, shown, dismiss;
        long frame = SystemClock.uptimeMillis(), changed = frame;
        ValueAnimator fade;
        // A finger held still past Back's threshold sends no more events: arm it when its delay is over.
        final Runnable backTimer = () -> {
            if (!isOpen()) return;
            if (gesture.checkTimer(SystemClock.uptimeMillis())) select(BACK_LIT);
            else armBackTimer();
        };

        class Item {
            final Launcher.App app;    // null on the media card
            final Drawable icon;
            final int button;          // EdgeModel.PLAY_PAUSE, NEXT, OPEN (the card itself), OUTPUT or SCREENSHOT
            final RectF tile;          // the output or screenshot card as drawn, inside its cell, or null
            final Paint tileFill;
            final Path glyph;          // a button's symbol, in a 36 unit square
            final float x, y, pitch;   // where it rests. Its hit target stays in place throughout a slide
            final float rest;          // its size there
            float drawX, drawY, lift, opacity = 1;
            float fromX, fromY, fromLift;
            long started;

            Item(Launcher.App app, float x, float y, float pitch) {
                this.app = app;
                icon = app.ownIcon(iconSize);   // its alpha changes here: not the drawable the home screen draws
                button = -1;
                glyph = null;
                tile = null;
                tileFill = null;
                rest = size;
                this.x = drawX = x;
                this.y = drawY = y;
                this.pitch = pitch;
            }

            /** A media button, the card around them, or the output or screenshot card's. The media card never moves:
             * it grows a little while selected. The output and screenshot cards: a card of their own each. */
            Item(int button, float x, float y, float pitch) {
                app = null;
                icon = null;
                this.button = button;
                glyph = button == EdgeModel.OPEN ? null : glyph(button, playing != null && playing.playing());
                if (button == EdgeModel.OUTPUT || button == EdgeModel.SCREENSHOT) {
                    float r = pitch * (.5f - .09f);   // the media card's inset
                    tile = new RectF(x - r, y - r, x + r, y + r);
                    tileFill = new Paint(Paint.ANTI_ALIAS_FLAG);
                    tileFill.setShader(new LinearGradient(0, tile.top, 0, tile.bottom,
                            getContext().getColor(android.R.color.system_accent1_600),
                            getContext().getColor(android.R.color.system_accent1_900), Shader.TileMode.CLAMP));
                } else {
                    tile = null;
                    tileFill = null;
                }
                rest = button == EdgeModel.OPEN ? 0 : dp(44);
                this.x = drawX = x;
                this.y = drawY = y;
                this.pitch = pitch;
            }

            // A quick reversal can catch the icon partway back to its cell.
            void startMove(long now) {
                started = now;
                fromX = drawX;
                fromY = drawY;
                fromLift = lift;
            }

            boolean move(long now, boolean selected) {
                if (!selected && lift == 0) return false;
                float remaining = Math.max(0, 1 - (now - started) / (selected ? 160f : 110f));
                float k = remaining * remaining * remaining;
                boolean follow = selected && button != EdgeModel.OPEN;
                float targetX = follow ? Math.max(left + liftedSize / 2, fingerX - hoverOffset) : x;
                float targetY = follow ? Math.max(top + liftedSize / 2, fingerY - hoverOffset) : y;
                drawX = targetX + (fromX - targetX) * k;
                drawY = targetY + (fromY - targetY) * k;
                lift = selected ? 1 - (1 - fromLift) * k : fromLift * k;
                return remaining > 0;
            }

            float diameter() { return button == EdgeModel.OPEN ? 0 : rest + (liftedSize - rest) * lift; }
        }

        /** recent: null if not allowed. playing: null if nothing plays. x, y: screen point where the thumb came in. */
        Picker(List<Launcher.App> recent, Media.Playing playing, float x, float y) {
            super(c);
            this.recent = recent;
            this.playing = playing;
            fingerX = x;
            fingerY = y;
            Context c = getContext();
            boolean night = getResources().getConfiguration().isNightModeActive();
            surface = c.getColor(night ? android.R.color.system_secondary_container_dark
                    : android.R.color.system_secondary_fixed_dim);
            ink = c.getColor(night ? android.R.color.system_on_secondary_container_dark
                    : android.R.color.system_on_secondary_fixed);
            indicator = new Indicator();
            // The original window owns the swipe. Keep focus with the app and absorb any extra touches here.
            lp = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
            lp.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                    | WindowManager.LayoutParams.FLAG_BLUR_BEHIND | WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            lp.dimAmount = 0;
            nativeBlur = wm.isCrossWindowBlurEnabled();
            lp.setFitInsetsTypes(0);   // the whole screen
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("uchikado picker");
            shadow.setShader(new RadialGradient(0, 0, 1, new int[]{0x66000000, 0x55000000, 0},
                    new float[]{0, .62f, 1}, Shader.TileMode.CLAMP));
            text.setColor(Color.WHITE);
            text.setTextAlign(Paint.Align.CENTER);
            titleText.setColor(Color.WHITE);
            titleText.setTypeface(Typeface.create(Typeface.DEFAULT, 500, false));
            artistText.setColor(0xCCFFFFFF);
            rim.setStyle(Paint.Style.STROKE);
            rim.setColor(Color.WHITE);
            symbol.setColor(Color.WHITE);

            // The first slide can arrive before Android lays out the new window.
            WindowMetrics m = wm.getCurrentWindowMetrics();
            bounds = m.getBounds();
            bars = safeInsets(m.getWindowInsets());
            rightInset = bounds.right - x;
            heightFraction = (y - bounds.top) / bounds.height();
            layoutItems();
        }

        Insets safeInsets(WindowInsets in) {
            return in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            getLocationOnScreen(at);
            Rect next = new Rect(at[0], at[1], at[0] + getWidth(), at[1] + getHeight());
            if (bounds.equals(next)) return;
            bounds = next;
            layoutItems();
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets in) {
            Insets next = safeInsets(in);
            if (!bars.equals(next)) {
                bars = next;
                layoutItems();
            }
            return in;
        }

        @Override protected void onConfigurationChanged(Configuration config) {
            super.onConfigurationChanged(config);
            if (density != getResources().getDisplayMetrics().density) layoutItems();
        }

        // Always use the original fraction, even after moving the grid up to fit a short screen.
        float anchorY() { return bounds.top + heightFraction * bounds.height(); }

        void layoutItems() {
            ignoreRelease = true;   // wait for fresh slide coordinates
            removeCallbacks(backTimer);
            lit = -1;
            density = getResources().getDisplayMetrics().density;
            ViewConfiguration config = ViewConfiguration.get(getContext());
            gesture = new BackGesture(density, config.getScaledEdgeSlop(),
                    config.getScaledTouchSlop(), config.getScaledMinimumFlingVelocity());
            row = dp(44);
            cell = dp(56);
            homeAt = dp(192);
            liftedSize = dp(68);
            hoverOffset = dp(48);
            DisplayMetrics metrics = getResources().getDisplayMetrics();
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, metrics));
            titleText.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, metrics));
            artistText.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, metrics));
            rim.setStrokeWidth(Math.max(1, density));
            symbol.setShadowLayer(dp(4), 0, 0, Color.BLACK);   // opaque: it fades with the symbol
            x0 = bounds.right - rightInset;
            placeItems();
        }

        /** The recent apps and media, read late on a busy phone. The swipe goes on as it is. */
        void arrived(List<Launcher.App> recent, Media.Playing playing) {
            this.recent = recent;
            this.playing = playing;
            boolean lifted = lit >= 0;
            if (lifted) lit = -1;   // its item is gone
            placeItems();
            if (!lifted) return;
            lit = EdgeModel.hitSlot(plan.slots(), cx, fingerX, fingerY);
            changed = SystemClock.uptimeMillis();
            if (lit >= 0) items.get(lit).startMove(changed);
        }

        void placeItems() {
            // below the row: the first home page, as the launcher last had it
            Map<String, Launcher.App> apps = Edge.this.apps;
            List<String> slots = Edge.this.slots;
            boolean[] occupied = new boolean[HomeModel.PER];
            String[] keys = new String[HomeModel.PER];
            for (int s = 0; s < HomeModel.PER; s++) {
                keys[s] = HomeModel.keyAt(slots, s);
                occupied[s] = apps.containsKey(keys[s]);
            }
            List<String> recentKeys = null;
            if (recent != null) {
                recentKeys = new ArrayList<>();
                for (Launcher.App a : recent) recentKeys.add(a.key);
            }
            plan = EdgeModel.planLayout(bounds.left, bounds.top, bounds.right, bounds.bottom,
                    bars.left, bars.top, bars.right, bars.bottom, anchorY(), row, cell, dp(8), dp(30), dp(200),
                    occupied, keys, recentKeys, (playing == null ? 0 : playing.buttons()) | 1 << EdgeModel.SCREENSHOT);
            cx = plan.cx();
            cy = plan.cy();
            top = plan.top();
            left = plan.left();
            size = plan.size();
            // The card's edges line up with the icons' in the columns below it.
            float inset = (plan.mediaRight() - plan.mediaLeft()) / 2 * .09f;
            if (plan.hasMedia()) card.set(plan.mediaLeft() + inset, plan.mediaTop() + inset, plan.mediaRight() - inset,
                    plan.mediaBottom() - inset);
            else card.setEmpty();
            items.clear();
            for (EdgeModel.PickerSlot slot : plan.slots()) {
                int i = slot.sourceIndex();
                items.add(switch (slot.kind()) {
                    case EdgeModel.RECENT -> new Item(recent.get(i), slot.x(), slot.y(), slot.pitch());
                    case EdgeModel.HOME -> new Item(apps.get(keys[i]), slot.x(), slot.y(), slot.pitch());
                    default -> new Item(i, slot.x(), slot.y(), slot.pitch());
                });
            }
            if (plan.hasMedia()) dressCard();
            // Keep the tint strongest behind the picker icons.
            float to = plan.glowTo();
            int[] colors = new int[12];
            float[] stops = new float[12];
            for (int i = 0; i < 12; i++) {
                float t = i / 11f;
                float a = EdgeModel.falloff(t);
                stops[i] = t;
                colors[i] = Math.round(a * 255) << 24 | Math.round(6 + 10 * t) << 16 | Math.round(8 + 14 * t) << 8
                        | Math.round(16 + 30 * t);
            }
            glow.setShader(new LinearGradient(bounds.right, 0, to, 0, colors, stops, Shader.TileMode.CLAMP));
            invalidate();
        }

        void setNativeBlur(boolean enabled) {
            if (nativeBlur == enabled) return;
            nativeBlur = enabled;
            reveal(shown);
        }

        boolean isOpen() { return picker == this; }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            wm.addCrossWindowBlurEnabledListener(blurChanged);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(backTimer);
            wm.removeCrossWindowBlurEnabledListener(blurChanged);
            super.onDetachedFromWindow();
        }

        int appAt(float x, float y) { return EdgeModel.hitSlot(plan.slots(), cx, x, y); }

        void armBackTimer() {
            long wait = gesture.remainingActivationDelay(SystemClock.uptimeMillis());
            if (wait >= 0) postDelayed(backTimer, wait);
        }

        void slide(float x, float y, long time, float velocity, boolean up) {
            // A release in the old coordinates must not activate a different app, Back or Home.
            if (up && ignoreRelease) return;
            ignoreRelease = false;
            boolean moved = x != fingerX || y != fingerY;
            fingerX = x;
            fingerY = y;
            float dy = Math.abs(y - cy);
            removeCallbacks(backTimer);
            if (dy >= row) {
                gesture.reset();
                select(appAt(x, y));
            } else {
                // Don't count the extra travel into Home as a reversal when returning to Back.
                float distance = Math.max(0, x0 - Math.max(x, cx - homeAt));
                if (!up || moved) gesture.move(distance, dy, time, velocity);
                boolean far = cx - x >= homeAt;
                boolean back = up ? gesture.commit(velocity) : gesture.state == BackGesture.State.ACTIVE;
                select(far ? HOME_LIT : back ? BACK_LIT : -1);
                if (!up && !far) armBackTimer();
            }
            // A shallow pull only peeks. Travelling into either bank of apps fully reveals it.
            float pull = Math.max((x0 - x) / dp(160), dy / row);
            float remaining = 1 - Math.min(1, pull);
            reveal(1 - remaining * remaining);
        }

        void select(int i) {
            if (i == lit) return;
            int previous = lit;
            lit = i;
            changed = SystemClock.uptimeMillis();
            if (previous >= 0) items.get(previous).startMove(changed);
            if (i >= 0) items.get(i).startMove(changed);
            invalidate();
            View source = onHome && home != null ? home.root : handle;
            if (source == null) return;   // neither on screen: nothing to tick through
            if (i >= 0) source.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            else if (i == BACK_LIT || i == HOME_LIT) {
                source.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE);
            } else if (previous == BACK_LIT) {
                source.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE);
            }
        }

        /** The finger let go: switch to the lit app, press the lit media button, open the player or the outputs,
         * take a screenshot, go back or home, or close. */
        void release() {
            if (lit == BACK_LIT) {
                close(true);
                goBack();
            } else if (lit == HOME_LIT) {
                close(true);
                goHome();
            } else if (lit < 0) close(true);
            else if (items.get(lit).app == null) {
                Item t = items.get(lit);
                if (t.button == EdgeModel.SCREENSHOT) {
                    close(false);   // at once: not in the picture
                    screenshot();
                    return;
                }
                if (t.button == EdgeModel.OPEN) openPlayer();
                else if (t.button == EdgeModel.OUTPUT) openOutputs(playing, new RectF(t.tile));
                else playing.press(t.button);
                close(true);
            } else {
                Item t = items.get(lit);
                Log.i("uchikado", "edge: switch to " + t.app.label);
                getLocationOnScreen(at);
                int x = (int) t.drawX - at[0], y = (int) t.drawY - at[1];
                int s = (int) (t.diameter() / 2);
                Launcher.launch(la, t.app, this, new Rect(x - s, y - s, x + s, y + s));   // grows from the icon
                close(true);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            // The input dispatcher can still target this window until the frame after close.
            // Only a new gesture starting on the handle can pass through. Never launch a stale icon.
            if (!isOpen()) {
                if (handle == null) return true;
                handle.getLocationOnScreen(at);
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    passToHandle = picker == null && handle.isShown()
                            && e.getRawX() >= at[0] && e.getRawX() < at[0] + handle.getWidth()
                            && e.getRawY() >= at[1] && e.getRawY() < at[1] + handle.getHeight();
                }
                if (passToHandle) {
                    MotionEvent copy = MotionEvent.obtain(e);
                    copy.setLocation(e.getRawX() - at[0], e.getRawY() - at[1]);
                    handle.dispatchTouchEvent(copy);
                    copy.recycle();
                    if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL)
                        passToHandle = false;
                }
                return true;
            }
            return true;
        }

        /** Keep the scrim, icons and blur in step on entry, reversal and dismissal. */
        void reveal(float amount) {
            shown = Math.min(1, Math.max(0, amount));
            int radius = Math.round(dp(12) * shown * shown);
            int behind = nativeBlur ? radius : 0;
            float dim = shown * (nativeBlur ? .10f : .19f);
            if (lp.getBlurBehindRadius() != behind || lp.dimAmount != dim) {
                lp.setBlurBehindRadius(behind);
                lp.dimAmount = dim;
                wm.updateViewLayout(this, lp);
            }
            // Without cross-window blur we can still blur our own launcher, behind the separate picker window.
            View root = home != null ? home.root : null;
            int blur = !nativeBlur && root != null && root.getWindowVisibility() == VISIBLE ? radius : 0;
            if (blur != homeBlur) {
                homeBlur = blur;
                if (root != null) root.setRenderEffect(blur == 0 ? null
                        : RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP));
            }
            invalidate();
        }

        void fadeOut(Runnable end) {
            fade = ValueAnimator.ofFloat(shown, 0).setDuration(150);
            fade.setInterpolator(new DecelerateInterpolator());
            fade.addUpdateListener(v -> {
                dismiss = v.getAnimatedFraction();
                reveal((float) v.getAnimatedValue());
            });
            fade.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) { end.run(); }
            });
            fade.start();
        }

        @Override protected void onDraw(Canvas cv) {
            getLocationOnScreen(at);
            cv.translate(-at[0], -at[1]);   // screen coordinates, as for touches
            glow.setAlpha(Math.round(shown * 255 * (nativeBlur ? .64f : .8f)));
            cv.drawPaint(glow);
            long now = SystemClock.uptimeMillis(), since = now - changed;
            float k = 1 - (float) Math.exp(-Math.max(1, Math.min(32, now - frame)) / 48.0);
            frame = now;
            Item active = lit >= 0 ? items.get(lit) : null;
            boolean easing = (lit == BACK_LIT || lit == HOME_LIT) && since < 300;
            if (active != null && picker == this) easing = active.move(now, true);
            easing |= fadeCards(active, k);
            if (plan.hasMedia()) drawCard(cv);
            drawTiles(cv);
            for (Item t : items) {
                // The lifted icon is drawn once, last. Leave its original cell empty.
                if (t == active) continue;
                easing |= t.move(now, false);
                float opacity = 1;
                if (active != null) {
                    float gap = (float) Math.hypot(t.drawX - active.drawX, t.drawY - active.drawY) - active.diameter() / 2;
                    opacity = .58f * Math.min(1, Math.max(0, gap / (.8f * size)));
                }
                t.opacity += (opacity - t.opacity) * k;
                if (Math.abs(opacity - t.opacity) < .005f) t.opacity = opacity;
                else easing = true;
                drawIcon(cv, t);
            }
            if (recent == null && gesture.state == BackGesture.State.HIDDEN) {
                String label = "For recent apps, run install.sh";
                float w = text.measureText(label) + dp(28), h = dp(36);
                float over = plan.hasMedia() ? card.top : Float.MAX_VALUE;   // above the cards
                for (Item t : items) if (t.tile != null) over = Math.min(over, t.tile.top);
                float y = over < Float.MAX_VALUE ? over - dp(8) - h / 2 : cy - row - cell / 2;
                float x = Math.max(w / 2 + dp(8), cx + cell / 2 - w / 2);
                paint.setColor((int) (.9f * shown * 255) << 24 | DARK);
                cv.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, h / 2, h / 2, paint);
                text.setAlpha((int) (shown * 255));
                cv.drawText(label, x, y - (text.ascent() + text.descent()) / 2, text);
            }
            if (active != null && active.button == EdgeModel.OPEN) {
                // the card is drawn grown: nothing floats
            } else if (active != null) {
                float diameter = active.diameter();
                cv.save();
                cv.translate(active.drawX, active.drawY + diameter * .07f);
                cv.scale(diameter * .74f, diameter * .74f);
                shadow.setAlpha((int) (shown * active.lift * 255));
                cv.drawCircle(0, 0, 1, shadow);
                cv.restore();
                active.opacity = 1;
                drawIcon(cv, active);
            } else indicator.draw(cv, since);
            if (easing) postInvalidateOnAnimation();
        }

        void drawIcon(Canvas cv, Item t) {
            int alpha = Math.round(shown * t.opacity * 255);
            if (alpha == 0) return;
            float s = t.diameter();
            if (t.app == null) {   // on a card: a white symbol, which grows with the media card while it rests
                if (t.glyph == null) return;   // the card itself: drawCard's
                float grow = t.lift == 0 && t.tile == null ? cardScale : 1;
                float x = card.centerX() + (t.drawX - card.centerX()) * grow;
                float y = card.centerY() + (t.drawY - card.centerY()) * grow;
                s *= grow;
                symbol.setAlpha(alpha);
                cv.save();
                cv.translate(x - s / 2, y - s / 2);
                cv.scale(s / 36, s / 36);
                cv.drawPath(t.glyph, symbol);
                cv.restore();
                return;
            }
            t.icon.setAlpha(alpha);
            cv.save();
            cv.translate(t.drawX - s / 2, t.drawY - s / 2);
            cv.scale(s / t.icon.getBounds().width(), s / t.icon.getBounds().height());
            t.icon.draw(cv);
            cv.restore();
        }

        /** The card's cover, cut to fill it, or a fill in the wallpaper's colours; its shade; its text, cut to fit. */
        void dressCard() {
            Bitmap art = playing.art();
            if (art == null) cover.setShader(null);
            else {
                BitmapShader picture = new BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                float k = Math.max(card.width() / art.getWidth(), card.height() / art.getHeight());
                Matrix fit = new Matrix();
                fit.setScale(k, k);
                fit.postTranslate(card.centerX() - art.getWidth() * k / 2, card.centerY() - art.getHeight() * k / 2);
                picture.setLocalMatrix(fit);
                cover.setShader(picture);
            }
            Context c = getContext();
            int light = c.getColor(android.R.color.system_accent1_600), deep = c.getColor(android.R.color.system_accent1_900);
            cardFill.setShader(new LinearGradient(0, card.top, 0, card.bottom, light, deep, Shader.TileMode.CLAMP));
            scrim.setShader(new LinearGradient(0, card.top, 0, card.bottom, new int[] {0x99000000, 0, 0, 0x8C000000},
                    new float[] {0, .5f, .55f, 1}, Shader.TileMode.CLAMP));
            float width = card.width() - 2 * dp(12);
            title = TextUtils.ellipsize(playing.title(), titleText, width, TextUtils.TruncateAt.END).toString();
            artist = TextUtils.ellipsize(playing.artist(), artistText, width, TextUtils.TruncateAt.END).toString();
        }

        /** The cards dim while an app is lifted. True: still easing. */
        boolean fadeCards(Item active, float k) {
            float target = active != null && active.app != null ? .58f : 1;
            cardOpacity += (target - cardOpacity) * k;
            boolean easing = Math.abs(target - cardOpacity) >= .005f;
            if (!easing) cardOpacity = target;
            return easing;
        }

        /** The media card under its buttons. It grows while it is selected itself. */
        void drawCard(Canvas cv) {
            int alpha = Math.round(shown * cardOpacity * 255);
            if (alpha == 0) return;
            Item whole = items.get(items.size() - 1);   // OPEN comes last
            float lift = whole.button == EdgeModel.OPEN ? whole.lift : 0;
            cardScale = 1 + .06f * lift;
            cv.save();
            cv.scale(cardScale, cardScale, card.centerX(), card.centerY());
            float r = dp(20);
            Paint fill = cover.getShader() != null ? cover : cardFill;
            fill.setAlpha(alpha);
            cv.drawRoundRect(card, r, r, fill);
            scrim.setAlpha(alpha);
            cv.drawRoundRect(card, r, r, scrim);
            rim.setAlpha(Math.round(alpha * (.14f + .5f * lift)));
            float half = rim.getStrokeWidth() / 2;
            cv.drawRoundRect(card.left + half, card.top + half, card.right - half, card.bottom - half, r - half, r - half,
                    rim);
            float x = card.left + dp(12), y = card.top + dp(11) - titleText.ascent();
            titleText.setAlpha(alpha);
            cv.drawText(title, x, y, titleText);
            artistText.setAlpha(Math.round(alpha * .8f));
            cv.drawText(artist, x, y + titleText.descent() - artistText.ascent() + dp(1), artistText);
            cv.restore();
        }

        /** The output and screenshot cards. Each one's rim lights up while its symbol is lifted. */
        void drawTiles(Canvas cv) {
            int alpha = Math.round(shown * cardOpacity * 255);
            if (alpha == 0) return;
            float half = rim.getStrokeWidth() / 2;
            for (Item t : items) {
                if (t.tile == null) continue;
                RectF tile = t.tile;
                float tr = tile.width() * .3f;
                t.tileFill.setAlpha(alpha);
                cv.drawRoundRect(tile, tr, tr, t.tileFill);
                rim.setAlpha(Math.round(alpha * (.14f + .5f * t.lift)));
                cv.drawRoundRect(tile.left + half, tile.top + half, tile.right - half, tile.bottom - half, tr - half,
                        tr - half, rim);
            }
        }


        /** The player's own screen, growing out of the card. */
        void openPlayer() {
            getLocationOnScreen(at);
            ActivityOptions o = ActivityOptions.makeScaleUpAnimation(this, Math.round(card.left) - at[0],
                    Math.round(card.top) - at[1], Math.round(card.width()), Math.round(card.height()));
            // The app made the link, but it is opened from here: lend it our leave to start an activity.
            o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS);
            playing.open(getContext(), la, o.toBundle());
        }

        /** The indicator stretches in place at the right edge, level with the start of the swipe. */
        class Indicator {
            final Path path = new Path();
            final PathInterpolator stretch = new PathInterpolator(.19f, 1.27f, .71f, .86f);
            final PathInterpolator width = new PathInterpolator(.7f, -.24f, .48f, 1.21f);

            void draw(Canvas cv, long since) {
                if (gesture.state == BackGesture.State.HIDDEN) return;
                boolean home = lit == HOME_LIT, armed = home || lit == BACK_LIT;
                float active = armed ? EdgeModel.spring(since) : 0;
                // Stretch over the available pull before Home, then unwind on the way back.
                float travel = Math.max(1, x0 - (cx - homeAt) - gesture.activatedAt);
                float progress = Math.min(1, Math.max(0, (gesture.distance - gesture.activatedAt) / travel));
                // A flick may finish before the picker fades in. Give the button its own commit animation.
                float reveal = gesture.state == BackGesture.State.INACTIVE ? gesture.advance / (2 * gesture.threshold)
                        : gesture.distance / gesture.threshold;
                float alpha = armed ? Math.min(1, 2.5f * (1 - dismiss)) : (1 - dismiss) * Math.min(1, reveal);
                if (alpha <= 0) return;
                cv.save();
                cv.translate(cx, cy);
                float pop = armed ? .1f * (float) Math.sin(dismiss * Math.PI) : 0;
                float scale = getResources().getDisplayMetrics().density * (.98f + .02f * active + pop);
                cv.scale(scale, scale);
                float w = home ? 48 : 51 + active * (12 * width.getInterpolation(progress) - 3);
                float h = 46 + 2 * active, r = 17 + 7 * active;
                paint.setColor(surface);
                paint.setAlpha((int) (255 * alpha));
                cv.drawRoundRect(-w / 2, -h / 2, w / 2, h / 2, r, r, paint);
                paint.setColor(ink);
                paint.setAlpha((int) (255 * alpha));
                path.rewind();
                if (home) {
                    path.moveTo(-10, -1);
                    path.lineTo(0, -10);
                    path.lineTo(10, -1);
                    path.lineTo(10, 9);
                    path.lineTo(3, 9);
                    path.lineTo(3, 2);
                    path.lineTo(-3, 2);
                    path.lineTo(-3, 9);
                    path.lineTo(-10, 9);
                    path.close();
                } else {
                    float angle = stretch.getInterpolation(progress);
                    float dx = (8 - active * (1.6f + .8f * angle)) / 2;
                    if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) dx = -dx;
                    float dy = 5.6f + active * (1.6f + .8f * angle);
                    path.moveTo(dx, -dy);
                    path.lineTo(-dx, 0);
                    path.lineTo(dx, dy);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(4);
                    paint.setStrokeCap(Paint.Cap.SQUARE);
                }
                cv.drawPath(path, paint);
                paint.setStyle(Paint.Style.FILL);
                cv.restore();
            }
        }
    }

    /** A media button's symbol, as Material draws it, centred in a 36 unit square. */
    static Path glyph(int button, boolean playing) {
        Path p = new Path();
        if (button == EdgeModel.SCREENSHOT) {   // a viewfinder: four corners round a dot
            for (int corner = 0; corner < 4; corner++) {
                float x = corner % 2 == 0 ? 10 : 21, y = corner < 2 ? 10 : 24;   // the corner's horizontal stroke
                p.addRect(x, y, x + 5, y + 2, Path.Direction.CW);
                float vx = corner % 2 == 0 ? 10 : 24, vy = corner < 2 ? 10 : 21;  // and its vertical one
                p.addRect(vx, vy, vx + 2, vy + 5, Path.Direction.CW);
            }
            p.addCircle(18, 18, 3, Path.Direction.CW);
        } else if (button == EdgeModel.OUTPUT) {   // a speaker, sounding
            p.moveTo(10, 15);
            p.lineTo(13, 15);
            p.lineTo(17, 11);
            p.lineTo(17, 25);
            p.lineTo(13, 21);
            p.lineTo(10, 21);
            p.close();
            for (float r = 3.5f; r < 9; r += 4.5f) {   // two waves, each a band 2 units thick
                p.arcTo(17 - r - 2, 18 - r - 2, 17 + r + 2, 18 + r + 2, -48, 96, true);
                p.arcTo(17 - r, 18 - r, 17 + r, 18 + r, 48, -96, false);
                p.close();
            }
        } else if (button == EdgeModel.NEXT) {
            p.moveTo(12, 12);
            p.lineTo(20.5f, 18);
            p.lineTo(12, 24);
            p.close();
            p.addRect(22, 12, 24, 24, Path.Direction.CW);
        } else if (playing) {
            p.addRect(12, 11, 16, 25, Path.Direction.CW);
            p.addRect(20, 11, 24, 25, Path.Direction.CW);
        } else {
            p.moveTo(14, 11);
            p.lineTo(25, 18);
            p.lineTo(14, 25);
            p.close();
        }
        return p;
    }

    // Leave the original touch with Home until a swipe actually starts. Long presses belong to
    // the app or widget, including drags which start in the rightmost column.
    boolean homeTouch(MotionEvent e) {
        Launcher l = home;
        if (!enabled || !onHome || l == null) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (e.getX() < l.root.getWidth() - dp(Handle.WIDTH)) return false;
        } else if (l.held != null || l.dragging || l.home.mode == 3) {
            homeSwipe.cancel();
            return false;
        }
        boolean open = picker != null;
        boolean consumed = homeSwipe.touch(e);
        if (!open && picker != null) l.cancelTouch(e);
        return consumed;
    }

    /** Only needed over other apps. Short taps go to the app underneath. It ends above the keyboard: a held or
     * swiped key cannot be passed on, only a tap. Android tells a window above the keyboard nothing of it, so the
     * handle asks: after any touch on the screen, which is what opens and closes a keyboard, and as it is touched. */
    class Handle extends View {
        static final int WIDTH = 22;
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(dp(WIDTH), WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);
        final WindowManager wm = Edge.this.wm;   // its own screen's
        final Swipe swipe = new Swipe();
        final Runnable fit = this::fitKeyboard;
        Tap pending;
        boolean onKeys;   // this touch began on a key, before the handle made room: a tap at most

        Handle() {
            super(Edge.this.c);
            lp.gravity = Gravity.RIGHT | Gravity.TOP;
            lp.setFitInsetsTypes(0);
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("uchikado edge");
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            reserveEdge();
            fitSoon();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(fit);
            super.onDetachedFromWindow();
        }

        /** How much of the bottom of the screen the keyboard covers. */
        int keyboard(WindowMetrics m) {
            WindowInsets in = m.getWindowInsets();
            return in.isVisible(WindowInsets.Type.ime()) ? in.getInsets(WindowInsets.Type.ime()).bottom : 0;
        }

        void fitKeyboard() {
            if (handle != this || !isAttachedToWindow() || pending != null || swipe.tracking || picker != null) return;
            WindowMetrics m = wm.getCurrentWindowMetrics();
            int keys = keyboard(m);
            int height = keys == 0 ? WindowManager.LayoutParams.MATCH_PARENT : Math.max(1, m.getBounds().height() - keys);
            if (lp.height == height) return;
            lp.height = height;
            wm.updateViewLayout(this, lp);
        }

        /** Once a touch has had time to open or close the keyboard, and again for a slow one. */
        void fitSoon() {
            removeCallbacks(fit);
            postDelayed(fit, 300);
            postDelayed(fit, 1200);
        }

        void reserveEdge() {
            // Immersive windows can reserve more than 200 dp of the edge. This window never takes
            // focus, so the foreground app still controls the actual navigation bar.
            WindowInsetsController bars = getWindowInsetsController();
            if (bars == null) return;   // not attached
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.navigationBars());
        }

        @Override protected void onConfigurationChanged(Configuration config) {
            super.onConfigurationChanged(config);
            if (picker == null) swipe.tracking = false;
            if (pending != null) pending.finish();
            if (lp.width != dp(WIDTH)) {
                lp.width = dp(WIDTH);
                wm.updateViewLayout(this, lp);
            }
            reserveEdge();
            fitSoon();
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            if (changed) {
                if (picker == null) swipe.tracking = false;
                if (pending != null) pending.finish();
            }
            setSystemGestureExclusionRects(List.of(new Rect(0, 0, right - left, bottom - top)));
        }

        // Android cannot retarget the original DOWN to another app on UP. Take this window out
        // of input dispatch for one tap. Never retry: the first tap might already have acted.
        class Tap extends AccessibilityService.GestureResultCallback {
            final Runnable timeout = this::finish;
            final int display = getDisplay().getDisplayId();
            final long released;

            Tap(long released) { this.released = released; }

            void send() {
                if (pending != this || handle != Handle.this) return;
                if (!isAttachedToWindow() || getDisplay().getDisplayId() != display || Back.on == null
                        || SystemClock.uptimeMillis() - released > ViewConfiguration.getTapTimeout()
                        || !Back.on.tap(display, swipe.x0, swipe.y0, this)) finish();
            }

            @Override public void onCompleted(GestureDescription gesture) { finish(); }
            @Override public void onCancelled(GestureDescription gesture) { finish(); }

            void finish() {
                if (pending != this) return;
                pending = null;
                removeCallbacks(timeout);
                if (handle == Handle.this) {
                    lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    lp.alpha = 1;
                    wm.updateViewLayout(Handle.this, lp);
                    reserveEdge();
                    fitSoon();
                }
            }
        }

        void forwardTap(long released) {
            if (closing != null) closing.fade.end();
            Tap tap = pending = new Tap(released);
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            lp.alpha = 0;
            wm.updateViewLayout(this, lp);
            // Wait for the frame that removes the handle from input dispatch.
            AttachedSurfaceControl root = getRootSurfaceControl();
            if (root == null) postOnAnimationDelayed(tap::send, 32);   // no surface to ask: allow it two frames
            else try (SurfaceControl.Transaction frame = new SurfaceControl.Transaction()) {
                frame.addTransactionCommittedListener(app.getMainExecutor(), () -> postOnAnimationDelayed(tap::send, 24));
                root.applyTransactionOnDraw(frame);   // merges it into the next frame's: ours is empty when closed
            }
            invalidate();
            postDelayed(tap.timeout, 500);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_OUTSIDE) {   // a touch anywhere else on the screen
                fitSoon();
                return true;
            }
            if (pending != null || handle != this) return true;
            if (action == MotionEvent.ACTION_DOWN) {
                WindowMetrics m = wm.getCurrentWindowMetrics();
                int keys = keyboard(m);
                onKeys = keys > 0 && e.getRawY() >= m.getBounds().bottom - keys;
            }
            if (onKeys && action == MotionEvent.ACTION_MOVE) return true;   // no picker over the keys
            swipe.touch(e);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                removeCallbacks(fit);
                post(fit);   // at once if it was a key: a forwarded tap fits when it is done
                postDelayed(fit, 1200);
            }
            return true;
        }
    }

    class Swipe {
        VelocityTracker velocity;   // only during a touch
        float x0, y0;
        long down;
        boolean tracking, moved;

        void cancel() {
            if (tracking) close(false);
            tracking = false;
            recycle();
        }

        void recycle() {
            if (velocity != null) velocity.recycle();
            velocity = null;
        }

        boolean touch(MotionEvent e) {
            float x = e.getRawX(), y = e.getRawY();
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                x0 = x;
                y0 = y;
                down = e.getEventTime();
                tracking = true;
                moved = false;
                recycle();
                velocity = VelocityTracker.obtain();
                prefetch();   // the recent apps, read by the time the finger has moved
            }
            if (!tracking) return false;
            if (action == MotionEvent.ACTION_CANCEL || e.getPointerCount() != 1
                    || (e.getFlags() & MotionEvent.FLAG_CANCELED) != 0) {
                boolean consumed = picker != null;
                cancel();
                return consumed;
            }
            if (velocity == null) velocity = VelocityTracker.obtain();
            velocity.addMovement(e);
            for (int i = 0; !moved && i < e.getHistorySize(); i++)
                moved = Math.hypot(e.getHistoricalX(i) - e.getX() + x - x0,
                        e.getHistoricalY(i) - e.getY() + y - y0) > slop;
            moved |= Math.hypot(x - x0, y - y0) > slop;
            if (action == MotionEvent.ACTION_MOVE && moved && picker == null) open(x0, y0);
            boolean up = action == MotionEvent.ACTION_UP;
            if (up) tracking = false;
            boolean consumed = picker != null;
            if (consumed) {
                velocity.computeCurrentVelocity(1000);
                picker.slide(x, y, e.getEventTime(), -velocity.getXVelocity(), up);
                if (up) picker.release();
            } else if (up && !moved && handle != null
                    && e.getEventTime() - down < ViewConfiguration.getLongPressTimeout()) {
                handle.forwardTap(e.getEventTime());
            }
            if (up) recycle();
            return consumed;
        }
    }
}
