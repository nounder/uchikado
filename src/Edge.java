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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.*;

/**
 * The edge handle: a small bar on the right edge of the screen, for the right thumb, over every app (needs "Display
 * over other apps"). Slide in from it and keep the thumb down: a wheel of recent apps (needs "Usage access") opens
 * around where it came in, like Blender's pie menus. The app in the thumb's direction lights up; let go to switch to
 * it, or let go back in the middle to switch to none. Tap the handle: the same wheel stays open, tap an app. Hold the
 * handle, then move it up or down the edge.
 * A slide in from the right edge is also Android's back gesture, which would take the touch away from us. So the
 * handle keeps back off its own short strip of the edge (gesture exclusion); back works everywhere else on both edges.
 */
class Edge {
    /** Where the apps go on the wheel, newest first, in degrees (0 = right, 90 = up): straight in, then fanning out. */
    static final int[] SLOTS = {180, 150, 210, 120, 240, 90, 270};
    static final int DARK = 0x202124;
    final Launcher l;
    Context c;                   // window context for our overlay windows: they live on when the launcher is behind
    WindowManager wm;
    Handle handle;
    Wheel wheel;                 // the recent apps, while open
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
            if (a != null && !p.equals(front) && !p.equals(l.getPackageName()) && out.size() < SLOTS.length) out.add(a);
        }
        return out;
    }

    /** Opens the wheel around where the thumb came in. held: it is still down, and picks by where it lets go. */
    void open(float y, boolean held) {
        if (wheel != null || handle == null) return;
        List<Launcher.App> recent = recent();
        Log.i("uchikado", "edge: " + (recent == null ? "no usage access" : recent.size() + " recent app(s)"));
        Wheel w = wheel = new Wheel(recent, y, held);
        wm.addView(w, w.lp);
        if (!held) {   // tapped: it stays open, and back closes it
            OnBackInvokedDispatcher d = w.findOnBackInvokedDispatcher();
            if (d != null) d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        }
        handle.hidden = true;   // not INVISIBLE: its window still has the thumb that opened the wheel
        handle.invalidate();
        w.fadeTo(1, null);
    }

    void close(boolean animate) {
        if (wheel == null) return;
        Wheel w = wheel;
        wheel = null;
        if (!w.held) {
            OnBackInvokedDispatcher d = w.findOnBackInvokedDispatcher();
            if (d != null) d.unregisterOnBackInvokedCallback(back);
        }
        if (handle != null) {
            handle.hidden = false;
            handle.invalidate();
        }
        if (animate) {
            w.lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            wm.updateViewLayout(w, w.lp);   // while it fades, it takes no touches and gives the focus back
            w.fadeTo(0, () -> wm.removeView(w));
        } else {
            if (w.fade != null) w.fade.cancel();
            wm.removeView(w);
        }
    }

    /**
     * The recent apps on the left half of a wheel, one every 30°, around the point where the thumb came in from the
     * edge: the newest straight in, older ones above and below. As in Blender's pie menus, the app in the thumb's
     * direction from the middle is lit, however far the thumb goes; in the middle, none is. Opened by a tap, it stays
     * open: touch an app, or start in the middle and aim; let go to switch to it. Elsewhere, or back, closes it.
     */
    class Wheel extends View {
        final List<Launcher.App> apps;   // null: no usage access, and one item that asks for it instead
        final boolean held;              // the thumb that opened it is still down, on the handle
        final WindowManager.LayoutParams lp;
        final float r = l.dp(120), hub = l.dp(36), cx, cy;   // radius of the icons and of the middle; the middle
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final int[] at = new int[2];
        Drawable gear;          // the icon that asks for usage access
        boolean aiming = true;  // this touch picks by direction from the middle, else by the icon under the finger
        int lit = -1;           // the app picked if the finger lets go now
        float shown;            // 0 closed .. 1 open
        ValueAnimator fade;

        /** y: screen height where the thumb came in. The wheel goes as close to it as the screen allows. */
        Wheel(List<Launcher.App> apps, float y, boolean held) {
            super(c);
            this.apps = apps;
            this.held = held;
            WindowMetrics m = wm.getCurrentWindowMetrics();
            Rect b = m.getBounds();
            Insets bars = m.getWindowInsets().getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            float reach = r + l.dp(36), top = b.top + bars.top + reach, bottom = b.bottom - bars.bottom - reach;
            cx = b.right - hub;   // the middle touches the edge, under the thumb
            cy = top > bottom ? (top + bottom) / 2 : Math.max(top, Math.min(bottom, y));
            // held: the touch stays with the handle, and the focus with the app below. Tapped: it takes both
            lp = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, held
                    ? WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE : 0,
                    PixelFormat.TRANSLUCENT);
            lp.setFitInsetsTypes(0);   // the whole screen: the dim covers the bars too
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("uchikado wheel");
            text.setColor(Color.WHITE);
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, getResources().getDisplayMetrics()));
            text.setTextAlign(Paint.Align.CENTER);
            if (apps == null) {
                gear = c.getDrawable(android.R.drawable.ic_menu_preferences);
                gear.setBounds(0, 0, l.iconSize, l.iconSize);
            }
        }

        int count() { return apps == null ? 1 : apps.size(); }

        Drawable icon(int i) { return apps == null ? gear : apps.get(i).icon(); }

        float slotX(int i, float radius) { return cx + radius * (float) Math.cos(Math.toRadians(SLOTS[i])); }

        float slotY(int i, float radius) { return cy - radius * (float) Math.sin(Math.toRadians(SLOTS[i])); }

        /** The app in the direction of x, y from the middle (screen coordinates), at most 45° off, or -1. */
        int aim(float x, float y) {
            if (Math.hypot(x - cx, y - cy) < hub) return -1;
            double a = Math.toDegrees(Math.atan2(cy - y, x - cx)), best = 45;
            int pick = -1;
            for (int i = 0; i < count(); i++) {
                double off = Math.abs(((a - SLOTS[i]) % 360 + 540) % 360 - 180);
                if (off < best) {
                    best = off;
                    pick = i;
                }
            }
            return pick;
        }

        /** The app under x, y, or -1. */
        int under(float x, float y) {
            for (int i = 0; i < count(); i++) if (Math.hypot(x - slotX(i, r), y - slotY(i, r)) < l.dp(40)) return i;
            return -1;
        }

        /** The finger is at x, y (screen coordinates): light the app it picks. */
        void track(float x, float y) {
            int i = aiming ? aim(x, y) : under(x, y);
            if (i == lit) return;
            lit = i;
            if (i >= 0 && handle != null) handle.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            invalidate();
        }

        /** The finger let go: switch to the lit app, or close. */
        void release() {
            if (lit < 0) close(true);
            else if (apps == null) {
                close(false);
                settings(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            } else {
                Launcher.App a = apps.get(lit);
                Log.i("uchikado", "edge: switch to " + a.label);
                getLocationOnScreen(at);
                int x = (int) slotX(lit, r) - at[0], y = (int) slotY(lit, r) - at[1], s = l.dp(29);
                l.launch(a, this, new Rect(x - s, y - s, x + s, y + s));   // grows from the icon
                close(true);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {   // opened by a tap: the next touches are its own
            float x = e.getRawX(), y = e.getRawY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    aiming = Math.hypot(x - cx, y - cy) < hub;   // from the middle: aim, as when sliding in
                    track(x, y);
                    break;
                case MotionEvent.ACTION_MOVE:
                    track(x, y);
                    break;
                case MotionEvent.ACTION_UP:
                    release();   // on no app: closes
                    break;
                case MotionEvent.ACTION_CANCEL:
                    track(cx, cy);
            }
            return true;
        }

        @Override public boolean dispatchKeyEvent(KeyEvent e) {   // back, where predictive back is off
            if (e.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
            if (e.getAction() == KeyEvent.ACTION_UP) close(true);
            return true;
        }

        void fadeTo(float to, Runnable end) {
            if (fade != null) fade.cancel();
            fade = ValueAnimator.ofFloat(shown, to).setDuration(to > 0 ? 200 : 140);
            fade.setInterpolator(new DecelerateInterpolator());
            fade.addUpdateListener(v -> {
                shown = (float) v.getAnimatedValue();
                invalidate();
            });
            if (end != null) fade.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) { end.run(); }
            });
            fade.start();
        }

        int dark(float alpha) { return (int) (alpha * shown * 255) << 24 | DARK; }

        int white(float alpha) { return (int) (alpha * shown * 255) << 24 | 0xFFFFFF; }

        @Override protected void onDraw(Canvas cv) {
            getLocationOnScreen(at);
            cv.translate(-at[0], -at[1]);   // from here on, screen coordinates, as for touches
            cv.drawColor(Color.argb((int) (shown * 110), 0, 0, 0));
            int n = count();
            float rr = r * (0.6f + 0.4f * shown);   // the icons spread out from the middle as it opens
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(dark(.9f));
            if (n > 1) {   // the wheel: a dark band through the icons, from the highest to the lowest
                int lo = 360, hi = 0;
                for (int i = 0; i < n; i++) {
                    lo = Math.min(lo, SLOTS[i]);
                    hi = Math.max(hi, SLOTS[i]);
                }
                paint.setStrokeWidth(l.dp(68));
                cv.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, -hi, hi - lo, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            if (n == 1) cv.drawCircle(slotX(0, rr), slotY(0, rr), l.dp(34), paint);
            cv.drawCircle(cx, cy, hub, paint);   // the middle, with a ring that points at the lit app
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(l.dp(2));
            paint.setColor(white(.35f));
            float ring = hub * .55f;
            cv.drawCircle(cx, cy, ring, paint);
            if (lit >= 0) {
                paint.setStrokeWidth(l.dp(5));
                paint.setColor(white(1));
                cv.drawArc(cx - ring, cy - ring, cx + ring, cy + ring, -SLOTS[lit] - 28, 56, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            for (int i = 0; i < n; i++) {
                float x = slotX(i, rr), y = slotY(i, rr), s = l.dp(i == lit ? 58 : 46) * (.7f + .3f * shown);
                if (i == lit) {
                    paint.setColor(white(.25f));
                    cv.drawCircle(x, y, l.dp(36), paint);
                }
                Drawable d = icon(i);
                d.setAlpha((int) (shown * 255));
                cv.save();
                cv.translate(x - s / 2, y - s / 2);
                cv.scale(s / l.iconSize, s / l.iconSize);
                d.draw(cv);
                cv.restore();
                d.setAlpha(255);   // the home screen draws the same icon
            }
            // the lit app's name, past its icon; or what the wheel is missing
            String label = lit >= 0 && apps != null ? apps.get(lit).label
                    : apps == null ? "Allow usage access" : n == 0 ? "No recent apps" : null;
            if (label == null) return;
            CharSequence t = TextUtils.ellipsize(label, text, l.dp(180), TextUtils.TruncateAt.END);
            double a = Math.toRadians(lit >= 0 ? SLOTS[lit] : 180);
            float w = text.measureText(t, 0, t.length()) + l.dp(28), h = l.dp(36);
            float d = (n == 0 ? hub + l.dp(12) : rr + l.dp(44))
                    + (float) (Math.abs(Math.cos(a)) * w / 2 + Math.abs(Math.sin(a)) * h / 2);
            float x = cx + d * (float) Math.cos(a), y = cy - d * (float) Math.sin(a);
            x = Math.max(w / 2 + l.dp(8), Math.min(cx + hub - w / 2 - l.dp(8), x));   // on screen
            paint.setColor(dark(.9f));
            cv.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, h / 2, h / 2, paint);
            text.setAlpha((int) (shown * 255));
            cv.drawText(t, 0, t.length(), x, y - (text.ascent() + text.descent()) / 2, text);
        }
    }

    /**
     * The bar at the edge. Its window is a thin strip: everywhere else, touches go to the app below. On the strip, it
     * keeps Android's back gesture off, so that a slide in from it opens the wheel instead.
     */
    class Handle extends View {
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(l.dp(24), l.dp(112),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean moving, hidden;   // moving: held still, then dragged up or down. hidden: the wheel is open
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

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            // no back gesture from this strip (Android allows up to 200dp of each edge): a slide in is ours
            setSystemGestureExclusionRects(List.of(new Rect(0, 0, right - left, bottom - top)));
        }

        @Override protected void onDraw(Canvas cv) {
            if (hidden) return;
            float w = l.dp(moving ? 6 : 4), h = l.dp(64), rim = l.dp(1);
            float x = getWidth() - l.dp(4) - w, y = (getHeight() - h) / 2;
            paint.setColor(0x40000000);   // a dark rim, so it shows on light screens too
            cv.drawRoundRect(x - rim, y - rim, x + w + rim, y + h + rim, w / 2 + rim, w / 2 + rim, paint);
            paint.setColor(moving ? Color.WHITE : 0xB3FFFFFF);
            cv.drawRoundRect(x, y, x + w, y + h, w / 2, w / 2, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getRawX(), y = e.getRawY();
            boolean still = Math.hypot(x - x0, y - y0) <= l.slop, sliding = wheel != null && wheel.held;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x0 = x;
                    y0 = y;
                    startY = lp.y;
                    moving = false;
                    postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (moving) moveTo(startY + y - y0);
                    else if (sliding) wheel.track(x, y);
                    else if (!still) {   // slid in (any way): the wheel opens around where the thumb came in
                        removeCallbacks(hold);
                        open(y0, true);
                        if (wheel != null) wheel.track(x, y);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:   // cancel: the touch was taken away, by back or a system gesture
                    removeCallbacks(hold);
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (moving) l.prefs.edit().putFloat("edgeY", lp.y / getResources().getDisplayMetrics().density).apply();
                    else if (sliding && up) wheel.release();
                    else if (sliding) close(true);
                    else if (up && still) open(y0, false);   // a tap: the wheel stays open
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
