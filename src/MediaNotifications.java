package app.uchikado;

import android.app.Notification;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Keep only notification keys and media tokens. A paused session can outlive its notification. */
public final class MediaNotifications extends NotificationListenerService {
    private final Map<String, MediaSession.Token> posted = new HashMap<>();
    // Listener callbacks run on main. The picker's reader takes an immutable snapshot.
    static volatile Set<MediaSession.Token> tokens = Set.of();

    @Override public void onListenerConnected() {
        posted.clear();
        StatusBarNotification[] active = getActiveNotifications();
        if (active != null) for (StatusBarNotification n : active) record(n);
        publish();
    }

    @Override public void onListenerDisconnected() {
        posted.clear();
        publish();
    }

    @Override public void onNotificationPosted(StatusBarNotification n) {
        if (record(n)) publish();
    }

    private boolean record(StatusBarNotification n) {
        Bundle extras = n.getNotification().extras;
        MediaSession.Token token = extras == null ? null
                : extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token.class);
        if (token == null) return posted.remove(n.getKey()) != null;
        return !token.equals(posted.put(n.getKey(), token));
    }

    @Override public void onNotificationRemoved(StatusBarNotification n) {
        if (posted.remove(n.getKey()) != null) publish();
    }

    private void publish() {
        Set<MediaSession.Token> next = Set.copyOf(posted.values());
        if (next.equals(tokens)) return;
        tokens = next;
        if (Back.edge != null) Back.edge.mediaChanged();
    }
}
