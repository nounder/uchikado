package app.uchikado;

import android.animation.ValueAnimator;
import android.content.Context;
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
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.MediaRoute2Info;
import android.media.MediaRouter2;
import android.media.RouteDiscoveryPreference;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.DecelerateInterpolator;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Where the phone plays its media, and switching it, as the player in the notifications does: a panel out of the
 * picker's output card, a row for each output Android offers the playing app. The phone's speaker, a headset or a
 * Bluetooth speaker plays every app's media; a cast device only this app's. Uchikado sees them through the app's
 * media router, with MEDIA_ROUTING_CONTROL: install.sh allows it.
 */
final class Outputs extends View {
    /** An output, and how it is drawn: kind is one of PHONE to SPEAKER. */
    record Row(MediaRoute2Info route, String name, int kind, boolean selected) {}

    static final int PHONE = 0, HEADPHONES = 1, BLUETOOTH = 2, TV = 3, SPEAKER = 4;

    final WindowManager wm;
    final WindowManager.LayoutParams lp;
    final Media.Playing playing;
    final String pkg;
    final RectF from;                     // the output card, on the screen: the panel grows out of it
    Runnable gone = () -> { };            // once it has closed
    final Executor main;
    MediaRouter2 router;                  // null: not allowed, or closed
    final boolean allowed;
    MediaRouter2.ScanToken scan;
    final List<Row> rows = new ArrayList<>();
    String listed = "";                   // the rows as last logged
    String switching;                     // the route being switched to, until Android has selected it
    int pressed = -1;
    final RectF panel = new RectF();      // on the screen
    float pivotX, pivotY;
    final int[] at = new int[2];
    float shown;                          // 0 to 1 opening, back to 0 closing
    ValueAnimator fade;
    boolean closing, removed;

