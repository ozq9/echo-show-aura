package dev.aura.echo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/** Now playing (from the PC): cover, title, artist, progress, transport, volume, output PC / Echo. */
final class PlayerView extends LinearLayout {
    interface Actions { void music(String action); }

    private final ImageView cover;
    private final TextView clock, clockDate, coverEmpty, source, title, artist, album, elapsed, total, volume, outPc, outEcho;
    private final Progress progress;
    private final Icon play;
    private final boolean de;
    private Music.State st = new Music.State();

    PlayerView(Context ctx, boolean de, Actions act) {
        super(ctx);
        this.de = de;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(40, 14, 20, 18);
        Typeface light = Typeface.create("sans-serif-light", Typeface.NORMAL);
        Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
        Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);

        // ---- clock (the player replaces the clock screen, so it keeps the time)
        LinearLayout clockRow = new LinearLayout(ctx);
        clockRow.setOrientation(HORIZONTAL);
        clockRow.setGravity(Gravity.BOTTOM);
        clock = tv(ctx, 34, Clay.TEXT, light);
        clock.setIncludeFontPadding(false);
        clockRow.addView(clock);
        clockDate = tv(ctx, 15, Clay.MUTED, regular);
        clockDate.setPadding(14, 0, 0, 3);
        clockRow.addView(clockDate);
        LayoutParams cl = new LayoutParams(-1, -2);
        cl.bottomMargin = 16;
        addView(clockRow, cl);

