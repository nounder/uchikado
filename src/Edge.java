package app.uchikado;

import android.accessibilityservice.AccessibilityService;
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
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextPaint;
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
 * around where it came in, like Blender's pie menus. The app in the thumb's direction grows; let go to switch to it,
 * or let go back in the middle to switch to none. Straight in is free: pull a little and let go to go back, or on
 * beyond the wheel's arc to go home (both through the Back accessibility service). Tap the handle: the same wheel
 * stays open, tap an app. Hold the handle, then move it up or down the edge.
 * A slide in from the right edge is also Android's back gesture, which would take the touch away from us. So the
 * handle keeps back off its own short strip of the edge (gesture exclusion); back works everywhere else on both edges.
 */
class Edge {
    /** Where the apps go on the wheel, newest first, in degrees (0 = right, 90 = up): above and below straight in. */
    static final int[] SLOTS = {150, 210, 120, 240, 90, 270};
    static final int BACK = 180, BACK_LIT = -2, HOME_LIT = -3;   // straight in: back once pulled far enough, then home
    static final int DARK = 0x202124;
    final Launcher l;
    Context c;                   // window context for our overlay windows: they live on when the launcher is behind
    WindowManager wm;
    Handle handle;
    Wheel wheel;                 // the recent apps, while open
    final OnBackInvokedCallback back = () -> close(true);

    Edge(Launcher l) { this.l = l; }

    static double off(double a, int b) { return Math.abs(((a - b) % 360 + 540) % 360 - 180); }   // degrees apart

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