    final float density, pad, head, rowHeight, radius, coverSize;
    final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), rim = new Paint(Paint.ANTI_ALIAS_FLAG),
            chosen = new Paint(Paint.ANTI_ALIAS_FLAG), touched = new Paint(Paint.ANTI_ALIAS_FLAG),
            cover = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG), ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    final TextPaint titleText = new TextPaint(Paint.ANTI_ALIAS_FLAG), artistText = new TextPaint(Paint.ANTI_ALIAS_FLAG),
            nameText = new TextPaint(Paint.ANTI_ALIAS_FLAG), noteText = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    String title = "", artist = "";
    final Path icon = new Path();

    final MediaRouter2.RouteCallback routes = new MediaRouter2.RouteCallback() {
        @Override public void onRoutesUpdated(List<MediaRoute2Info> all) { refresh(); }
    };
    final MediaRouter2.ControllerCallback controllers = new MediaRouter2.ControllerCallback() {
        @Override public void onControllerUpdated(MediaRouter2.RoutingController controller) { refresh(); }
    };
    final MediaRouter2.TransferCallback transfers = new MediaRouter2.TransferCallback() {
        @Override public void onTransfer(MediaRouter2.RoutingController old, MediaRouter2.RoutingController now) {
            refresh();
        }

        @Override public void onTransferFailure(MediaRoute2Info route) {
            Log.i("uchikado", "edge: output " + route.getName() + " failed for " + pkg);
            if (route.getId().equals(switching)) switching = null;
            invalidate();
        }

        @Override public void onStop(MediaRouter2.RoutingController controller) { refresh(); }
    };
    final OnBackInvokedCallback back = this::close;
    final Runnable giveUp = () -> {   // Android never said: show the rows as they are
        switching = null;
        invalidate();
    };
    final Runnable closer = this::close;

    /** c: a window context for accessibility overlays. from: the output card, on the screen. */
    Outputs(Context c, WindowManager wm, Media.Playing playing, RectF from) {
        super(c);
        this.wm = wm;
        this.playing = playing;
        this.from = from;
        pkg = playing.controller().getPackageName();
        main = c.getMainExecutor();
        density = getResources().getDisplayMetrics().density;
        pad = dp(16);
        head = dp(84);
        rowHeight = dp(56);
        radius = dp(28);
        coverSize = dp(52);
        // Focusable, for Back. The whole screen: a tap beside the panel closes it.
        lp = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
        lp.setFitInsetsTypes(0);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("uchikado outputs");

        fill.setColor(c.getColor(android.R.color.system_neutral1_900));
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1, density));
        rim.setColor(0x24FFFFFF);
        chosen.setColor(c.getColor(android.R.color.system_accent1_700));
        touched.setColor(0x1FFFFFFF);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(1.8f);   // in the icons' 24 unit square
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        ink.setColor(Color.WHITE);
        titleText.setColor(Color.WHITE);
        titleText.setTypeface(Typeface.create(Typeface.DEFAULT, 500, false));
        titleText.setTextSize(sp(16));
        artistText.setColor(0xB3FFFFFF);
        artistText.setTextSize(sp(14));
        nameText.setColor(Color.WHITE);
        nameText.setTextSize(sp(15));
        noteText.setColor(0xB3FFFFFF);
        noteText.setTextSize(sp(12));

        Bitmap art = playing.art();
        RectF art0 = new RectF(0, 0, coverSize, coverSize);
        if (art != null) {
            BitmapShader picture = new BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            float k = Math.max(coverSize / art.getWidth(), coverSize / art.getHeight());
            Matrix fit = new Matrix();
            fit.setScale(k, k);
            fit.postTranslate((coverSize - art.getWidth() * k) / 2, (coverSize - art.getHeight() * k) / 2);
            picture.setLocalMatrix(fit);
            cover.setShader(picture);
        } else cover.setShader(new LinearGradient(0, 0, 0, art0.bottom, c.getColor(android.R.color.system_accent1_600),
                c.getColor(android.R.color.system_accent1_900), Shader.TileMode.CLAMP));

        try {
            router = MediaRouter2.getInstance(c, pkg, main, this::close);
        } catch (SecurityException e) {
            router = null;   // not allowed: the panel says how
        }
        if (router != null) {
            router.registerRouteCallback(main, routes, new RouteDiscoveryPreference.Builder(List.of(), true).build());
            router.registerControllerCallback(main, controllers);
            router.registerTransferCallback(main, transfers);
            try {
                scan = router.requestScan(new MediaRouter2.ScanRequest.Builder().build());   // for cast devices
            } catch (RuntimeException ignored) { }
        } else Log.i("uchikado", "edge: outputs not allowed: run install.sh");
        allowed = router != null;
        refresh();
    }

    int dp(float value) { return Math.round(value * density); }

    float sp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, getResources().getDisplayMetrics());
    }

    /** The rows: what plays now first, then where it can go. One row for each device, whoever offers it. */
    void refresh() {
        if (router == null) {
            place();
            return;
        }
        List<MediaRouter2.RoutingController> all = router.getControllers();
        MediaRouter2.RoutingController now = all.isEmpty() ? router.getSystemController() : all.get(all.size() - 1);
        List<MediaRoute2Info> found = new ArrayList<>(now.getSelectedRoutes());
        Set<String> selected = new HashSet<>();
        for (MediaRoute2Info r : found) selected.add(r.getId());
        found.addAll(now.getTransferableRoutes());
        found.addAll(router.getRoutes());
        rows.clear();
        Set<String> ids = new HashSet<>(), devices = new HashSet<>();
        StringBuilder names = new StringBuilder();
        for (MediaRoute2Info r : found) {
            if (!ids.add(r.getId())) continue;
            if (r.isSystemRoute() && r.getType() == MediaRoute2Info.TYPE_UNKNOWN) continue;   // a stand-in
            boolean twin = false;
            for (String d : r.getDeduplicationIds()) twin |= devices.contains(d);
            if (twin) continue;   // the same device, as another app's or protocol's
            devices.addAll(r.getDeduplicationIds());
            Row row = new Row(r, String.valueOf(r.getName()), kind(r.getType()), selected.contains(r.getId()));
            rows.add(row);
            names.append(names.length() == 0 ? "" : ", ").append(row.name()).append(row.selected() ? " (on)" : "");
        }
        if (!names.toString().equals(listed)) {
            listed = names.toString();
            Log.i("uchikado", "edge: outputs for " + pkg + ": " + listed);
        }
        if (switching != null && selected.contains(switching)) {   // done: show it, then go
            switching = null;
            removeCallbacks(giveUp);
            postDelayed(closer, 600);
        }
        place();
    }

    static int kind(int type) {
        return switch (type) {
            case MediaRoute2Info.TYPE_BUILTIN_SPEAKER -> PHONE;
            case MediaRoute2Info.TYPE_BLUETOOTH_A2DP, MediaRoute2Info.TYPE_BLE_HEADSET -> BLUETOOTH;
            case MediaRoute2Info.TYPE_WIRED_HEADSET, MediaRoute2Info.TYPE_WIRED_HEADPHONES,
                    MediaRoute2Info.TYPE_USB_HEADSET, MediaRoute2Info.TYPE_HEARING_AID -> HEADPHONES;
            case MediaRoute2Info.TYPE_REMOTE_TV, MediaRoute2Info.TYPE_HDMI, MediaRoute2Info.TYPE_HDMI_ARC,
                    MediaRoute2Info.TYPE_HDMI_EARC -> TV;
            default -> SPEAKER;
        };
    }

    /** The panel's size for its rows: at the screen's right edge, for the thumb, its bottom level with the output
     * card's. */
    void place() {
        WindowMetrics m = wm.getCurrentWindowMetrics();
        Rect screen = m.getBounds();
        Insets bars = m.getWindowInsets().getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        float top = screen.top + bars.top + pad, bottom = screen.bottom - bars.bottom - pad;
        float width = Math.min(dp(320), screen.width() - bars.left - bars.right - 2 * pad);
        int fit = Math.max(1, (int) ((bottom - top - head - dp(8)) / rowHeight));
        float height = head + Math.min(fit, Math.max(1, rows.size())) * rowHeight + dp(8);
        float right = screen.right - bars.right - pad;
        float low = Math.min(bottom, Math.max(from.bottom, top + height));
        panel.set(right - width, low - height, right, low);
        pivotX = Math.max(panel.left, Math.min(panel.right, from.centerX()));
        pivotY = Math.max(panel.top, Math.min(panel.bottom, from.centerY()));
        float textWidth = width - 2 * pad - coverSize - dp(14);
        title = TextUtils.ellipsize(playing.title(), titleText, textWidth, TextUtils.TruncateAt.END).toString();
        artist = TextUtils.ellipsize(playing.artist(), artistText, textWidth, TextUtils.TruncateAt.END).toString();
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        OnBackInvokedDispatcher d = findOnBackInvokedDispatcher();
        if (d != null) d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        fade = ValueAnimator.ofFloat(0, 1).setDuration(220);
        fade.setInterpolator(new DecelerateInterpolator(2));
        fade.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            invalidate();
        });
        fade.start();
    }

    @Override protected void onDetachedFromWindow() {
        OnBackInvokedDispatcher d = findOnBackInvokedDispatcher();
        if (d != null) d.unregisterOnBackInvokedCallback(back);
        super.onDetachedFromWindow();
    }

    RectF rowAt(int i) {
        float y = panel.top + head + i * rowHeight;
        return new RectF(panel.left + dp(8), y, panel.right - dp(8), y + rowHeight);
    }

    int hit(float x, float y) {
        for (int i = 0; i < rows.size(); i++) if (rowAt(i).contains(x, y) && rowAt(i).bottom <= panel.bottom) return i;
        return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (closing) return true;
        float x = e.getRawX(), y = e.getRawY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                if (!panel.contains(x, y)) close();
                else pressed = hit(x, y);
            }
            case MotionEvent.ACTION_MOVE -> {
                if (pressed >= 0 && hit(x, y) != pressed) pressed = -1;
            }
            case MotionEvent.ACTION_UP -> {
                if (pressed >= 0 && hit(x, y) == pressed) choose(pressed);
                pressed = -1;
            }
            case MotionEvent.ACTION_CANCEL -> pressed = -1;
            default -> { }
        }
        invalidate();
        return true;
    }

    /** Play there. Where it plays already: done. */
    void choose(int i) {
        Row r = rows.get(i);
        if (r.selected() || router == null) {
            close();
            return;
        }
        Log.i("uchikado", "edge: output " + r.name() + " for " + pkg);
        switching = r.route().getId();
        removeCallbacks(giveUp);
        postDelayed(giveUp, 10_000);
        router.transferTo(r.route());
    }

    @Override protected void onDraw(Canvas cv) {
        getLocationOnScreen(at);
        cv.translate(-at[0], -at[1]);   // screen coordinates, as for touches
        cv.drawColor(Math.round(shown * 0x52) << 24);
        if (shown == 0) return;
        float s = .86f + .14f * shown;
        cv.save();
        cv.scale(s, s, pivotX, pivotY);
        if (shown < 1) cv.saveLayerAlpha(panel, Math.round(shown * 255));
        cv.drawRoundRect(panel, radius, radius, fill);
        float half = rim.getStrokeWidth() / 2;
        cv.drawRoundRect(panel.left + half, panel.top + half, panel.right - half, panel.bottom - half, radius - half,
                radius - half, rim);
        // What plays
        float cx = panel.left + pad, cy = panel.top + pad;
        cv.save();
        cv.translate(cx, cy);
        cv.drawRoundRect(0, 0, coverSize, coverSize, dp(12), dp(12), cover);
        cv.restore();
        float tx = cx + coverSize + dp(14), mid = cy + coverSize / 2;
        float gap = dp(2), th = titleText.descent() - titleText.ascent(), ah = artistText.descent() - artistText.ascent();
        float ty = mid - (th + gap + ah) / 2;
        cv.drawText(title, tx, ty - titleText.ascent(), titleText);
        cv.drawText(artist, tx, ty + th + gap - artistText.ascent(), artistText);
        // Where it plays
        if (!allowed || rows.isEmpty()) {
            String note = !allowed ? "For outputs, run install.sh" : "Looking for outputs…";
            RectF r = rowAt(0);
            cv.drawText(note, r.left + dp(16), r.centerY() - (noteText.ascent() + noteText.descent()) / 2, noteText);
        }
        float scale = dp(24) / 24f;
        for (int i = 0; i < rows.size(); i++) {
            RectF r = rowAt(i);
            if (r.bottom > panel.bottom) break;
            Row row = rows.get(i);
            float pill = r.height() / 2;
            if (row.selected()) cv.drawRoundRect(r, pill, pill, chosen);
            if (i == pressed) cv.drawRoundRect(r, pill, pill, touched);
            cv.save();
            cv.translate(r.left + dp(16), r.centerY() - dp(12));
            cv.scale(scale, scale);
            cv.drawPath(glyph(row.kind(), icon), ink);
            if (row.selected()) {
                cv.translate((r.width() - dp(16) - dp(16) - dp(24)) / scale, 0);
                cv.drawPath(check(icon), ink);
            }
            cv.restore();
            float nx = r.left + dp(56), right = r.right - dp(56);
            boolean waiting = row.route().getId().equals(switching)
                    || row.route().getConnectionState() == MediaRoute2Info.CONNECTION_STATE_CONNECTING;
            String name = TextUtils.ellipsize(row.name(), nameText, right - nx, TextUtils.TruncateAt.END).toString();
            if (waiting) {
                float nh = nameText.descent() - nameText.ascent(), wh = noteText.descent() - noteText.ascent();
                float top = r.centerY() - (nh + wh) / 2;
                cv.drawText(name, nx, top - nameText.ascent(), nameText);
                cv.drawText("Connecting…", nx, top + nh - noteText.ascent(), noteText);
            } else cv.drawText(name, nx, r.centerY() - (nameText.ascent() + nameText.descent()) / 2, nameText);
        }
        if (shown < 1) cv.restore();
        cv.restore();
    }

    /** An output's symbol, as Material draws it, in a 24 unit square: stroked. */
    static Path glyph(int kind, Path p) {
        p.reset();
        switch (kind) {
            case PHONE -> {
                p.addRoundRect(7, 2.5f, 17, 21.5f, 2.2f, 2.2f, Path.Direction.CW);
                p.moveTo(10.5f, 18.5f);
                p.lineTo(13.5f, 18.5f);
            }
            case HEADPHONES -> {
                p.addArc(4, 4.5f, 20, 20.5f, 180, 180);
                p.moveTo(4, 12.5f);
                p.lineTo(4, 15);
                p.moveTo(20, 12.5f);
                p.lineTo(20, 15);
                p.addRoundRect(3, 14, 8, 20.5f, 1.8f, 1.8f, Path.Direction.CW);
                p.addRoundRect(16, 14, 21, 20.5f, 1.8f, 1.8f, Path.Direction.CW);
            }
            case BLUETOOTH -> {
                p.moveTo(7, 7.5f);
                p.lineTo(17, 16.5f);
                p.lineTo(12, 21);
                p.lineTo(12, 3);
                p.lineTo(17, 7.5f);
                p.lineTo(7, 16.5f);
            }
            case TV -> {
                p.addRoundRect(2.5f, 4.5f, 21.5f, 17, 2, 2, Path.Direction.CW);
                p.moveTo(8, 20.5f);
                p.lineTo(16, 20.5f);
            }
            default -> {
                p.addRoundRect(6, 2.5f, 18, 21.5f, 2.2f, 2.2f, Path.Direction.CW);
                p.addCircle(12, 14.5f, 3.5f, Path.Direction.CW);
                p.addCircle(12, 7, .6f, Path.Direction.CW);
            }
        }
        return p;
    }

    static Path check(Path p) {
        p.reset();
        p.moveTo(5.5f, 12.5f);
        p.lineTo(10, 17);
        p.lineTo(18.5f, 7.5f);
        return p;
    }

    /** Stop listening to Android, fade out, then take the window away. */
    void close() {
        if (closing) return;
        closing = true;
        release();
        if (fade != null) fade.cancel();
        lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        try {
            wm.updateViewLayout(this, lp);
        } catch (RuntimeException e) {   // never shown, or gone already
            gone.run();
            return;
        }
        fade = ValueAnimator.ofFloat(shown, 0).setDuration(150);
        fade.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            invalidate();
        });
        fade.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { remove(); }
        });
        fade.start();
    }

    /** At once. */
    void remove() {
        if (removed) return;
        removed = true;
        release();
        closing = true;
        if (fade != null && fade.isRunning()) fade.cancel();
        try {
            if (isAttachedToWindow()) wm.removeView(this);
        } catch (RuntimeException ignored) { }
        gone.run();
    }

    void release() {
        removeCallbacks(giveUp);
        removeCallbacks(closer);
        MediaRouter2 r = router;
        router = null;
        if (r == null) return;
        if (scan != null) r.cancelScanRequest(scan);
        scan = null;
        r.unregisterTransferCallback(transfers);
        r.unregisterControllerCallback(controllers);
        r.unregisterRouteCallback(routes);
    }
}
