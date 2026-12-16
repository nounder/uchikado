package app.uchikado;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

/** Back, Home and short taps under the handle. No accessibility events or screen content. */
public class Back extends AccessibilityService {
    static Back on;   // connected: turned on in Settings
    static Edge edge;

    @Override protected void onServiceConnected() {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null || (info.getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) == 0) return;
        on = this;
        if (edge != null) edge.update();
    }

    boolean tap(int display, float x, float y, GestureResultCallback result) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription tap = new GestureDescription.Builder().setDisplayId(display)
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 32)).build();
        return dispatchGesture(tap, result, null);
    }

    void disconnect() {
        if (on != this) return;
        on = null;
        if (edge != null) edge.update();
    }

    @Override public boolean onUnbind(Intent i) {
        disconnect();
        return super.onUnbind(i);
    }

    @Override public void onDestroy() {
        disconnect();
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override public void onInterrupt() { }
}
