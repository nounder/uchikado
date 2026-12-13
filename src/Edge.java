package app.uchikado;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import android.view.*;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.*;
import java.util.*;

/**
 * The edge handle: a small bar on the right edge of the screen, for the right thumb, over every app (needs "Display
 * over other apps"). Swipe along it, up or down, or tap it: recent apps (needs "Usage access"). Hold it, then move
 * it up or down the edge.
 * It never clashes with the back gesture, which starts at the same edge: Android takes the touch away from us
 * (ACTION_CANCEL) as soon as the finger moves sideways, and drops its back gesture when the finger moves along the
 * edge. So a sideways swipe is always back, and the handle needs no gesture exclusion.
 */
class Edge {
    static final int MAX = 12;   // recent apps listed
    final Launcher l;
    Context c;                   // window context for our overlay windows: they live on when the launcher is behind
    WindowManager wm;
    Handle handle;
    FrameLayout panel;           // the recent apps, while open
    ValueAnimator fade;
    float shown;                 // 0 closed .. 1 open
    final OnBackInvokedCallback back = () -> close(true);

    Edge(Launcher l) { this.l = l; }

    boolean wanted() { return l.prefs.getBoolean("edge", true); }

    boolean shown() { return handle != null; }

    /** Adds or removes the handle as set and allowed. Runs on resume: we may be back from the permission screen. */
    void update() {
        boolean on = wanted() && Settings.canDrawOverlays(l);
        if (on && handle == null) {
            if (c == null) {
                c = l.createWindowContext(l.getDisplay(), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
                wm = c.getSystemService(WindowManager.class);
            }
            handle = new Handle();
            wm.addView(handle, handle.lp);
        } else if (!on && handle != null) remove();
    }

    void remove() {
        close(false);
        if (handle != null) wm.removeView(handle);
        handle = null;
    }

    void toggle() {
        boolean on = !shown();
        l.prefs.edit().putBoolean("edge", on).apply();
        if (on && !Settings.canDrawOverlays(l)) settings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
        update();
    }

    void settings(String action) {   // this app's page of a permission screen, or the whole list
        Intent i = new Intent(action, Uri.parse("package:" + l.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { l.startActivity(i); } catch (ActivityNotFoundException e) { l.startActivity(i.setData(null)); }
    }

    /** Recently used apps, newest first, without the one on screen. Null without usage access. */
    List<Launcher.App> recent() {
        AppOpsManager ops = l.getSystemService(AppOpsManager.class);
        int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), l.getPackageName());
        if (mode != AppOpsManager.MODE_ALLOWED && !(mode == AppOpsManager.MODE_DEFAULT
                && l.checkSelfPermission("android.permission.PACKAGE_USAGE_STATS") == PackageManager.PERMISSION_GRANTED))
            return null;
        LinkedHashSet<String> used = new LinkedHashSet<>();   // oldest first
        String front = null;                                   // resumed and not paused since: on screen now
        long now = System.currentTimeMillis();
        UsageEvents events = l.getSystemService(UsageStatsManager.class).queryEvents(now - 3 * 24 * 3600_000L, now);
        UsageEvents.Event e = new UsageEvents.Event();
        while (events.getNextEvent(e)) {
            String p = e.getPackageName();
            if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                used.remove(p);
                used.add(p);
                front = p;
            } else if (e.getEventType() == UsageEvents.Event.ACTIVITY_PAUSED && p.equals(front)) front = null;
        }
        Map<String, Launcher.App> byPackage = new HashMap<>();
        for (Launcher.App a : l.sorted) byPackage.putIfAbsent(a.info.getComponentName().getPackageName(), a);
        List<String> newest = new ArrayList<>(used);
        Collections.reverse(newest);
        List<Launcher.App> out = new ArrayList<>();
        for (String p : newest) {
            Launcher.App a = byPackage.get(p);   // only apps with an icon to open: not the launcher, not Android itself
            if (a != null && !p.equals(front) && !p.equals(l.getPackageName()) && out.size() < MAX) out.add(a);
        }
        return out;
    }

