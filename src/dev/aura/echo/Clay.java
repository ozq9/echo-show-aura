package dev.aura.echo;

import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;

/**
 * "Clay Dark" palette (after the Clay KDE Plasma theme): warm charcoal surfaces, ivory text,
 * one restrained terracotta accent used only for focus / active elements. Flat, no glow.
 */
final class Clay {
    private Clay() {}

    static final int VIEW      = 0xFF1F1E1D;   // page background
    static final int WINDOW    = 0xFF262624;   // cards, panels
    static final int RAISED    = 0xFF2E2D2A;   // chips, pressed rows
    static final int LINE      = 0xFF3A3835;   // borders, dividers
    static final int SELECTION = 0xFF4A3F3A;   // warm neutral selection
    static final int TEXT      = 0xFFF0EEE6;   // ivory
    static final int MUTED     = 0xFFB0AEA5;
    static final int FAINT     = 0xFF85837C;
    static final int ACCENT    = 0xFFD97757;   // clay
    static final int ACCENT_DEEP = 0xFFC6613F;
    static final int ERROR     = 0xFFC4584E;

    static final int R_CONTROL = 6;    // buttons / fields (px at 160 dpi = dp)
    static final int R_WINDOW = 10;    // cards

    static GradientDrawable box(int fill, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (stroke != 0) d.setStroke(1, stroke);
        return d;
    }

    /** Pill shape like the Clay task manager. */
    static GradientDrawable pill(int fill, int stroke) { return box(fill, 999, stroke); }

    static StateListDrawable pressable(int normal, int pressed, int radius) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, box(pressed, radius, 0));
        s.addState(new int[]{}, box(normal, radius, 0));
        return s;
    }
}