        // ---- cover + titles
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout art = new FrameLayout(ctx);
        art.setBackground(Clay.box(Clay.RAISED, Clay.R_WINDOW, Clay.LINE));
        art.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Clay.R_WINDOW); }
        });
        art.setClipToOutline(true);
        cover = new ImageView(ctx);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        coverEmpty = tv(ctx, 64, Clay.FAINT, light);
        coverEmpty.setText("♪");
        coverEmpty.setGravity(Gravity.CENTER);
        art.addView(coverEmpty, new FrameLayout.LayoutParams(-1, -1));
        top.addView(art, new LayoutParams(190, 190));

        LinearLayout titles = new LinearLayout(ctx);
        titles.setOrientation(VERTICAL);
        titles.setPadding(26, 0, 0, 0);
        source = tv(ctx, 12, Clay.ACCENT, medium);
        source.setLetterSpacing(0.12f);
        source.setSingleLine(true);
        titles.addView(source);
        title = tv(ctx, 27, Clay.TEXT, regular);
        title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(0, 0.95f);
        title.setPadding(0, 8, 0, 0);
        titles.addView(title);
        artist = tv(ctx, 18, Clay.MUTED, regular);
        artist.setSingleLine(true); artist.setEllipsize(TextUtils.TruncateAt.END);
        artist.setPadding(0, 6, 0, 0);
        titles.addView(artist);
        album = tv(ctx, 14, Clay.FAINT, regular);
        album.setSingleLine(true); album.setEllipsize(TextUtils.TruncateAt.END);
        album.setPadding(0, 3, 0, 0);
        titles.addView(album);
        top.addView(titles, new LayoutParams(0, -2, 1f));
        addView(top);

        // ---- progress
        progress = new Progress(ctx);
        LayoutParams pp = new LayoutParams(-1, 16);
        pp.topMargin = 16;
        addView(progress, pp);
        LinearLayout times = new LinearLayout(ctx);
        elapsed = tv(ctx, 12, Clay.FAINT, regular);
        total = tv(ctx, 12, Clay.FAINT, regular);
        total.setGravity(Gravity.END);
        times.addView(elapsed, new LayoutParams(0, -2, 1f));
        times.addView(total, new LayoutParams(0, -2, 1f));
        addView(times);

        // ---- controls: prev / play / next · volume · output
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(button(ctx, Icon.PREV, 54, false, () -> act.music("previous")));
        play = button(ctx, Icon.PLAY, 66, true, () -> {
            st.playing = !st.playing; st.positionMs = st.position(); st.at = System.currentTimeMillis();   // instant feedback
            render();
            act.music("toggle");
        });
        LayoutParams plp = new LayoutParams(66, 66);
        plp.setMargins(10, 0, 10, 0);
        row.addView(play, plp);
        row.addView(button(ctx, Icon.NEXT, 54, false, () -> act.music("next")));
        row.addView(new View(ctx), new LayoutParams(0, 1, 1f));
        row.addView(button(ctx, Icon.VOL_DOWN, 46, false, () -> act.music("quieter")));
        volume = tv(ctx, 13, Clay.MUTED, regular);
        volume.setGravity(Gravity.CENTER);
        row.addView(volume, new LayoutParams(44, -2));
        row.addView(button(ctx, Icon.VOL_UP, 46, false, () -> act.music("louder")));

        LinearLayout seg = new LinearLayout(ctx);
        seg.setBackground(Clay.pill(Clay.WINDOW, Clay.LINE));
        seg.setPadding(3, 3, 3, 3);
        outPc = segment(ctx, "PC", medium, () -> act.music("output_pc"));
        outEcho = segment(ctx, "Echo", medium, () -> act.music("output_echo"));
        seg.addView(outPc);
        seg.addView(outEcho);
        LayoutParams sp = new LayoutParams(-2, -2);
        sp.leftMargin = 14;
        row.addView(seg, sp);
        LayoutParams rp = new LayoutParams(-1, -2);
        rp.topMargin = 8;
        addView(row, rp);
        render();
    }

    private static TextView tv(Context c, float sp, int color, Typeface tf) {
        TextView t = new TextView(c);
        t.setTextSize(sp); t.setTextColor(color); t.setTypeface(tf);
        return t;
    }

    private Icon button(Context c, int kind, int size, boolean primary, Runnable r) {
        Icon i = new Icon(c, kind, primary);
        i.setLayoutParams(new LayoutParams(size, size));
        i.setBackground(primary ? Clay.pressable(Clay.ACCENT, Clay.ACCENT_DEEP, 999) : Clay.pressable(0x00000000, Clay.SELECTION, 999));
        i.setOnClickListener(v -> r.run());
        return i;
    }

    private TextView segment(Context c, String label, Typeface tf, Runnable r) {
        TextView t = tv(c, 14, Clay.MUTED, tf);
        t.setText(label);
        t.setGravity(Gravity.CENTER);
        t.setPadding(18, 8, 18, 9);
        t.setOnClickListener(v -> r.run());
        return t;
    }

    void setClock(String time, String date) { clock.setText(time); clockDate.setText(date); }

    void setCover(Bitmap b) {
        cover.setImageBitmap(b);
        coverEmpty.setVisibility(b == null ? VISIBLE : GONE);
    }

    void update(Music.State s, int echoVolume) {
        st = s;
        volume.setText("echo".equals(s.output) ? echoVolume + "%" : s.pcVolume >= 0 ? s.pcVolume + "%" : "");
        render();
    }

    /** Also called every second for the progress bar. */
    void render() {
        Music.State s = st;
        if (!s.ok) {
            source.setText("PC");
            title.setText(de ? "PC nicht erreichbar" : "PC not reachable");
            artist.setText(s.error.isEmpty() ? "" : s.error);
            album.setText("");
        } else if (s.title.isEmpty()) {
            source.setText("PC");
            title.setText(de ? "Gerade läuft nichts" : "Nothing playing");
            artist.setText(de ? "Tippe ▶ um Spotify zu starten" : "Tap ▶ to start Spotify");
            album.setText("");
        } else {
            String where = "echo".equals(s.output) ? (de ? "AUF DEM ECHO" : "ON THE ECHO") : (de ? "AM PC" : "ON THE PC");
            source.setText((s.app.isEmpty() ? "" : s.app.toUpperCase(Locale.ROOT) + "  ·  ") + where);
            title.setText(s.title);
            artist.setText(s.artist);
            album.setText(s.album);
        }
        play.setKind(s.playing ? Icon.PAUSE : Icon.PLAY);
        long pos = s.position(), dur = s.durationMs;
        progress.set(dur > 0 ? pos / (float) dur : 0f);
        elapsed.setText(dur > 0 ? time(pos) : "");
        total.setText(dur > 0 ? time(dur) : "");
        boolean echo = "echo".equals(s.output);
        outPc.setBackground(echo ? null : Clay.pill(Clay.SELECTION, 0));
        outPc.setTextColor(echo ? Clay.MUTED : Clay.TEXT);
        outEcho.setBackground(echo ? Clay.pill(Clay.SELECTION, 0) : null);
        outEcho.setTextColor(echo ? Clay.TEXT : Clay.MUTED);
    }

    private static String time(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ------------------------------------------------------------------ drawing

    private static final class Progress extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float f;
        Progress(Context c) { super(c); }
        void set(float v) { float n = Math.max(0, Math.min(1, v)); if (Math.abs(n - f) > 0.0005f) { f = n; invalidate(); } }
        @Override protected void onDraw(Canvas c) {
            float h = 4, y = getHeight() / 2f, w = getWidth();
            p.setColor(Clay.LINE);
            c.drawRoundRect(new RectF(0, y - h / 2, w, y + h / 2), h, h, p);
            p.setColor(Clay.ACCENT);
            c.drawRoundRect(new RectF(0, y - h / 2, Math.max(h, w * f), y + h / 2), h, h, p);
            c.drawCircle(Math.max(5, w * f), y, 6, p);
        }
    }

    static final class Icon extends View {
        static final int PLAY = 0, PAUSE = 1, PREV = 2, NEXT = 3, VOL_DOWN = 4, VOL_UP = 5;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int kind;

        Icon(Context c, int kind, boolean primary) {
            super(c);
            this.kind = kind;
            p.setColor(primary ? Clay.VIEW : Clay.TEXT);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(3);
        }

        void setKind(int k) { if (k != kind) { kind = k; invalidate(); } }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2, s = Math.min(w, h) * 0.2f;
            path.reset();
            p.setStyle(Paint.Style.FILL);
            switch (kind) {
                case PLAY:
                    path.moveTo(cx - s * 0.75f, cy - s); path.lineTo(cx + s * 1.05f, cy); path.lineTo(cx - s * 0.75f, cy + s); path.close();
                    c.drawPath(path, p); break;
                case PAUSE:
                    c.drawRoundRect(new RectF(cx - s * 0.8f, cy - s, cx - s * 0.25f, cy + s), 2, 2, p);
                    c.drawRoundRect(new RectF(cx + s * 0.25f, cy - s, cx + s * 0.8f, cy + s), 2, 2, p); break;
                case PREV: case NEXT: {
                    float d = kind == NEXT ? 1 : -1;
                    path.moveTo(cx - d * s * 0.8f, cy - s * 0.85f); path.lineTo(cx + d * s * 0.55f, cy); path.lineTo(cx - d * s * 0.8f, cy + s * 0.85f); path.close();
                    c.drawPath(path, p);
                    float bx = cx + d * s * 0.7f;
                    c.drawRoundRect(new RectF(bx - s * 0.13f, cy - s * 0.85f, bx + s * 0.13f, cy + s * 0.85f), 2, 2, p); break;
                }
                case VOL_DOWN: case VOL_UP: {
                    float x0 = cx - s * 1.0f;
                    path.moveTo(x0, cy - s * 0.35f); path.lineTo(x0 + s * 0.4f, cy - s * 0.35f); path.lineTo(x0 + s * 0.95f, cy - s * 0.85f);
                    path.lineTo(x0 + s * 0.95f, cy + s * 0.85f); path.lineTo(x0 + s * 0.4f, cy + s * 0.35f); path.lineTo(x0, cy + s * 0.35f); path.close();
                    c.drawPath(path, p);
                    float mx = cx + s * 0.75f;
                    c.drawLine(mx - s * 0.4f, cy, mx + s * 0.4f, cy, p);
                    if (kind == VOL_UP) c.drawLine(mx, cy - s * 0.4f, mx, cy + s * 0.4f, p);
                    break;
                }
            }
        }
    }
}