    /** The recent apps, in a column beside the handle. Tap one to switch to it; tap beside it or go back to close. */
    void open() {
        if (panel != null || handle == null) return;
        List<Launcher.App> recent = recent();
        Log.i("uchikado", "edge: " + (recent == null ? "no usage access" : recent.size() + " recent app(s)"));
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(l.dp(6), l.dp(10), l.dp(6), l.dp(10));
        if (recent == null) list.addView(note("Allow usage access to see recent apps", () -> {
            close(false);
            settings(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        }));
        else if (recent.isEmpty()) list.addView(note("No recent apps", null));
        else for (Launcher.App a : recent) {
            TextView t = l.label(c);
            t.setText(a.label);
            t.setCompoundDrawables(null, a.icon(), null, null);
            t.setBackground(ripple());
            t.setOnClickListener(v -> {
                l.launch(a, v, new Rect(0, 0, v.getWidth(), v.getHeight()));
                close(false);
            });
            list.addView(t, new LinearLayout.LayoutParams(l.dp(88), -2));
        }
        ScrollView card = new ScrollView(c);
        card.setVerticalScrollBarEnabled(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6202124);
        bg.setCornerRadius(l.dp(28));
        card.setBackground(bg);
        card.setClipToOutline(true);
        card.addView(list);

        FrameLayout p = panel = new FrameLayout(c) {
            @Override public boolean dispatchKeyEvent(KeyEvent e) {   // back, where predictive back is off
                if (e.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
                if (e.getAction() == KeyEvent.ACTION_UP) close(true);
                return true;
            }
        };
        p.setOnClickListener(v -> close(true));   // a tap beside the list
        p.addView(card, new FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT | Gravity.CENTER_VERTICAL));
        p.setOnApplyWindowInsetsListener((v, in) -> {
            Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int m = l.dp(12);
            v.setPadding(bars.left + m, bars.top + m, bars.right + m, bars.bottom + m);
            return WindowInsets.CONSUMED;
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, 0, PixelFormat.TRANSLUCENT);
        lp.setFitInsetsTypes(0);   // the dim covers the whole screen; the padding above keeps the list off the bars
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("uchikado recents");
        wm.addView(p, lp);
        OnBackInvokedDispatcher d = p.findOnBackInvokedDispatcher();
        if (d != null) d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        handle.setVisibility(View.INVISIBLE);
        fadeTo(p, 1, null);
    }

    void close(boolean animate) {
        if (panel == null) return;
        FrameLayout p = panel;
        panel = null;
        OnBackInvokedDispatcher d = p.findOnBackInvokedDispatcher();
        if (d != null) d.unregisterOnBackInvokedCallback(back);
        if (handle != null) handle.setVisibility(View.VISIBLE);
        if (animate) fadeTo(p, 0, () -> wm.removeView(p));
        else {
            if (fade != null) fade.cancel();
            shown = 0;
            wm.removeView(p);
        }
    }

    void fadeTo(FrameLayout p, float to, Runnable end) {
        if (fade != null) fade.cancel();   // ends the last one: a closing panel is removed now
        View card = p.getChildAt(0);
        fade = ValueAnimator.ofFloat(shown, to).setDuration(180);
        fade.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            p.setBackgroundColor(Color.argb((int) (shown * 120), 0, 0, 0));
            card.setAlpha(shown);
            card.setTranslationX((1 - shown) * l.dp(48));   // slides in from the edge
        });
        if (end != null) fade.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) { end.run(); }
        });
        fade.start();
    }

    TextView note(String text, Runnable click) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(l.dp(8), l.dp(16), l.dp(8), l.dp(16));
        if (click != null) {
            t.setBackground(ripple());
            t.setOnClickListener(v -> click.run());
        }
        return t;
    }

    RippleDrawable ripple() {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(l.dp(20));
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, mask);
    }

    /** The bar at the edge. Its window is a thin strip: everywhere else, touches go to the app below. */
    class Handle extends View {
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(l.dp(20), l.dp(112),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean moving, decided;   // decided: the finger moved, and it was either along the edge or sideways
        float x0, y0;
        int startY;
        final Runnable hold = () -> {    // held still: from now on it follows the finger
            moving = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            invalidate();
        };

        Handle() {
            super(Edge.this.c);
            lp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            lp.y = l.dp(l.prefs.getFloat("edgeY", 0));   // from the middle of the screen
            lp.setFitInsetsTypes(0);                      // right at the edge of the screen
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("uchikado edge");
        }

        @Override protected void onDraw(Canvas cv) {
            float w = l.dp(moving ? 6 : 4), h = l.dp(64), rim = l.dp(1);
            float x = getWidth() - l.dp(4) - w, y = (getHeight() - h) / 2;
            paint.setColor(0x40000000);   // a dark rim, so it shows on light screens too
            cv.drawRoundRect(x - rim, y - rim, x + w + rim, y + h + rim, w / 2 + rim, w / 2 + rim, paint);
            paint.setColor(moving ? Color.WHITE : 0xB3FFFFFF);
            cv.drawRoundRect(x, y, x + w, y + h, w / 2, w / 2, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float dx = e.getRawX() - x0, dy = e.getRawY() - y0;
            boolean still = Math.hypot(dx, dy) <= l.slop;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x0 = e.getRawX();
                    y0 = e.getRawY();
                    startY = lp.y;
                    moving = decided = false;
                    postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (moving) moveTo(startY + dy);
                    else if (!still && !decided) {
                        decided = true;
                        removeCallbacks(hold);
                        if (Math.abs(dy) > Math.abs(dx)) open();   // along the edge (sideways is back's)
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (!moving && !decided && still) open();   // a tap
                    // fall through
                case MotionEvent.ACTION_CANCEL:                  // also: the back gesture took over
                    removeCallbacks(hold);
                    if (moving) l.prefs.edit().putFloat("edgeY", lp.y / getResources().getDisplayMetrics().density).apply();
                    moving = false;
                    invalidate();
            }
            return true;
        }

        void moveTo(float y) {   // any height clear of the status bar and the home gesture
            int max = wm.getCurrentWindowMetrics().getBounds().height() / 2 - lp.height / 2 - l.dp(48);
            lp.y = (int) Math.max(-max, Math.min(max, y));
            wm.updateViewLayout(this, lp);
            invalidate();
        }
    }
}
