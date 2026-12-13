package app.uchikado;

import android.accessibilityservice.AccessibilityService;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextPaint;
import android.util.Log;
import android.util.TypedValue;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.IOException;
import java.util.*;

/**
 * The edge handle: an invisible strip on the right edge of the screen, for the right thumb, over every app (needs
 * "Display over other apps"). Slide in from it and keep the thumb down: the picker opens (see Picker). Above the
 * thumb, Android's recent apps that are not on the first home page; below it, that page; straight in, back
 * and then home (through the Back accessibility service). Let go on an app to switch to it. Tap the handle: the
 * picker stays open, tap an app. Hold the handle, then move it up or down the edge.
 * A slide in from the right edge is also Android's back gesture, which would take the touch away from us. So the
 * handle keeps back off its own short strip of the edge (gesture exclusion); back works everywhere else on both edges.
 */
class Edge {
    static final int BACK_LIT = -2, HOME_LIT = -3;  // straight in: back once pulled in a little, then home
    static final int DARK = 0x202124;
    final Launcher l;
    Context c;                   // window context for our overlay windows: they live on when the launcher is behind
    WindowManager wm;
    Handle handle;
    Picker picker;               // while open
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

    /**
     * The apps in Android's recent apps, newest first, as its recents screen has them: one swiped away there is gone
     * here too. Without the one on screen and without home. Android keeps that list to itself and the recents screen,
     * except in its dump (what `adb shell dumpsys activity recents` prints), which an app may read with the DUMP and
     * PACKAGE_USAGE_STATS permissions; only adb can grant those (install.sh does). Null without them.
     */
    List<Launcher.App> recent() {
        String dump;
        try {
            Process p = new ProcessBuilder("dumpsys", "activity", "recents").redirectErrorStream(true).start();
            dump = new String(p.getInputStream().readAllBytes());   // a few ms
        } catch (IOException e) {
            dump = "";
        }
        if (!dump.contains("RECENT TASKS")) return null;   // "Permission Denial: can't dump ActivityManager ..."
        Map<String, Launcher.App> byPackage = new HashMap<>();
        for (Launcher.App a : l.sorted) byPackage.putIfAbsent(a.info.getComponentName().getPackageName(), a);
        // "  * Recent #0: Task{b79a369 #12 type=standard A=10170:com.google.android.deskclock}", newest first. Then,
        // among its lines, "intent={... flg=0x10000000 ...}" and "mActivityComponent=com.google.android.deskclock/..."
        LinkedHashSet<Launcher.App> out = new LinkedHashSet<>();
        boolean task = false, front = false, hidden = false;
        for (String line : dump.split("\n")) {
            line = line.trim();
            if (line.startsWith("* Recent #")) {
                task = line.contains(" type=standard ");   // not home, not the recents screen
                front = line.startsWith("* Recent #0:");    // the newest: an app here is the one on screen
                hidden = false;
            } else if (task && line.startsWith("intent={")) {   // hidden from the recents screen, as there
                int f = line.indexOf(" flg=0x");
                hidden = f >= 0 && (Long.parseLong(line.substring(f + 7).split("[ }]")[0], 16)
                        & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0;
            } else if (task && line.startsWith("mActivityComponent=")) {
                task = false;
                Launcher.App a = byPackage.get(line.substring(19).split("/")[0]);   // apps with an icon to open
                if (!front && !hidden && a != null) out.add(a);
            }
        }
        return new ArrayList<>(out);
    }

    /** Opens the picker where the thumb came in (x, y). held: it is still down, and picks where it lets go. */
    void open(float x, float y, boolean held) {
        if (picker != null || handle == null) return;
        List<Launcher.App> recent = recent();
        Log.i("uchikado", "edge: " + (recent == null ? "no recent apps: no DUMP permission" : recent.size() + " recent app(s)"));
        Picker p = picker = new Picker(recent, x, y, held);
        wm.addView(p, p.lp);
        if (!held) {   // tapped: it stays open, and back closes it
            OnBackInvokedDispatcher d = p.findOnBackInvokedDispatcher();
            if (d != null) d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        }
        p.fadeTo(1, null);
    }

    void close(boolean animate) {
        if (picker == null) return;
        Picker p = picker;
        picker = null;
        if (!p.held) {
            OnBackInvokedDispatcher d = p.findOnBackInvokedDispatcher();
            if (d != null) d.unregisterOnBackInvokedCallback(back);
        }
        if (animate) {
            p.lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            wm.updateViewLayout(p, p.lp);   // while it fades, it takes no touches and gives the focus back
            p.fadeTo(0, () -> wm.removeView(p));
        } else {
            if (p.fade != null) p.fade.cancel();
            wm.removeView(p);
        }
    }

    /**
     * What a slide in from the handle opens, at the height where the thumb came in. Straight in, a row kept free, tall
     * enough that a quick, sloppy pull stays in it: back once the thumb came in a little, home further in. Above it, a
     * column at the edge: Android's recent apps (see recent()) that are not on the first home page, the newest nearest.
     * Below it, that first home page, from the row down and from the edge in: its apps where they are on the home
     * screen and as big, but tight together, and without its empty rows and columns at the sides. The app under the finger grows, slowly; let go on it
     * to switch to it. Opened by a tap, it stays open: tap an app. Elsewhere, or back, closes it.
     */
    class Picker extends View {
        final boolean held;              // the thumb that opened it is still down, on the handle
        final boolean blind;             // not allowed to read Android's recent apps
        final WindowManager.LayoutParams lp;
        final float x0, cx, cy;          // where the thumb came in; the middle of the column, and of the row
        final float row = l.dp(44), cell = l.dp(56);   // the row's half height; the column's icons, one each cell
        final float backAt = l.dp(40), homeAt = l.dp(192);   // back once the thumb came in this far; home this far in
        final List<Item> items = new ArrayList<>();
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final Path arrow = new Path();
        final int[] at = new int[2];
        int lit = -1;           // the item picked if the finger lets go now, or BACK_LIT, HOME_LIT
        float pull;             // in the row: 0 .. 1 how far toward back
        float shown;            // 0 closed .. 1 open
        long frame = SystemClock.uptimeMillis();   // the last one drawn, to ease by time
        ValueAnimator fade;

        /** An app on screen: its middle, its cell (where a finger picks it) and its icon's size. */
        class Item {
            final Launcher.App app;
            final Drawable icon;
            final float x, y, w, h, size;
            float grow;   // 0 resting .. 1 lit, easing toward where it is going

            Item(Launcher.App app, float x, float y, float w, float h, float size) {
                this.app = app;
                this.icon = app.icon();
                this.x = x;
                this.y = y;
                this.w = w;
                this.h = h;
                this.size = size;
            }
        }

        /** recent: null if not allowed. x, y: screen point where the thumb came in. */
        Picker(List<Launcher.App> recent, float x, float y, boolean held) {
            super(c);
            this.held = held;
            blind = recent == null;
            x0 = x;
            WindowMetrics m = wm.getCurrentWindowMetrics();
            Rect b = m.getBounds();
            Insets bars = m.getWindowInsets().getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            float top = b.top + bars.top + l.dp(8), bottom = b.bottom - bars.bottom - l.dp(8);
            cx = b.right - cell / 2 - l.dp(8);
            cy = y;   // the row is always where the thumb is: it starts in it
            float iy = cy - row - cell / 2;   // above: up the edge from the row, as many as fit
            Set<String> first = new HashSet<>(l.slots.subList(0, Math.min(Launcher.PER, l.slots.size())));
            if (recent != null) for (Launcher.App a : recent) {
                if (iy - cell / 2 < top) break;
                if (first.contains(a.key)) continue;   // below, on the first home page
                items.add(new Item(a, cx, iy, cell, cell, cell * .82f));
                iy -= cell;
            }
            // below: the first home page. Only the rows and columns from its first app to its last, each way
            int r0 = Launcher.ROWS, r1 = -1, c0 = Launcher.COLS, c1 = -1;
            for (int s = 0; s < Launcher.PER; s++) if (l.appAt(s) != null) {
                r0 = Math.min(r0, s / Launcher.COLS);
                r1 = Math.max(r1, s / Launcher.COLS);
                c0 = Math.min(c0, s % Launcher.COLS);
                c1 = Math.max(c1, s % Launcher.COLS);
            }
            // its icons as big as the home screen has them on this screen (see Home), but tight together, as far
            // apart across as down; smaller if they need be to fit
            float w = b.width() - bars.left - bars.right, h = b.height() - bars.top - bars.bottom;
            float cw = w / (w >= l.dp(600) && h >= l.dp(500) ? 2 : 1) / Launcher.COLS, ch = (h - l.dp(40)) / Launcher.ROWS;
            float gap = l.dp(10), size = Math.min(l.iconSize, Math.min(cw * .75f, ch * (l.names ? .6f : .75f)));
            float g = Math.min(size + gap, (bottom - cy - row) / (r1 - r0 + 1));   // a cell
            size = Math.min(size, g - gap);
            float left = cx + g / 2 - (c1 - c0 + 1) * g;   // its last column under the column above
            if (size >= l.dp(24)) for (int s = 0; s < Launcher.PER; s++) {   // too low for it, else
                Launcher.App a = l.appAt(s);
                if (a != null) items.add(new Item(a, left + (s % Launcher.COLS - c0 + .5f) * g,
                        cy + row + (s / Launcher.COLS - r0 + .5f) * g, g, g, size));
            }
            // the glow: dark at the edge, fading out smoothly (smoothstep) past the icons, from near black to navy
            float to = Math.min(left, cx - cell) - l.dp(240);
            int[] colors = new int[12];
            float[] stops = new float[12];
            for (int i = 0; i < 12; i++) {
                float t = i / 11f, f = Math.max(0, Math.min(1, (t - .3f) / .7f)), a = .85f * (1 - f * f * (3 - 2 * f));
                stops[i] = t;
                colors[i] = Math.round(a * 255) << 24 | Math.round(6 + 10 * t) << 16 | Math.round(8 + 14 * t) << 8
                        | Math.round(16 + 30 * t);
            }
            glow.setShader(new LinearGradient(b.right, 0, to, 0, colors, stops, Shader.TileMode.CLAMP));
            // held: the thumb's touch stays with the handle, and the focus with the app below. Tapped: it takes both.
            // Held, it still takes other touches (and drops them): Android shows an overlay that lets touches through
            // at most 80% opaque, and the icons would look faded
            lp = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    held ? WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE : 0, PixelFormat.TRANSLUCENT);
            lp.setFitInsetsTypes(0);   // the whole screen
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("uchikado picker");
            text.setColor(Color.WHITE);
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, getResources().getDisplayMetrics()));
            text.setTextAlign(Paint.Align.CENTER);
        }

        /** What the finger at x, y (screen coordinates) picks: an item, BACK_LIT, HOME_LIT or -1. In the row (held
         *  only): no app; back once the thumb came in backAt (pull on the way), home once homeAt in. */
        int pick(float x, float y) {
            pull = 0;
            if (held && Math.abs(y - cy) < row) {
                pull = Math.max(0, Math.min(1, (x0 - x) / backAt));
                return pull < 1 ? -1 : cx - x >= homeAt ? HOME_LIT : BACK_LIT;
            }
            for (int i = 0; i < items.size(); i++) {
                Item t = items.get(i);
                if (Math.abs(x - t.x) <= t.w / 2 && Math.abs(y - t.y) <= t.h / 2) return i;
            }
            return -1;
        }

        /** The finger is at x, y (screen coordinates): light what it picks. */
        void track(float x, float y) {
            float was = pull;
            int i = pick(x, y);
            if (pull != was) invalidate();
            if (i == lit) return;
            lit = i;
            if (i != -1 && handle != null) handle.performHapticFeedback(i >= 0 ? HapticFeedbackConstants.CLOCK_TICK
                    : Build.VERSION.SDK_INT >= 34 ? HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE   // back, home:
                    : HapticFeedbackConstants.VIRTUAL_KEY);                                             // felt, light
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
            else {
                Item t = items.get(lit);
                Log.i("uchikado", "edge: switch to " + t.app.label);
                getLocationOnScreen(at);
                int x = (int) t.x - at[0], y = (int) t.y - at[1], s = (int) (t.size / 2);
                l.launch(t.app, this, new Rect(x - s, y - s, x + s, y + s));   // grows from the icon
                close(true);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {   // opened by a tap: the next touches are its own
            if (held) return true;   // the thumb's are the handle's; others, while it is down, do nothing
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    track(e.getRawX(), e.getRawY());
                    break;
                case MotionEvent.ACTION_UP:
                    release();   // on no app: closes
                    break;
                case MotionEvent.ACTION_CANCEL:
                    lit = -1;
                    invalidate();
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
            glow.setAlpha((int) (shown * 255));
            cv.drawPaint(glow);
            // the lit app grows and the others shrink back, slowly: eased by time, ~90 ms to get 2/3 of the way
            long now = SystemClock.uptimeMillis(), dt = Math.max(1, Math.min(32, now - frame));
            frame = now;
            float k = 1 - (float) Math.exp(-dt / 90.0);
            boolean easing = false;
            for (int i = 0; i < items.size(); i++) {
                Item t = items.get(i);
                float to = i == lit ? 1 : 0;
                t.grow += (to - t.grow) * k;
                if (Math.abs(to - t.grow) < .004f) t.grow = to;
                else easing = true;
            }
            if (easing) postInvalidateOnAnimation();
            for (int i = 0; i < items.size(); i++) if (i != lit) drawItem(cv, items.get(i));
            if (blind) {   // where the recent apps would be: what allows them
                String label = "For recent apps, run install.sh";
                float w = text.measureText(label) + l.dp(28), h = l.dp(36), y = cy - row - cell / 2;
                float x = Math.max(w / 2 + l.dp(8), cx + cell / 2 - w / 2);
                paint.setColor((int) (.9f * shown * 255) << 24 | DARK);
                cv.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, h / 2, h / 2, paint);
                text.setAlpha((int) (shown * 255));
                cv.drawText(label, x, y - (text.ascent() + text.descent()) / 2, text);
            }
            if (lit >= 0) drawItem(cv, items.get(lit));   // on top of its neighbours as it grows
            if (pull > 0) {   // the row: an arrow that comes out and grows as the thumb pulls in. Further in: home
                boolean armed = lit == BACK_LIT || lit == HOME_LIT;
                float p = armed ? 1 : pull, x = cx - l.dp(36) - l.dp(84) * p, h = l.dp(9 + 9 * p);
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
        }

        /** An icon in its cell, coming in from the edge as the picker opens; growing as it is lit. */
        void drawItem(Canvas cv, Item t) {
            float g = t.grow * t.grow * (3 - 2 * t.grow);   // smooth at both ends
            float s = t.size * (1 + .3f * g) * (.8f + .2f * shown), x = t.x + (1 - shown) * l.dp(24);
            t.icon.setAlpha((int) (shown * 255));
            cv.save();
            cv.translate(x - s / 2, t.y - s / 2);
            cv.scale(s / l.iconSize, s / l.iconSize);
            t.icon.draw(cv);
            cv.restore();
            t.icon.setAlpha(255);   // the home screen draws the same icon
        }
    }

    /**
     * The handle: an invisible strip at the edge, a window of its own; everywhere else, touches go to the app below.
     * On the strip, it keeps Android's back gesture off, so that a slide in from it opens the picker instead. 200 dp
     * tall: the most of an edge Android lets an app keep back off.
     */
    class Handle extends View {
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(l.dp(24), l.dp(200),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        boolean moving;   // held still, then dragged up or down
        float x0, y0;
        int startY;
        final Runnable hold = () -> {    // held still: from now on it follows the finger
            moving = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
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

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getRawX(), y = e.getRawY();
            boolean still = Math.hypot(x - x0, y - y0) <= l.slop, sliding = picker != null && picker.held;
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
                    else if (sliding) picker.track(x, y);
                    else if (!still) {   // slid in (any way): the picker opens where the thumb came in
                        removeCallbacks(hold);
                        open(x0, y0, true);
                        if (picker != null) picker.track(x, y);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:   // cancel: the touch was taken away, by back or a system gesture
                    removeCallbacks(hold);
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (moving) l.prefs.edit().putFloat("edgeY", lp.y / getResources().getDisplayMetrics().density).apply();
                    else if (sliding && up) picker.release();
                    else if (sliding) close(true);
                    else if (up && still) open(x0, y0, false);   // a tap: the picker stays open
                    moving = false;
            }
            return true;
        }

        void moveTo(float y) {   // any height clear of the status bar and the home gesture
            int max = wm.getCurrentWindowMetrics().getBounds().height() / 2 - lp.height / 2 - l.dp(48);
            lp.y = (int) Math.max(-max, Math.min(max, y));
            wm.updateViewLayout(this, lp);
        }
    }
}
