package app.uchikado;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Back and home, for the edge handle's wheel: pull straight in from the handle, or on past the middle of the screen.
 * Android lets an app press back in other apps only from an accessibility service. This one asks for nothing else:
 * declared without a config file, it gets no events and can't read the screen. install.sh turns it on
 * (Settings → Accessibility → Uchikado back).
 */
public class Back extends AccessibilityService {
    static Back on;   // connected: turned on in Settings

    @Override protected void onServiceConnected() { on = this; }

    @Override public boolean onUnbind(Intent i) {
        on = null;
        return super.onUnbind(i);
    }

    @Override public void onDestroy() {
        on = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override public void onInterrupt() { }
}