    /** Back in the app on screen, through our accessibility service. Off: Settings → Accessibility, to turn it on. */
    void goBack() {
        if (Back.on != null) {
            Log.i("uchikado", "edge: back");
            Back.on.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            return;
        }
        Log.i("uchikado", "edge: back needs the accessibility service");
        l.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Home, as the home button does it: through our accessibility service, else by opening the home screen (us). */
    void goHome() {
        Log.i("uchikado", "edge: home");
        if (Back.on != null) Back.on.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        else l.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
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

    /** Opens the wheel around where the thumb came in (x, y). held: it is still down, and picks where it lets go. */
    void open(float x, float y, boolean held) {
        if (wheel != null || handle == null) return;
        List<Launcher.App> recent = recent();
        Log.i("uchikado", "edge: " + (recent == null ? "no usage access" : recent.size() + " recent app(s)"));
        Wheel w = wheel = new Wheel(recent, x, y, held);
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
     * edge: the newest just above straight in, the next just below, older ones further out. Straight in stays free:
     * pulled in a little there, it is back; on beyond the arc of icons, home. As in Blender's pie menus, the app
     * in the thumb's direction from the middle is lit, however far the thumb goes; in the middle, none is. The lit app
     * grows, slowly. Opened by a tap, it stays open: touch an app, or start in the middle and aim; let go to switch to
     * it. Elsewhere, or back, closes it.
     */
    class Wheel extends View {
        final List<Launcher.App> apps;   // null: no usage access, and one item that asks for it instead
        final boolean held;              // the thumb that opened it is still down, on the handle
        final WindowManager.LayoutParams lp;
        final float r = l.dp(120), hub = l.dp(36), cx, cy;   // radius of the icons and of the middle; the middle
        final float glowR = r + l.dp(120);                     // the glow
        final float x0, y0, backAt = l.dp(40), homeAt = r + l.dp(32);   // where the thumb came in; back after coming
                                                                        // in this far; home this far from the middle,
                                                                        // beyond the icons
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final Path arrow = new Path();
        final int[] at = new int[2];
        final float[] grow;     // each app: 0 resting .. 1 lit, easing toward where it is going
        long frame = SystemClock.uptimeMillis();   // the last one drawn, to ease by time
        Drawable gear;          // the icon that asks for usage access
        boolean aiming = true;  // this touch picks by direction from the middle, else by the icon under the finger
        int lit = -1;           // the app picked if the finger lets go now, or BACK_LIT, HOME_LIT
        float pull;             // straight in: 0 .. 1 how far toward back
        float shown;            // 0 closed .. 1 open
        ValueAnimator fade;

        /** x, y: screen point where the thumb came in. The wheel goes as close to it as the screen allows. */
        Wheel(List<Launcher.App> apps, float x, float y, boolean held) {
            super(c);
            this.apps = apps;
            this.held = held;
            x0 = x;
            y0 = y;
            grow = new float[count()];
            WindowMetrics m = wm.getCurrentWindowMetrics();
            Rect b = m.getBounds();
            Insets bars = m.getWindowInsets().getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            float reach = r + l.dp(40), top = b.top + bars.top + reach, bottom = b.bottom - bars.bottom - reach;
            cx = b.right - hub;   // the middle touches the edge, under the thumb
            cy = top > bottom ? (top + bottom) / 2 : Math.max(top, Math.min(bottom, y));
            // the glow: dark under the icons, then fading out smoothly (smoothstep), from near black to a cool navy
            int[] colors = new int[12];
            float[] stops = new float[12];
            for (int i = 0; i < 12; i++) {
                float t = i / 11f, f = Math.max(0, Math.min(1, (t - .35f) / .65f)), a = .88f * (1 - f * f * (3 - 2 * f));
                stops[i] = t;
                colors[i] = Math.round(a * 255) << 24 | Math.round(6 + 10 * t) << 16 | Math.round(8 + 14 * t) << 8
                        | Math.round(16 + 30 * t);
            }
            glow.setShader(new RadialGradient(cx, cy, glowR, colors, stops, Shader.TileMode.CLAMP));
            // held: the touch stays with the handle, and the focus with the app below. Tapped: it takes both
            lp = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, held
                    ? WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE : 0,
                    PixelFormat.TRANSLUCENT);
            lp.setFitInsetsTypes(0);   // the whole screen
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

        /** The app in the direction of x, y from the middle (screen coordinates), at most 45° off, or -1. Straight in
         *  (held only): the back arrow as soon as the thumb moves in, back once it came in backAt (pull on the way),
         *  home once homeAt from the middle. */
        int aim(float x, float y) {
            pull = 0;
            double d = Math.hypot(x - cx, y - cy), a = Math.toDegrees(Math.atan2(cy - y, x - cx));
            float in = x0 - x;   // how far the thumb came in from the edge
            if (d < hub) {       // in the middle: no app yet, but straight in (within 45°) already shows back
                if (!held || in <= 0 || Math.abs(y - y0) > in) return -1;
            } else {
                double best = held ? off(a, BACK) : 45;
                int pick = held && best < 45 ? BACK_LIT : -1;
                for (int i = 0; i < count(); i++)
                    if (off(a, SLOTS[i]) < best) {
                        best = off(a, SLOTS[i]);
                        pick = i;
                    }
                if (pick != BACK_LIT) return pick;
            }
            pull = Math.max(0, Math.min(1, in / backAt));
            return pull < 1 ? -1 : d >= homeAt ? HOME_LIT : BACK_LIT;
        }

        /** The app under x, y, or -1. */
        int under(float x, float y) {
            for (int i = 0; i < count(); i++) if (Math.hypot(x - slotX(i, r), y - slotY(i, r)) < l.dp(40)) return i;
            return -1;
        }

        /** The finger is at x, y (screen coordinates): light the app it picks. */
        void track(float x, float y) {
            float was = pull;
            int i = aiming ? aim(x, y) : under(x, y);
            if (pull != was) invalidate();
            if (i == lit) return;
            lit = i;
            if (i != -1 && handle != null) handle.performHapticFeedback(i == HOME_LIT
                    ? HapticFeedbackConstants.CONFIRM : HapticFeedbackConstants.CLOCK_TICK);
            invalidate();
        }

        /** The finger let go: switch to the lit app, go back or home, or close. */
        void release() {
            if (lit == BACK_LIT) {
                close(true);
                goBack();
            } else if (lit == HOME_LIT) {
                close(true);
                goHome();
            } else if (lit < 0) close(true);
            else if (apps == null) {
                close(false);
                settings(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            } else {
                Launcher.App a = apps.get(lit);
                Log.i("uchikado", "edge: switch to " + a.label);
                getLocationOnScreen(at);
                int x = (int) slotX(lit, r) - at[0], y = (int) slotY(lit, r) - at[1], s = l.dp(32);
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
            fade = ValueAnimator.ofFloat(shown, to).setDuration(to > 0 ? 220 : 150);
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

        int white(float alpha) { return (int) (alpha * shown * 255) << 24 | 0xFFFFFF; }

        @Override protected void onDraw(Canvas cv) {
            getLocationOnScreen(at);
            cv.translate(-at[0], -at[1]);   // from here on, screen coordinates, as for touches
            int n = count();
            glow.setAlpha((int) (shown * 255));
            cv.drawCircle(cx, cy, glowR * (.75f + .25f * shown), glow);
            // the lit app grows and the others shrink back, slowly: eased by time, ~90 ms to get 2/3 of the way
            long now = SystemClock.uptimeMillis(), dt = Math.max(1, Math.min(32, now - frame));
            frame = now;
            float k = 1 - (float) Math.exp(-dt / 90.0);
            boolean easing = false;
            for (int i = 0; i < n; i++) {
                float to = i == lit ? 1 : 0;
                grow[i] += (to - grow[i]) * k;
                if (Math.abs(to - grow[i]) < .004f) grow[i] = to;
                else easing = true;
            }
            if (easing) postInvalidateOnAnimation();
            float rr = r * (.6f + .4f * shown);   // the icons spread out from the middle as it opens
            for (int i = 0; i < n; i++) {
                float g = grow[i] * grow[i] * (3 - 2 * grow[i]);   // smooth at both ends
                float s = (l.dp(46) + l.dp(22) * g) * (.7f + .3f * shown), out = l.dp(10) * g;   // and moves out a bit
                float x = slotX(i, rr + out), y = slotY(i, rr + out);
                Drawable d = icon(i);
                d.setAlpha((int) (shown * 255));
                cv.save();
                cv.translate(x - s / 2, y - s / 2);
                cv.scale(s / l.iconSize, s / l.iconSize);
                d.draw(cv);
                cv.restore();
                d.setAlpha(255);   // the home screen draws the same icon
            }
            if (pull > 0) {   // straight in: an arrow that comes out and grows as the thumb pulls. Beyond the arc: home
                boolean armed = lit == BACK_LIT || lit == HOME_LIT;
                float p = armed ? 1 : pull, x = cx - hub - (rr - hub) * p, h = l.dp(9 + 9 * p);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(white(armed ? .22f : .1f * p));
                cv.drawCircle(x, cy, h * 1.6f, paint);
                arrow.rewind();
                if (lit == HOME_LIT) {   // a roof, and the walls under it
                    arrow.moveTo(x - h * .85f, cy - h * .05f);
                    arrow.lineTo(x, cy - h * .85f);
                    arrow.lineTo(x + h * .85f, cy - h * .05f);
                    arrow.moveTo(x - h * .6f, cy - h * .25f);
                    arrow.lineTo(x - h * .6f, cy + h * .75f);
                    arrow.lineTo(x + h * .6f, cy + h * .75f);
                    arrow.lineTo(x + h * .6f, cy - h * .25f);
                } else {
                    arrow.moveTo(x + h * .45f, cy - h);
                    arrow.lineTo(x - h * .55f, cy);
                    arrow.lineTo(x + h * .45f, cy + h);
                }
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(l.dp(3));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(white(.35f + .65f * p));
                cv.drawPath(arrow, paint);
                paint.setStyle(Paint.Style.FILL);
            }
            // what the wheel is missing, if anything
            String label = apps == null ? "Allow usage access" : n == 0 ? "No recent apps" : null;
            if (label == null) return;
            double a = Math.toRadians(SLOTS[0]);
            float w = text.measureText(label) + l.dp(28), h = l.dp(36);
            float d = (n == 0 ? hub + l.dp(12) : rr + l.dp(44))
                    + (float) (Math.abs(Math.cos(a)) * w / 2 + Math.abs(Math.sin(a)) * h / 2);
            float x = cx + d * (float) Math.cos(a), y = cy - d * (float) Math.sin(a);
            x = Math.max(w / 2 + l.dp(8), Math.min(cx + hub - w / 2 - l.dp(8), x));   // on screen
            paint.setColor((int) (.9f * shown * 255) << 24 | DARK);
            cv.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, h / 2, h / 2, paint);
            text.setAlpha((int) (shown * 255));
            cv.drawText(label, x, y - (text.ascent() + text.descent()) / 2, text);
        }
    }

    /**
     * The bar at the edge. Its window is a thin strip: everywhere else, touches go to the app below. On the strip, it
     * keeps Android's back gesture off, so that a slide in from it opens the wheel instead. 200 dp tall: the most of
     * an edge Android lets an app keep back off.
     */
    class Handle extends View {
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(l.dp(24), l.dp(200),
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
            float w = l.dp(moving ? 6 : 4), h = l.dp(192), rim = l.dp(1);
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
                        open(x0, y0, true);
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
                    else if (up && still) open(x0, y0, false);   // a tap: the wheel stays open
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
