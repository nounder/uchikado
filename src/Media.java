package app.uchikado;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.service.notification.NotificationListenerService;
import android.util.Log;
import java.io.IOException;
import java.util.List;

/** The picker's media controls. Android shows the apps' media sessions only to a notification listener, so this is one,
 * in name only: its manifest entry turns off every type of notification, and it reads none. */
public class Media extends NotificationListenerService {
    /** One app's media session: what plays, or what was playing and is paused. art: its cover, square, or null. */
    record Playing(MediaController controller, String title, String artist, Bitmap art, boolean playing,
            boolean next) {
        /** The bits of EdgeModel.planLayout's mediaButtons. */
        int buttons() {
            return 1 << EdgeModel.PLAY_PAUSE | (next ? 1 << EdgeModel.NEXT : 0) | 1 << EdgeModel.OUTPUT;
        }

        /** EdgeModel.PLAY_PAUSE or NEXT. */
        void press(int button) {
            MediaController.TransportControls to = controller.getTransportControls();
            String what = button == EdgeModel.NEXT ? "next" : playing ? "pause" : "play";
            Log.i("uchikado", "edge: media " + what + " in " + controller.getPackageName());
            try {
                if (button == EdgeModel.NEXT) to.skipToNext();
                else if (playing) to.pause();
                else to.play();
            } catch (RuntimeException ignored) { }   // the app has ended its session meanwhile
        }

        /** The app's own screen for what plays, else the app. options: the activity's, and its leave to start. */
        void open(Context c, LauncherApps la, Bundle options) {
            String pkg = controller.getPackageName();
            Log.i("uchikado", "edge: media open in " + pkg);
            PendingIntent player = controller.getSessionActivity();
            if (player != null)
                try {
                    player.send(c, 0, null, null, null, null, options);
                    return;
                } catch (PendingIntent.CanceledException | RuntimeException ignored) { }   // gone: the app, then
            try {
                List<LauncherActivityInfo> main = la.getActivityList(pkg, Process.myUserHandle());
                if (!main.isEmpty()) la.startMainActivity(main.get(0).getComponentName(), main.get(0).getUser(), null,
                        options);
            } catch (RuntimeException ignored) { }   // uninstalled meanwhile
        }
    }

    /**
     * The session Android lists first that is playing, else the first that is paused. Null if there is none, or if
     * Uchikado is not allowed to see them (install.sh allows it). Some binder calls, and the artwork may come along
     * with the metadata: off the main thread.
     */
    static Playing now(Context c) {
        try {
            List<MediaController> sessions = c.getSystemService(MediaSessionManager.class)
                    .getActiveSessions(new ComponentName(c, Media.class));
            MediaController paused = null;
            PlaybackState pausedState = null;
            for (MediaController m : sessions) {
                PlaybackState s = m.getPlaybackState();
                if (s == null) continue;
                if (s.isActive()) return playing(c, m, s, true);
                if (paused == null && s.getState() == PlaybackState.STATE_PAUSED) {
                    paused = m;
                    pausedState = s;
                }
            }
            return paused == null ? null : playing(c, paused, pausedState, false);
        } catch (RuntimeException e) {   // SecurityException: not allowed. Or a session that ended as it was read
            return null;
        }
    }

    static Playing playing(Context c, MediaController m, PlaybackState s, boolean playing) {
        MediaMetadata data = m.getMetadata();
        String pkg = m.getPackageName(), app = pkg;
        try {
            PackageManager pm = c.getPackageManager();
            app = pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)))
                    .toString();
        } catch (PackageManager.NameNotFoundException ignored) { }
        String title = text(data, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
        String artist = text(data, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        if (title.isEmpty()) {   // the app's name instead
            title = app;
            if (artist.equals(app)) artist = "";
        }
        return new Playing(m, title, artist, art(c, data), playing,
                (s.getActions() & PlaybackState.ACTION_SKIP_TO_NEXT) != 0);
    }

    /** The cover, cut square from the middle and as big as the media card: a picture in the metadata, else one the
     * app links to. Null if there is none, or Uchikado may not read the link. */
    static Bitmap art(Context c, MediaMetadata data) {
        if (data == null) return null;
        int size = Math.round(112 * c.getResources().getDisplayMetrics().density);
        for (String key : List.of(MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON)) {
            Bitmap b = data.getBitmap(key);
            if (b != null && b.getWidth() > 0 && b.getHeight() > 0)
                try {
                    return square(b, size);
                } catch (RuntimeException ignored) { }   // one it cannot copy: the title and buttons all the same
        }
        for (String key : List.of(MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)) {
            String link = data.getString(key);
            if (link == null || link.isBlank()) continue;
            Uri uri = Uri.parse(link);
            String scheme = uri.getScheme();
            if (!"content".equals(scheme) && !"android.resource".equals(scheme) && !"file".equals(scheme)) continue;
            try {   // shrunk while it is decoded: covers can be large
                return square(ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), uri),
                        (decoder, info, source) -> {
                            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                            float k = Math.min(1, (float) size / Math.max(1, Math.min(w, h)));
                            decoder.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
                            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        }), size);
            } catch (IOException | RuntimeException ignored) { }   // not ours to read, or not a picture
        }
        return null;
    }

    static Bitmap square(Bitmap b, int size) {
        if (b.getConfig() == Bitmap.Config.HARDWARE) b = b.copy(Bitmap.Config.ARGB_8888, false);
        int side = Math.min(b.getWidth(), b.getHeight());
        Bitmap cut = Bitmap.createBitmap(b, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side);
        return side == size ? cut : Bitmap.createScaledBitmap(cut, size, size, true);
    }

    /** The first of these keys with some text, trimmed. "" if none has. */
    static String text(MediaMetadata data, String... keys) {
        if (data == null) return "";
        for (String key : keys) {
            CharSequence t = data.getText(key);
            if (t != null && !t.toString().isBlank()) return t.toString().strip();
        }
        return "";
    }
}
