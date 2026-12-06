package dev.aura.echo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * The assistant's "face", drawn flat in the Clay palette:
 * idle = warm grey disc with a small clay dot, listening = clay disc with level rings,
 * thinking = busy arc, speaking = ivory voice bars, error = muted red.
 */
final class OrbView extends View {
    static final int IDLE = 0, LISTENING = 1, THINKING = 2, SPEAKING = 3, ERROR = 4;

    private int state = IDLE;
    private float level, shownLevel;
    private final long t0 = System.currentTimeMillis();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    OrbView(Context c) {
        super(c);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
        bar.setColor(Clay.TEXT);
        setState(IDLE);
    }

    void setState(int s) { state = s; invalidate(); }
    void setLevel(float l) { level = l; }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        float base = Math.min(w, h) * 0.2f;
        float t = (System.currentTimeMillis() - t0) / 1000f;
        shownLevel += (level - shownLevel) * 0.3f;

        switch (state) {
            case LISTENING: {
                float rad = base * (1f + shownLevel * 0.25f);
                halo.setColor(Clay.ACCENT); halo.setAlpha((int) (40 + 60 * shownLevel));
                c.drawCircle(cx, cy, rad * (1.25f + shownLevel * 0.35f), halo);
                ring.setColor(Clay.ACCENT); ring.setStrokeWidth(2f);
                for (int i = 0; i < 2; i++) {
                    float p = (t * 0.8f + i * 0.5f) % 1f;
                    ring.setAlpha((int) (150 * (1 - p)));
                    c.drawCircle(cx, cy, rad * (1.15f + p * 0.6f), ring);
                }
                fill.setColor(Clay.ACCENT);
                c.drawCircle(cx, cy, rad, fill);
                drawBars(c, cx, cy, rad, t, 0.25f + shownLevel * 1.2f, 3.0f);
                break;
            }
            case THINKING: {
                fill.setColor(Clay.SELECTION);
                c.drawCircle(cx, cy, base * 0.95f, fill);
                ring.setColor(Clay.LINE); ring.setAlpha(255); ring.setStrokeWidth(4f);
                float rr = base * 1.22f;
                c.drawCircle(cx, cy, rr, ring);
                ring.setColor(Clay.ACCENT);
                r.set(cx - rr, cy - rr, cx + rr, cy + rr);
                float a = (t * 300f) % 360f, sweep = 50 + 60 * (float) Math.abs(Math.sin(t * 1.6));
                c.drawArc(r, a, sweep, false, ring);
                // three dots
                for (int i = 0; i < 3; i++) {
                    float p = (float) Math.max(0, Math.sin(t * 5 - i * 0.7));
                    bar.setAlpha((int) (110 + 145 * p));
                    c.drawCircle(cx + (i - 1) * base * 0.32f, cy - p * 4, base * 0.09f, bar);
                }
                bar.setAlpha(255);
                break;
            }
            case SPEAKING: {
                float rad = base * (1.02f + 0.03f * (float) Math.sin(t * 3));
                halo.setColor(Clay.ACCENT); halo.setAlpha(36);
                c.drawCircle(cx, cy, rad * 1.3f, halo);
                fill.setColor(Clay.ACCENT_DEEP);
                c.drawCircle(cx, cy, rad, fill);
                drawBars(c, cx, cy, rad, t, 0.55f, 7.5f);
                break;
            }
            case ERROR: {
                fill.setColor(Clay.ERROR);
                c.drawCircle(cx, cy, base * 0.9f, fill);
                bar.setAlpha(255);
                c.drawRoundRect(cx - 3, cy - base * 0.38f, cx + 3, cy + base * 0.12f, 3, 3, bar);
                c.drawCircle(cx, cy + base * 0.3f, 3.5f, bar);
                break;
            }
            default: {   // idle: quiet and still-ish
                float breathe = 0.5f + 0.5f * (float) Math.sin(t * 1.1);
                ring.setColor(Clay.LINE); ring.setAlpha(255); ring.setStrokeWidth(1.5f);
                c.drawCircle(cx, cy, base * (1.18f + 0.03f * breathe), ring);
                fill.setColor(Clay.WINDOW);
                c.drawCircle(cx, cy, base * 0.9f, fill);
                fill.setColor(Clay.ACCENT); fill.setAlpha((int) (170 + 85 * breathe));
                c.drawCircle(cx, cy, base * 0.14f, fill);
                fill.setAlpha(255);
            }
        }
        if (state == IDLE) postInvalidateDelayed(80); else postInvalidateOnAnimation();
    }

    /** Five rounded voice bars inside the disc. */
    private void drawBars(Canvas c, float cx, float cy, float rad, float t, float amp, float speed) {
        float bw = rad * 0.13f, gap = rad * 0.11f;
        float total = 5 * bw + 4 * gap, x0 = cx - total / 2f;
        float[] phase = {0f, 1.3f, 2.1f, 0.7f, 1.8f};
        float[] shape = {0.45f, 0.75f, 1f, 0.75f, 0.45f};
        for (int i = 0; i < 5; i++) {
            float wob = 0.5f + 0.5f * (float) Math.sin(t * speed + phase[i] * 2.4f);
            float hh = Math.max(bw, rad * 0.95f * shape[i] * Math.min(1f, amp) * (0.45f + 0.55f * wob));
            float x = x0 + i * (bw + gap);
            r.set(x, cy - hh / 2f, x + bw, cy + hh / 2f);
            c.drawRoundRect(r, bw / 2f, bw / 2f, bar);
        }
    }
}
