package app.uchikado;

import android.accessibilityservice.AccessibilityService;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RenderEffect;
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
import android.view.animation.PathInterpolator;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

/**
 * The edge handle: an invisible strip on the right edge of the screen, for the right thumb, over every app (needs
 * "Display over other apps"). Slide in from it and keep the thumb down: the picker opens (see Picker). Above the
 * thumb, Android's recent apps that are not on the first home page; below it, that page; straight in, back
 * and then home (through the Back accessibility service). Let go on an app to switch to it. Tap the handle: the
 * picker stays open, tap an app. Swipe from the right edge near the top or bottom for the picker.
 * In the middle, the outer rim keeps Android's predictive Back gesture.
 */
class Edge {
    static final int BACK_LIT = -2, HOME_LIT = -3;  // straight in: back once pulled in a little, then home
    static final int DARK = 0x202124;
    final Launcher l;
    Context c;                   // window context for our overlay windows: they live on when the launcher is behind
    WindowManager wm;
    Handle handle;
    Picker picker, closing;      // the current picker and any unfinished dismissal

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
        if (closing != null) closing.fade.end();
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
        Picker p = closing;
        if (p != null && !held && !p.held && p.lit == -1 && Math.abs(p.cy - y) <= l.slop) {
            // A second tap in the same spot reverses the fade.
            closing = null;
            picker = p;
            p.fade.removeAllListeners();
            p.fade.cancel();
            p.dismiss = 0;
            p.setNativeBlur(wm.isCrossWindowBlurEnabled());
            p.lp.flags &= ~(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            wm.updateViewLayout(p, p.lp);
        } else {
            if (closing != null) closing.fade.end();
            List<Launcher.App> recent = recent();
            Log.i("uchikado", "edge: " + (recent == null ? "no recent apps: no DUMP permission" : recent.size() + " recent app(s)"));
            p = picker = new Picker(recent, x, y, held);
            wm.addView(p, p.lp);
        }
        if (!held) {   // tapped: it stays open, and back closes it
            OnBackInvokedDispatcher d = p.findOnBackInvokedDispatcher();
            if (d != null) d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, p.back);
            p.fadeTo(1, null);
        }
    }

    void close(boolean animate) {
        if (picker == null) return;
        Picker p = picker;
        picker = null;
        if (!p.held) {
            OnBackInvokedDispatcher d = p.findOnBackInvokedDispatcher();
            if (d != null) d.unregisterOnBackInvokedCallback(p.back);
        }
        if (animate) {
            p.lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            wm.updateViewLayout(p, p.lp);   // while it fades, it takes no touches and gives the focus back
            closing = p;
            p.fadeTo(0, () -> {
                closing = null;
                wm.removeView(p);
            });
        } else {
            if (p.fade != null) p.fade.cancel();
            p.reveal(0);
            wm.removeView(p);
        }
    }

    /**
     * Both modes use one fixed grid. During a slide only the selected app floats above it.
     * Straight in is reserved for Back and, further in, Home.
     */
    class Picker extends View {
        final boolean held, blind;   // slide (the handle owns the touch), missing recents permission
        final WindowManager.LayoutParams lp;
        final float x0, cx, cy, top, left, size;
        final float row = l.dp(44), cell = l.dp(56), homeAt = l.dp(192);
        final float liftedSize = l.dp(68), hoverOffset = l.dp(48);
        final List<Item> items = new ArrayList<>();
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(), shadow = new Paint();
        final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final int[] at = new int[2];
        final BackGesture gesture;
        final Indicator indicator;
        final OnBackInvokedCallback back;
        int homeBlur;
        final Consumer<Boolean> blurChanged = enabled -> {
            if (isOpen()) setNativeBlur(enabled);
        };
        boolean nativeBlur, passToHandle;
        int lit = -1;   // original cell, BACK_LIT, HOME_LIT or nothing
        float fingerX, fingerY, shown, dismiss;
        long frame = SystemClock.uptimeMillis(), changed = frame;
        ValueAnimator fade;

        class Item {
            final Launcher.App app;
            final Drawable icon;
            final float x, y, pitch;   // the hit target stays here throughout a slide
            float drawX, drawY, lift, opacity = 1;
            float fromX, fromY, fromLift;
            long started;

            Item(Launcher.App app, float x, float y, float pitch) {
                this.app = app;
                icon = app.icon();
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
                float targetX = selected ? Math.max(left + liftedSize / 2, fingerX - hoverOffset) : x;
                float targetY = selected ? Math.max(top + liftedSize / 2, fingerY - hoverOffset) : y;
                drawX = targetX + (fromX - targetX) * k;
                drawY = targetY + (fromY - targetY) * k;
                lift = selected ? 1 - (1 - fromLift) * k : fromLift * k;
                return remaining > 0;
            }

            float diameter() { return size + (liftedSize - size) * lift; }
        }

        /** recent: null if not allowed. x, y: screen point where the thumb came in. */
        Picker(List<Launcher.App> recent, float x, float y, boolean held) {
            super(c);
            this.held = held;
            blind = recent == null;
            fingerX = x0 = x;
            fingerY = cy = y;
            ViewConfiguration config = ViewConfiguration.get(c);
            gesture = new BackGesture(getResources().getDisplayMetrics().density, config.getScaledEdgeSlop(),
                    l.slop, config.getScaledMinimumFlingVelocity());
            indicator = new Indicator();
            back = !held && Build.VERSION.SDK_INT >= 34 ? predictiveBack() : () -> close(true);
            WindowMetrics m = wm.getCurrentWindowMetrics();
            Rect b = m.getBounds();
            Insets bars = m.getWindowInsets().getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            top = b.top + bars.top + l.dp(8);
            left = b.left + bars.left + l.dp(8);
            float bottom = b.bottom - bars.bottom - l.dp(8);
            cx = b.right - bars.right - cell / 2 - l.dp(8);
            // below: the first home page. Only the rows and columns from its first app to its last, each way
            int r0 = Launcher.ROWS, r1 = -1, c0 = Launcher.COLS, c1 = -1;
            for (int s = 0; s < Launcher.PER; s++) if (l.appAt(s) != null) {
                r0 = Math.min(r0, s / Launcher.COLS);
                r1 = Math.max(r1, s / Launcher.COLS);
                c0 = Math.min(c0, s % Launcher.COLS);
                c1 = Math.max(c1, s % Launcher.COLS);
            }
            float pitch = cell;
            if (r1 >= 0) pitch = Math.min(cell, Math.min((bottom - cy - row) / (r1 - r0 + 1),
                    (cx - left) / (c1 - c0 + .5f)));
            // One resting size above and below. Keep recents usable even when there is no room below.
            boolean fits = pitch >= l.dp(30);
            size = (fits ? pitch : cell) * .82f;
            float iy = cy - row - cell / 2;
            Set<String> first = new HashSet<>(l.slots.subList(0, Math.min(Launcher.PER, l.slots.size())));
            if (recent != null) for (Launcher.App a : recent) {
                if (iy - cell / 2 < top) break;
                if (first.contains(a.key)) continue;
                items.add(new Item(a, cx, iy, cell));
                iy -= cell;
            }
            if (fits) for (int s = 0; s < Launcher.PER; s++) {
                Launcher.App a = l.appAt(s);
                if (a != null) items.add(new Item(a, cx - (c1 - s % Launcher.COLS) * pitch,
                        cy + row + (s / Launcher.COLS - r0 + .5f) * pitch, pitch));
            }
            // Keep the tint strongest behind the picker icons.
            float gridLeft = fits && r1 >= 0 ? cx - (c1 - c0 + .5f) * pitch : cx;
            float to = Math.max(b.left, Math.min(gridLeft, cx - cell) - l.dp(200));
            int[] colors = new int[12];
            float[] stops = new float[12];
            for (int i = 0; i < 12; i++) {
                float t = i / 11f;
                float a = falloff(t);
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
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, getResources().getDisplayMetrics()));
            text.setTextAlign(Paint.Align.CENTER);
        }

        void setNativeBlur(boolean enabled) {
            if (nativeBlur == enabled) return;
            nativeBlur = enabled;
            reveal(shown);
        }

        float falloff(float t) {
            float f = Math.max(0, (t - .3f) / .7f);
            return 1 - f * f * (3 - 2 * f);
        }

        boolean isOpen() { return picker == this; }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            wm.addCrossWindowBlurEnabledListener(blurChanged);
        }

        @Override protected void onDetachedFromWindow() {
            wm.removeCrossWindowBlurEnabledListener(blurChanged);
            super.onDetachedFromWindow();
        }

        int appAt(float x, float y) {
            // Include the margin at the right so going straight up the edge also selects recents.
            x = Math.min(cx, x);
            for (int i = 0; i < items.size(); i++) {
                Item t = items.get(i);
                if (Math.abs(x - t.x) <= t.pitch / 2 && Math.abs(y - t.y) <= t.pitch / 2) return i;
            }
            return -1;
        }

        void slide(float x, float y, long time, float velocity, boolean up) {
            boolean moved = x != fingerX || y != fingerY;
            fingerX = x;
            fingerY = y;
            float dy = Math.abs(y - cy);
            if (dy >= row) {
                gesture.reset();
                select(appAt(x, y));
            } else {
                // Don't count the extra travel into Home as a reversal when returning to Back.
                float distance = Math.max(0, x0 - Math.max(x, cx - homeAt));
                if (!up || moved) gesture.move(distance, dy, time, velocity);
                boolean back = up ? gesture.commit(velocity) : gesture.state == BackGesture.State.ACTIVE;
                select(cx - x >= homeAt ? HOME_LIT : back ? BACK_LIT : -1);
            }
            // A shallow pull only peeks. Travelling into either bank of apps fully reveals it.
            float pull = Math.max((x0 - x) / l.dp(160), dy / row);
            float remaining = 1 - Math.min(1, pull);
            reveal(1 - remaining * remaining);
        }

        void select(int i) {
            if (i == lit) return;
            int previous = lit;
            lit = i;
            changed = SystemClock.uptimeMillis();
            if (held && previous >= 0) items.get(previous).startMove(changed);
            if (held && i >= 0) items.get(i).startMove(changed);
            View source = held ? handle : this;
            if (i >= 0) source.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            else if (i == BACK_LIT || i == HOME_LIT) {
                source.performHapticFeedback(Build.VERSION.SDK_INT >= 34 ? HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                        : HapticFeedbackConstants.VIRTUAL_KEY);
            } else if (held && previous == BACK_LIT && Build.VERSION.SDK_INT >= 34) {
                source.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE);
            }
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
                int x = (int) t.drawX - at[0], y = (int) t.drawY - at[1];
                int s = (int) (t.diameter() / 2);
                l.launch(t.app, this, new Rect(x - s, y - s, x + s, y + s));   // grows from the icon
                close(true);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {   // opened by a tap: the next touches are its own
            // The input dispatcher can still target this window until the frame after close.
            // Only a new gesture starting on the handle can pass through. Never launch a stale icon.
            if (!isOpen()) {
                if (handle == null) return true;
                handle.getLocationOnScreen(at);
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    passToHandle = picker == null && e.getRawX() >= at[0] && e.getRawX() < at[0] + handle.getWidth()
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
            if (held) return true;   // the thumb's are the handle's; others, while it is down, do nothing
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    select(appAt(e.getRawX(), e.getRawY()));
                    break;
                case MotionEvent.ACTION_UP:
                    select(appAt(e.getRawX(), e.getRawY()));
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
            if (isOpen() && e.getAction() == KeyEvent.ACTION_UP) close(true);
            return true;
        }

        /** The tap-open picker owns Back. Android sends progress in both directions, including cancellation. */
        OnBackInvokedCallback predictiveBack() {
            return new OnBackAnimationCallback() {
                float start;

                @Override public void onBackStarted(BackEvent event) {
                    if (picker != Picker.this) return;
                    if (fade != null) fade.cancel();
                    start = shown;
                }

                @Override public void onBackProgressed(BackEvent event) {
                    if (picker == Picker.this) reveal(start * (1 - event.getProgress()));
                }

                @Override public void onBackCancelled() {
                    if (picker == Picker.this) fadeTo(1, null);
                }

                @Override public void onBackInvoked() {
                    if (picker == Picker.this) close(true);
                }
            };
        }

        /** Keep the scrim, icons and blur in step on entry, reversal and dismissal. */
        void reveal(float amount) {
            shown = Math.min(1, Math.max(0, amount));
            int radius = Math.round(l.dp(12) * shown * shown);
            int behind = nativeBlur ? radius : 0;
            float dim = shown * (nativeBlur ? .10f : .19f);
            if (lp.getBlurBehindRadius() != behind || lp.dimAmount != dim) {
                lp.setBlurBehindRadius(behind);
                lp.dimAmount = dim;
                wm.updateViewLayout(this, lp);
            }
            // Without cross-window blur we can still blur our own launcher, behind the separate picker window.
            int home = !nativeBlur && l.root.getWindowVisibility() == VISIBLE ? radius : 0;
            if (home != homeBlur) {
                homeBlur = home;
                l.root.setRenderEffect(home == 0 ? null : RenderEffect.createBlurEffect(home, home, Shader.TileMode.CLAMP));
            }
            invalidate();
        }

        void fadeTo(float to, Runnable end) {
            if (fade != null) fade.cancel();
            fade = ValueAnimator.ofFloat(shown, to).setDuration(to > 0 ? 180 : 150);
            fade.setInterpolator(new DecelerateInterpolator());
            fade.addUpdateListener(v -> {
                if (to == 0) dismiss = v.getAnimatedFraction();
                reveal((float) v.getAnimatedValue());
            });
            if (end != null) fade.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) { end.run(); }
            });
            fade.start();
        }

        // Underdamped step. All the motion is based on elapsed time, independent of refresh rate.
        float spring(long ms) {
            if (ms >= 300) return 1;
            double t = ms / 38.0;
            return (float) (1 - Math.exp(-.7 * t) * (Math.cos(t) + .7 * Math.sin(t)));
        }

        @Override protected void onDraw(Canvas cv) {
            getLocationOnScreen(at);
            cv.translate(-at[0], -at[1]);   // screen coordinates, as for touches
            glow.setAlpha(Math.round(shown * 255 * (nativeBlur ? .64f : .8f)));
            cv.drawPaint(glow);
            long now = SystemClock.uptimeMillis(), since = now - changed;
            float k = 1 - (float) Math.exp(-Math.max(1, Math.min(32, now - frame)) / 48.0);
            frame = now;
            Item active = held && lit >= 0 ? items.get(lit) : null;
            boolean easing = (lit == BACK_LIT || lit == HOME_LIT) && since < 300;
            if (active != null && picker == this) easing = active.move(now, true);
            for (Item t : items) {
                // The lifted icon is drawn once, last. Leave its original cell empty.
                if (t == active) continue;
                easing |= t.move(now, false);
                float opacity = 1;
                if (active != null) {
                    float gap = (float) Math.hypot(t.drawX - active.drawX, t.drawY - active.drawY) - active.diameter() / 2;
                    opacity = .58f * Math.min(1, Math.max(0, gap / (.8f * size)));
                } else if (!held && lit >= 0 && t == items.get(lit)) opacity = .65f;
                t.opacity += (opacity - t.opacity) * k;
                if (Math.abs(opacity - t.opacity) < .005f) t.opacity = opacity;
                else easing = true;
                drawIcon(cv, t);
            }
            if (blind && gesture.state == BackGesture.State.HIDDEN) {
                String label = "For recent apps, run install.sh";
                float w = text.measureText(label) + l.dp(28), h = l.dp(36), y = cy - row - cell / 2;
                float x = Math.max(w / 2 + l.dp(8), cx + cell / 2 - w / 2);
                paint.setColor((int) (.9f * shown * 255) << 24 | DARK);
                cv.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, h / 2, h / 2, paint);
                text.setAlpha((int) (shown * 255));
                cv.drawText(label, x, y - (text.ascent() + text.descent()) / 2, text);
            }
            if (active != null) {
                float diameter = active.diameter();
                cv.save();
                cv.translate(active.drawX, active.drawY + diameter * .07f);
                cv.scale(diameter * .74f, diameter * .74f);
                shadow.setAlpha((int) (shown * active.lift * 255));
                cv.drawCircle(0, 0, 1, shadow);
                cv.restore();
                active.opacity = 1;
                drawIcon(cv, active);
            } else if (held) indicator.draw(cv, since);
            if (easing) postInvalidateOnAnimation();
        }

        void drawIcon(Canvas cv, Item t) {
            int alpha = Math.round(shown * t.opacity * 255);
            if (alpha == 0) return;
            float s = t.diameter();
            t.icon.setAlpha(alpha);
            cv.save();
            cv.translate(t.drawX - s / 2, t.drawY - s / 2);
            cv.scale(s / l.iconSize, s / l.iconSize);
            t.icon.draw(cv);
            cv.restore();
            t.icon.setAlpha(255);   // the home screen draws the same icon
        }

        /** The indicator stretches in place at the right edge, level with the start of the swipe. */
        class Indicator {
            final Path path = new Path();
            final PathInterpolator stretch = new PathInterpolator(.19f, 1.27f, .71f, .86f);
            final PathInterpolator width = new PathInterpolator(.7f, -.24f, .48f, 1.21f);
            final int surface, ink;

            Indicator() {
                boolean night = getResources().getConfiguration().isNightModeActive();
                if (Build.VERSION.SDK_INT >= 34) {
                    surface = c.getColor(night ? android.R.color.system_secondary_container_dark
                            : android.R.color.system_secondary_fixed_dim);
                    ink = c.getColor(night ? android.R.color.system_on_secondary_container_dark
                            : android.R.color.system_on_secondary_fixed);
                } else {
                    surface = c.getColor(night ? android.R.color.system_accent2_700 : android.R.color.system_accent2_200);
                    ink = c.getColor(night ? android.R.color.system_accent2_100 : android.R.color.system_accent2_800);
                }
            }

            void draw(Canvas cv, long since) {
                if (gesture.state == BackGesture.State.HIDDEN) return;
                boolean home = lit == HOME_LIT, armed = home || lit == BACK_LIT;
                float active = armed ? spring(since) : 0;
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

    /**
     * The handle: an invisible strip at the edge, a window of its own; everywhere else, touches go to the app below.
     * The two ends take horizontal swipes all the way to the physical edge.
     */
    class Handle extends View {
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(l.dp(24), handleHeight(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        boolean atRim, tapped;
        int systemEdgeStart;
        List<Rect> pickerSwipes = List.of();
        final VelocityTracker velocity = VelocityTracker.obtain();
        float x0, y0;

        Handle() {
            super(Edge.this.c);
            lp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            lp.setFitInsetsTypes(0);                      // right at the edge of the screen
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("uchikado edge");
        }

        int handleHeight() {
            return Math.round(wm.getCurrentWindowMetrics().getBounds().height() * .80f);
        }

        @Override protected void onConfigurationChanged(Configuration config) {
            super.onConfigurationChanged(config);
            int height = handleHeight();
            if (handle != this || lp.height == height) return;
            lp.height = height;
            wm.updateViewLayout(this, lp);
            requestApplyInsets();
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            // The view's insets can be clipped to its current width. Measure the full Back area
            // on the display and leave 12 dp beyond it for the picker along the entire handle.
            int edge = wm.getCurrentWindowMetrics().getWindowInsets().getInsets(WindowInsets.Type.systemGestures()).right;
            int width = Math.max(l.dp(24), edge + l.dp(12));
            if (width != lp.width) {
                lp.width = width;
                wm.updateViewLayout(this, lp);
            }
            systemEdgeStart = lp.width - edge;
            // Android allows 200 dp total. Give 80 dp to each end and keep 40 dp for the
            // middle shortcut, where swiping from the very edge still belongs to Android.
            int budget = Math.min(lp.height, l.dp(200)), end = budget * 2 / 5;
            int middle = budget - 2 * end, top = (lp.height - middle) / 2;
            pickerSwipes = edge == 0 ? List.of() : List.of(
                    new Rect(0, 0, lp.width, end),
                    new Rect(0, top, lp.width - l.dp(12), top + middle),
                    new Rect(0, lp.height - end, lp.width, lp.height));
            setSystemGestureExclusionRects(pickerSwipes);
            return super.onApplyWindowInsets(insets);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getRawX(), y = e.getRawY();
            boolean still = Math.hypot(x - x0, y - y0) <= l.slop, sliding = picker != null && picker.held;
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) velocity.clear();
            velocity.addMovement(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x0 = x;
                    y0 = y;
                    atRim = e.getX() >= systemEdgeStart;
                    for (Rect r : pickerSwipes) if (r.contains((int) e.getX(), (int) e.getY())) atRim = false;
                    tapped = true;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (sliding || !still) {
                        if (!sliding) {
                            tapped = false;
                            // SystemUI takes horizontal rim swipes with ACTION_CANCEL. Don't flash
                            // the picker or tick its haptics while it decides.
                            if (atRim && Math.abs(x - x0) > Math.abs(y - y0)) break;
                            open(x0, y0, true);
                        }
                        velocity.computeCurrentVelocity(1000);
                        if (picker != null) picker.slide(x, y, e.getEventTime(), -velocity.getXVelocity(), false);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:   // cancel: the touch was taken away, by back or a system gesture
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (sliding && up) {
                        velocity.computeCurrentVelocity(1000);
                        picker.slide(x, y, e.getEventTime(), -velocity.getXVelocity(), true);
                        picker.release();
                    } else if (sliding) close(false);
                    else if (up && still && tapped
                            && e.getEventTime() - e.getDownTime() < ViewConfiguration.getLongPressTimeout())
                        open(x0, y0, false);   // a tap: the picker stays open
            }
            return true;
        }
    }
}
