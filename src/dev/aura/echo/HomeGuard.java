package dev.aura.echo;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/** Starts with the system; whenever Amazon's home screen comes to the front, Aura takes over again. */
public class HomeGuard extends AccessibilityService {
    private static final String AMAZON_HOME = "com.amazon.paladin";
    private long last;

    @Override protected void onServiceConnected() { bringAura(); }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName(), cls = e.getClassName();
        if (pkg == null || !AMAZON_HOME.contentEquals(pkg)) return;
        if (cls != null && !cls.toString().contains("MMLauncherActivity")) return;   // leave other Amazon screens alone
        bringAura();
    }

    private void bringAura() {
        long now = System.currentTimeMillis();
        if (now - last < 1500) return;
        last = now;
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    @Override public void onInterrupt() {}
}
