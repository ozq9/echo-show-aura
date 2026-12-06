package dev.aura.echo;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity implements Tools.Host, AudioEngine.Listener, Music.Listener {
    private static final long CONVO_RESET_MS = 5 * 60 * 1000;
    private static final long CARD_LINGER_MS = 60 * 1000;
    private static final long CAPTION_LINGER_MS = 15 * 1000;
    /** Questions that can only be answered with fresh data: the first model call must use a tool. */
    private static final java.util.regex.Pattern NEEDS_LOOKUP = java.util.regex.Pattern.compile(
            "(?iu)\\b(news|nachrichten|neues|neuigkeiten|schlagzeilen|gestern|heute|aktuell\\w*|gerade|neueste\\w*|letzte[nrs]?|wetter|regen\\w*|schnee|temperatur\\w*|ergebnis\\w*|tabelle|bundesliga|champions|liga|kurs|preis\\w*|kostet|aktie\\w*|bitcoin|börse|wahl\\w*|öffnungszeit\\w*|geöffnet|spiel\\w*|timer|wecker|alarm|weck\\w*|erinner\\w*|stoppuhr|countdown|abspielen|zeig\\w*|show\\w*|spotify|musik|song|lied|playlist|pausier\\w*|nächste[nrs]?|überspring\\w*|öffne\\w*|starte?|mach\\w* .{0,20}(auf|an|zu)|pc|computer|rechner|sperr\\w*|play|pause|skip|open|launch|latest|today|yesterday|current\\w*|weather|score\\w*|price\\w*|stock\\w*|election\\w*)\\b");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Config cfg;
    private Speaker speaker;
    private AudioEngine engine;
    private Tools tools;
    private Music music;
    private PlayerView player;
    private long lastPlayingAt, playerOpenedAt;

    // PC notifications, mute, Echo monitor
    private static final long NOTE_LIFETIME_MS = 10 * 60 * 1000;
    private PcFeed feed;
    private final List<PcFeed.Note> notes = new ArrayList<>();
    private LinearLayout notifView;
    private boolean muted;
    private MicView muteBtn;
    private TextView monitorChip;
    private ImageView monitorImg;
    private MonitorStream mstream;
    private boolean monitorOn, monitorAuto, monitorDismissed;
    private int emptyPolls;

    // views
    private OrbView orb;
    private View ambient, caption;
    private LinearLayout card;
    private TextView clock, date, weatherLine, timerPill, queryView, answerView, hintView;
    private Typeface light, regular, medium;

    private int state = OrbView.IDLE;
    private AtomicBoolean cancelTurn = new AtomicBoolean();
    private final List<JSONObject> history = new ArrayList<>();
    private long lastTurnAt;
    private String wakeStatus = "";
    private volatile String lastSpoken = "";   // context for the next transcription

    // timer / alarm
    private static final class Timer { long at; String label = ""; boolean clock; }   // clock: an alarm-clock time, not a countdown
    private final List<Timer> timers = new ArrayList<>();
    private String ringLabel = "";
    private int savedAlarmVol = -1;
    private boolean alarmRinging; private ToneGenerator tone;

    private final Runnable backToAmbient = this::showAmbient;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cfg = Config.load(this);
        speaker = new Speaker(this, cfg, speaking -> {});
        tools = new Tools(this, cfg, this);
        buildUi();
        music = new Music(this, cfg, this);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        muted = getSharedPreferences("aura", MODE_PRIVATE).getBoolean("muted", false);
        loadTimers();
        startEngine();
        if (muted) { engine.pause(); updateMuteUi(); }
        if (cfg.error != null) showError(cfg.error);
        feed = new PcFeed(cfg, new PcFeed.Listener() {
            @Override public void onNotes(List<PcFeed.Note> fresh) { ui.post(() -> addNotes(fresh)); }
            @Override public void onScreen(boolean available, boolean occupied) { ui.post(() -> onMonitorStatus(available, occupied)); }
            @Override public void onPcLost() { ui.post(() -> { if (monitorOn) exitMonitor(false); }); }
        });
        feed.start();
        tick();
        refreshWeather();
    }

    private void startEngine() {
        if (engine != null) engine.shutdown();
        engine = new AudioEngine(new File(getExternalFilesDir(null), cfg.wakeModel), getExternalFilesDir(null), cfg.wakeWords, cfg.silenceSec,
                cfg.audioEffects, cfg.liveTranscript, this);
    }

    // ================================================================= UI

    private void buildUi() {
        light = Typeface.create("sans-serif-light", Typeface.NORMAL);
        regular = Typeface.create("sans-serif", Typeface.NORMAL);
        medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Clay.VIEW);
        // optional wallpaper: <files dir>/wallpaper.jpg (adb push it; same picture as the Linux desktop)
        File wpFile = new File(getExternalFilesDir(null), "wallpaper.jpg");
        if (wpFile.exists()) {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(wpFile.getAbsolutePath());
            if (bmp != null) {
                android.widget.ImageView bg = new android.widget.ImageView(this);
                bg.setImageBitmap(bmp);
                bg.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                root.addView(bg, new FrameLayout.LayoutParams(-1, -1));
            }
        }

        // ---- right: orb + status chip
        FrameLayout right = new FrameLayout(this);
        root.addView(right, new FrameLayout.LayoutParams(330, -1, Gravity.END));
        orb = new OrbView(this);
        right.addView(orb, new FrameLayout.LayoutParams(-1, -1));
        hintView = text(14, Clay.MUTED, regular);
        hintView.setBackground(Clay.pill(Clay.WINDOW, Clay.LINE));
        hintView.setPadding(18, 7, 20, 8);
        hintView.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hp.bottomMargin = 34;
        right.addView(hintView, hp);

        // ---- left region
        FrameLayout left = new FrameLayout(this);
        root.addView(left, new FrameLayout.LayoutParams(630, -1, Gravity.START));

        // ambient: clock, date, weather chip
        LinearLayout amb = new LinearLayout(this);
        amb.setOrientation(LinearLayout.VERTICAL);
        amb.setGravity(Gravity.CENTER_VERTICAL);
        amb.setPadding(56, 0, 0, 16);
        clock = text(104, Clay.TEXT, light);
        clock.setIncludeFontPadding(false);
        clock.setLetterSpacing(-0.03f);
        amb.addView(clock);
        date = text(20, Clay.MUTED, regular);
        date.setPadding(4, 6, 0, 0);
        amb.addView(date);
        weatherLine = text(16, Clay.TEXT, regular);
        weatherLine.setBackground(Clay.pill(Clay.WINDOW, Clay.LINE));
        weatherLine.setPadding(18, 8, 20, 9);
        weatherLine.setVisibility(View.GONE);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-2, -2);
        wp.topMargin = 24;
        amb.addView(weatherLine, wp);
        ambient = amb;
        left.addView(amb, new FrameLayout.LayoutParams(-1, -1));

        // caption: what you said (chip) + answer
        LinearLayout cap = new LinearLayout(this);
        cap.setOrientation(LinearLayout.VERTICAL);
        cap.setGravity(Gravity.CENTER_VERTICAL);
        cap.setPadding(56, 36, 24, 36);
        queryView = text(15, Clay.MUTED, regular);
        queryView.setMaxLines(2); queryView.setEllipsize(TextUtils.TruncateAt.END);
        queryView.setBackground(Clay.box(Clay.RAISED, Clay.R_WINDOW, 0));
        queryView.setPadding(16, 9, 16, 10);
        cap.addView(queryView, new LinearLayout.LayoutParams(-2, -2));
        answerView = text(26, Clay.TEXT, light);
        answerView.setMaxLines(7); answerView.setEllipsize(TextUtils.TruncateAt.END);
        answerView.setLineSpacing(5, 1f);
        answerView.setPadding(2, 16, 0, 0);
        cap.addView(answerView);
        caption = cap;
        cap.setAlpha(0f); cap.setVisibility(View.GONE);
        left.addView(cap, new FrameLayout.LayoutParams(-1, -1));

        // card
        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(30, 24, 30, 24);
        card.setBackground(Clay.box(Clay.WINDOW, Clay.R_WINDOW, Clay.LINE));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL);
        cp.setMargins(28, 28, 4, 28);
        card.setAlpha(0f); card.setVisibility(View.GONE);
        left.addView(card, cp);

        // music player (what plays on the PC)
        player = new PlayerView(this, de(), action -> new Thread(() -> {
            String r = music.command(action);
            if (r.startsWith("error")) ui.post(() -> showError(r.substring(7)));
        }, "aura-music-cmd").start());
        player.setAlpha(0f); player.setVisibility(View.GONE);
        left.addView(player, new FrameLayout.LayoutParams(-1, -1));

        // PC notifications (Windows only; shown first while there are unread ones)
        notifView = new LinearLayout(this);
        notifView.setOrientation(LinearLayout.VERTICAL);
        notifView.setPadding(40, 66, 20, 24);
        notifView.setAlpha(0f); notifView.setVisibility(View.GONE);
        notifView.setOnClickListener(v -> dismissNotes());
        left.addView(notifView, new FrameLayout.LayoutParams(-1, -1));

        // Echo monitor: the PC's second monitor, full screen (shown by aura "Bildschirm" or when a window is dragged onto it)
        monitorImg = new ImageView(this);
        monitorImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        monitorImg.setBackgroundColor(0xFF000000);
        monitorImg.setVisibility(View.GONE);
        root.addView(monitorImg, new FrameLayout.LayoutParams(-1, -1));
        monitorChip = text(14, Clay.TEXT, regular);
        monitorChip.setBackground(Clay.pill(Clay.WINDOW, Clay.LINE));
        monitorChip.setPadding(18, 7, 20, 8);
        monitorChip.setVisibility(View.GONE);
        FrameLayout.LayoutParams mcp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        mcp.bottomMargin = 24;
        root.addView(monitorChip, mcp);

        // mute button (top-left): tap to mute / unmute the microphone
        muteBtn = new MicView(this);
        muteBtn.setOnClickListener(v -> setMuted(!muted));
        FrameLayout.LayoutParams mbp = new FrameLayout.LayoutParams(MicView.SIZE, MicView.SIZE, Gravity.TOP | Gravity.END);
        mbp.setMargins(0, 322, (330 - MicView.SIZE) / 2, 0);   // centred under the orb
        root.addView(muteBtn, mbp);
        updateMuteUi();

        // timer pill (top-right)
        timerPill = text(16, Clay.TEXT, medium);
        timerPill.setBackground(Clay.pill(Clay.SELECTION, Clay.ACCENT));
        timerPill.setPadding(20, 7, 22, 8);
        timerPill.setVisibility(View.GONE);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        tp.setMargins(0, 22, 26, 0);
        root.addView(timerPill, tp);

        // Only the orb starts listening; a tap anywhere else just stops an alarm / cancels a running turn.
        root.setOnClickListener(v -> { if (alarmRinging || state != OrbView.IDLE) onTap(); });
        orb.setOnTouchListener(new View.OnTouchListener() {
            private boolean downOnOrb;
            private boolean onOrb(View v, android.view.MotionEvent e) {
                float r = Math.min(v.getWidth(), v.getHeight()) * 0.2f * 1.7f;   // orb radius + finger margin
                float dx = e.getX() - v.getWidth() / 2f, dy = e.getY() - v.getHeight() / 2f;
                return dx * dx + dy * dy <= r * r;
            }
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN: downOnOrb = onOrb(v, e); return downOnOrb;
                    case android.view.MotionEvent.ACTION_UP: if (downOnOrb && onOrb(v, e)) onTap(); downOnOrb = false; return true;
                    case android.view.MotionEvent.ACTION_CANCEL: downOnOrb = false; return true;
                    default: return downOnOrb;
                }
            }
        });
        root.setOnLongClickListener(v -> { showMenu(); return true; });
        card.setOnClickListener(v -> { if (state == OrbView.IDLE) showAmbient(); else onTap(); });
        setContentView(root);
        immersive();
        setState(OrbView.IDLE);
    }

    private TextView text(float sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setTextSize(sp); t.setTextColor(color); t.setTypeface(tf);
        return t;
    }

    /** Status chip under the orb; a clay dot marks "active" states. */
    private void setHint(String s, boolean dot) {
        hintView.setVisibility(s.isEmpty() ? View.INVISIBLE : View.VISIBLE);   // empty = no chip at all
        if (!dot) hintView.setText(s);
        else {
            android.text.SpannableString sp = new android.text.SpannableString("●  " + s);
            sp.setSpan(new android.text.style.ForegroundColorSpan(Clay.ACCENT), 0, 1, 0);
            sp.setSpan(new android.text.style.RelativeSizeSpan(0.8f), 0, 1, 0);
            hintView.setText(sp);
        }
        if (monitorChip != null) {   // the orb is hidden behind the monitor picture: show the assistant's state in a chip
            monitorChip.setText(hintView.getText());
            monitorChip.setVisibility(monitorOn && monitorImg.getVisibility() == View.VISIBLE && state != OrbView.IDLE ? View.VISIBLE : View.GONE);
        }
    }

    /** "⏱ 4:59  Nudeln" with a clay dot in front. */
    private void setPill(String s) {
        android.text.SpannableString sp = new android.text.SpannableString("●  " + s);
        sp.setSpan(new android.text.style.ForegroundColorSpan(Clay.ACCENT), 0, 1, 0);
        timerPill.setText(sp);
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }
    @Override public void onBackPressed() { showAmbient(); }

    /** Exactly one of ambient / caption / card is visible on the left. */
    private void showOnly(View v) {
        // while the Echo monitor is on, the resting screens (clock / player) give way to the PC picture
        boolean mon = monitorOn && (v == ambient || v == player);
        setMonitorVisible(mon);
        if (music != null) music.setActive(v == player && !mon);
        for (View x : new View[]{ambient, caption, card, player, notifView}) {
            if (x == v && !mon) {
                if (x.getVisibility() != View.VISIBLE) { x.setAlpha(0f); x.setTranslationY(12); x.setVisibility(View.VISIBLE); }
                x.animate().alpha(1f).translationY(0).setDuration(260).start();
            } else if (x.getVisibility() == View.VISIBLE) {
                x.animate().alpha(0f).setDuration(180).withEndAction(() -> x.setVisibility(View.GONE)).start();
            }
        }
    }

    private void showAmbient() { ui.removeCallbacks(backToAmbient); showOnly(home()); }

    /** The resting screen: the music player while music is (or was just) on, else the clock. */
    private View home() {
        Music.State s = music == null ? null : music.state();
        long now = System.currentTimeMillis();
        if (s != null && s.ok && (s.playing || "echo".equals(s.output))) return player;
        if (now - playerOpenedAt < 2 * 60 * 1000 || (s != null && s.hasTrack() && now - lastPlayingAt < 5 * 60 * 1000)) return player;
        return ambient;
    }

    private void showPlayerNow() { ui.removeCallbacks(backToAmbient); playerOpenedAt = System.currentTimeMillis(); showOnly(player); }

    // ================================================================= music (Music.Listener)

    @Override public void onMusic(Music.State s) {
        ui.post(() -> {
            if (player == null) return;
            boolean started = s.playing && System.currentTimeMillis() - lastPlayingAt > 3000;
            if (s.playing) lastPlayingAt = System.currentTimeMillis();
            player.update(s, music.echoVolume());
            // music started (or stopped long ago): swap clock <-> player, but never over an answer or a card
            boolean resting = state == OrbView.IDLE && (ambient.getVisibility() == View.VISIBLE || player.getVisibility() == View.VISIBLE)
                    && card.getVisibility() != View.VISIBLE && caption.getVisibility() != View.VISIBLE;
            if (resting && (started || home() != (player.getVisibility() == View.VISIBLE ? player : ambient))) showOnly(home());
        });
    }

    @Override public void onCover(android.graphics.Bitmap b) { ui.post(() -> { if (player != null) player.setCover(b); }); }

    @Override public Music music() { return music; }
    @Override public void showPlayer() { ui.post(this::showPlayerNow); }

    private void showCaption() {
        ui.removeCallbacks(backToAmbient);
        if (card.getVisibility() != View.VISIBLE) showOnly(caption);
    }

    private void tick() {
        try { tickBody(); }
        catch (Throwable t) { Log.e("Aura", "tick", t); }   // one failure must never stop the clock, timers and alarms
        ui.postDelayed(this::tick, 1000 - (System.currentTimeMillis() % 1000));
    }

    private void tickBody() {
        Date now = new Date();
        boolean h24 = DateFormat.is24HourFormat(this);
        Locale loc = cfg.lang.equals("de") ? Locale.GERMAN : Locale.getDefault();
        clock.setText(new SimpleDateFormat(h24 ? "HH:mm" : "h:mm", loc).format(now));
        date.setText(new SimpleDateFormat("EEEE, d. MMMM", loc).format(now));
        player.setClock(clock.getText().toString(), date.getText().toString());
        updateTimers();
        if (player.getVisibility() == View.VISIBLE) player.render();
        if (state == OrbView.IDLE && lastTurnAt > 0 && System.currentTimeMillis() - lastTurnAt > CONVO_RESET_MS) {
            synchronized (history) { history.clear(); }
            lastTurnAt = 0; lastSpoken = "";
        }
    }

    private void refreshWeather() {
        new Thread(() -> {
            final String w = tools.ambientWeather();
            ui.post(() -> {
                if (w != null) { weatherLine.setText(w); weatherLine.setVisibility(View.VISIBLE); }
                else weatherLine.setVisibility(View.GONE);
            });
        }, "aura-wx").start();
        ui.postDelayed(this::refreshWeather, 30 * 60 * 1000);
    }

    private boolean de() { return cfg.lang.equals("de"); }

    private void setState(int s) {
        state = s;
        orb.setState(s);
        orb.animate().scaleX(s == OrbView.IDLE ? 0.78f : 1f).scaleY(s == OrbView.IDLE ? 0.78f : 1f)
                .alpha(s == OrbView.IDLE ? 0.75f : 1f).setDuration(350).start();
        switch (s) {
            case OrbView.LISTENING: setHint(de() ? "Ich höre zu" : "Listening", true); break;
            case OrbView.THINKING:  setHint(de() ? "Denke nach" : "Thinking", true); break;
            case OrbView.SPEAKING:  setHint(de() ? "Tippen zum Stoppen" : "Tap to stop", false); break;
            default:
                if (alarmRinging) setHint(de() ? "Tippen, um den Alarm zu stoppen" : "Tap to stop alarm", true);
                else if (muted) setHint("", false);
                else if ("ready".equals(wakeStatus)) setHint("", false);
                else setHint(de() ? "Tippen zum Sprechen" : "Tap to talk", false);
        }
        if (s != OrbView.LISTENING) orb.setLevel(0);
        if (music != null) music.duck(s == OrbView.LISTENING || s == OrbView.THINKING || s == OrbView.SPEAKING);
        if (engine != null) {
            if (muted) engine.pause();   // muted: the microphone stays deaf until the mute button is tapped
            else if (s == OrbView.IDLE || s == OrbView.ERROR) engine.listenForWake();
            else if (s == OrbView.THINKING || s == OrbView.SPEAKING) engine.pause();
        }
        if (s == OrbView.IDLE) {
            flushNotes();
            ui.removeCallbacks(backToAmbient);
            ui.postDelayed(backToAmbient, card.getVisibility() == View.VISIBLE ? CARD_LINGER_MS : CAPTION_LINGER_MS);
        }
    }

    private void showError(String msg) {
        Log.e("Aura", msg);
        resetCaptionStyle();
        queryView.setVisibility(View.GONE);
        answerView.setText(msg);
        showOnly(caption);
        setState(OrbView.ERROR);
        ui.postDelayed(() -> { if (state == OrbView.ERROR) setState(OrbView.IDLE); }, 5000);
    }

    // ================================================================= cards (Tools.Host)

    @Override public void showCard(Tools.Card c) { ui.post(() -> renderCard(c)); }

    private void renderCard(Tools.Card c) {
        card.removeAllViews();

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(24, Clay.TEXT, regular);
        title.setText(c.title); title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(title);
        if (!c.subtitle.isEmpty()) {
            TextView sub = text(15, Clay.MUTED, regular);
            sub.setText(c.subtitle); sub.setMaxLines(1); sub.setEllipsize(TextUtils.TruncateAt.END);
            titles.addView(sub);
        }
        head.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));
        if (!c.big.isEmpty()) {
            TextView big = text(c.big.length() <= 5 ? 58 : 38, Clay.ACCENT, light);
            big.setText((c.icon.isEmpty() ? "" : c.icon + " ") + c.big);
            big.setIncludeFontPadding(false);
            head.addView(big);
        }
        if (!c.imageUrl.isEmpty()) {
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Clay.R_WINDOW); }
            });
            img.setClipToOutline(true);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(118, 118);
            ip.leftMargin = 18;
            head.addView(img, ip);
            loadImage(c.imageUrl, img);
        }
        card.addView(head);

        if (!c.body.isEmpty()) {
            TextView body = text(17, Clay.MUTED, regular);
            body.setText(c.body);
            body.setLineSpacing(4, 1f);
            body.setMaxLines(c.rows.isEmpty() ? 8 : 3);
            body.setEllipsize(TextUtils.TruncateAt.END);
            body.setPadding(0, 18, 0, 0);
            card.addView(body);
        }

        if (!c.rows.isEmpty()) {
            View space = new View(this);
            card.addView(space, new LinearLayout.LayoutParams(-1, 14));
            int max = c.body.isEmpty() ? 7 : 4;
            for (int i = 0; i < c.rows.size() && i < max; i++) {
                String[] r = c.rows.get(i);
                if (i > 0) {
                    View div = new View(this);
                    div.setBackgroundColor(Clay.LINE);
                    card.addView(div, new LinearLayout.LayoutParams(-1, 1));
                }
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, 9, 0, 9);
                TextView l = text(17, Clay.TEXT, regular);
                l.setText(r[0]); l.setMaxLines(1); l.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));
                if (!r[1].isEmpty()) {
                    TextView rt = text(16, Clay.MUTED, regular);
                    rt.setText(r[1]); rt.setMaxLines(1); rt.setPadding(16, 0, 0, 0);
                    row.addView(rt);
                }
                card.addView(row);
            }
        }
        ui.removeCallbacks(backToAmbient);
        showOnly(card);
    }

    private void loadImage(String url, ImageView into) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(8000);
                c.setRequestProperty("User-Agent", "Aura/1.0 (Echo Show)");
                byte[] data;
                try (InputStream in = c.getInputStream()) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] b = new byte[8192]; int n;
                    while ((n = in.read(b)) > 0 && bo.size() < 4_000_000) bo.write(b, 0, n);
                    data = bo.toByteArray();
                }
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= 240 && o.outHeight / (o.inSampleSize * 2) >= 240) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                final Bitmap bm = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                if (bm != null) ui.post(() -> into.setImageBitmap(bm));
            } catch (Exception e) { Log.w("Aura", "image: " + e.getMessage()); }
        }, "aura-img").start();
    }

    @Override public void setTimer(long seconds, String label) { addTimer(System.currentTimeMillis() + seconds * 1000, label, false); }
    @Override public void setAlarm(long atMillis, String label) { addTimer(atMillis, label, true); }
    @Override public void cancelTimer() { ui.post(() -> { timers.clear(); saveTimers(); updateTimers(); stopAlarm(); }); }
    @Override public String timersSummary() {
        final String[] out = {""};
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> {
            StringBuilder sb = new StringBuilder();
            long now = System.currentTimeMillis();
            for (Timer t : timers) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(t.clock ? "alarm at " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t.at))
                        : "timer " + Math.max(0, (t.at - now + 999) / 1000) + " s left");
                if (!t.label.isEmpty()) sb.append(" (").append(t.label).append(")");
            }
            out[0] = sb.length() == 0 ? "no timers or alarms are set" : sb.toString();
            done.countDown();
        });
        try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return out[0].isEmpty() ? "unknown" : out[0];
    }
    @Override public void setVolume(int v) {
        ui.post(() -> {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(Math.max(0, Math.min(10, v)) / 10f * max), AudioManager.FLAG_SHOW_UI);
        });
    }
    @Override public void status(String text) { ui.post(() -> { if (state == OrbView.THINKING || state == OrbView.SPEAKING) setHint(text, true); }); }

    // ================================================================= audio engine callbacks

    @Override public void onWake() {
        ui.post(() -> {
            if (muted) return;
            if (state != OrbView.IDLE && state != OrbView.ERROR) return;
            if (alarmRinging) stopAlarm();
            speaker.stop();
            if (cfg.wakeChime) chime();
            cancelTurn = new AtomicBoolean();
            setState(OrbView.LISTENING);
        });
    }

    @Override public void onLevel(float level) { orb.setLevel(level); }

    @Override public void onWakeStatus(String s) {
        Log.i("Aura", "wake status: " + s);
        ui.post(() -> { wakeStatus = s; if (state == OrbView.IDLE) setState(OrbView.IDLE); });
    }

    /** Live offline transcript while the user is still talking. */
    @Override public void onPartial(String text) {
        ui.post(() -> {
            if (state != OrbView.LISTENING || text.isEmpty()) return;
            String shown = stripWake(text);
            if (shown.isEmpty()) return;
            // live transcript is not shown any more (see answer()): only the orb reacts
        });
    }

    @Override public void onCommand(byte[] wav, String offline) {
        final AtomicBoolean cancel = cancelTurn;
        if (wav == null) { ui.post(() -> { if (state == OrbView.LISTENING) { resetCaptionStyle(); setState(OrbView.IDLE); } }); return; }
        ui.post(() -> setState(OrbView.THINKING));
        final String context = lastSpoken;
        new Thread(() -> {
            String heard;
            long t0 = System.currentTimeMillis();
            try { heard = Brain.transcribe(cfg, wav, context); }
            catch (Exception e) {
                // network STT failed: fall back to the offline transcript if we have a usable one
                if (offline != null && offline.trim().split("\\s+").length >= 2) {
                    Log.w("Aura", "STT failed (" + e.getMessage() + "), using offline: " + offline);
                    heard = offline;
                } else { fail(cancel, (de() ? "Verstehe dich gerade nicht: " : "Couldn't hear: ") + e.getMessage()); return; }
            }
            if (cancel.get()) return;
            Log.i("Aura", "heard: " + heard + "  (offline: " + offline + ", " + (System.currentTimeMillis() - t0) + " ms, " + wav.length / 32 + " ms audio)");
            heard = stripWake(heard);
            if (heard.isEmpty()) { ui.post(() -> { resetCaptionStyle(); setState(OrbView.IDLE); }); return; }
            String low = heard.toLowerCase(Locale.ROOT).replaceAll("[^a-zäöüß ]", "").trim();
            // local commands: no model round trip
            if (low.matches("(mikro(fon)? )?(stumm( ?schalten)?|mute|stummschaltung|mikro(fon)? aus|sei stumm)( bitte)?")) {
                ui.post(() -> { resetCaptionStyle(); setMuted(true); }); return;
            }
            if (low.matches("(zurück )?(zum |zur |ins |in das |go to |back to )?(haupt ?men(ü|ue|u)|main ?menu|startbildschirm|home ?screen|startseite)( bitte)?")) {
                ui.post(() -> { resetCaptionStyle(); setState(OrbView.IDLE); exitMonitor(true); }); return;
            }
            if (low.matches("(zeig |zeige |öffne |starte? |show |open )?(den |meinen |the |my )?(pc ?)?(bildschirm|monitor|screen)( an| auf| bitte)*")) {
                ui.post(() -> { resetCaptionStyle(); setState(OrbView.IDLE); enterMonitor(false); }); return;
            }
            if (low.matches("(alle )?(benachrichtigungen|meldungen|notifications)( weg| löschen| schließen| ausblenden| schliessen| clear| dismiss)|(lösche|schließe|clear|dismiss) (alle )?(benachrichtigungen|meldungen|notifications)")) {
                ui.post(() -> { resetCaptionStyle(); setState(OrbView.IDLE); if (notes.isEmpty()) showAmbient(); else dismissNotes(); }); return;
            }
            if (low.matches("stopp?|halt|abbruch|abbrechen|brich ab|vergiss es|never ?mind|cancel|ruhe|sei still|danke|thanks|thank you")) {
                ui.post(() -> { stopAlarm(); cancelAll(); }); return;
            }
            answer(heard, cancel);
        }, "aura-turn").start();
    }

    private void resetCaptionStyle() {
        queryView.setVisibility(View.VISIBLE);
        answerView.setTextColor(Clay.TEXT);
    }

    private String stripWake(String t) {
        String s = t.trim();
        for (String w : cfg.wakeWords) {
            String re = "(?iu)^\\s*(hey|hallo|hi|ok|okay)?[\\s,]*" + java.util.regex.Pattern.quote(w.replaceFirst("^(hey|hallo) ", "")) + "[\\s,.!?:;-]*";
            s = s.replaceFirst(re, "");
        }
        // German fillers and the usual mishearings of the wake word at the very start ("Ora, …", "Laura, …")
        s = s.replaceFirst("(?iu)^\\s*((äh|ähm|öhm|hm+)[\\s,.]+)+", "");
        if ("aura".equalsIgnoreCase(cfg.name))
            s = s.replaceFirst("(?iu)^\\s*(hey |hallo )?(aura|ora|laura|aurora|aua|oura)[\\s,.!?:;-]+(?=\\S)", "");
        if (!s.isEmpty()) s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return s.trim();
    }

    private void chime() {
        try {
            ToneGenerator t = new ToneGenerator(AudioManager.STREAM_MUSIC, 35);
            t.startTone(ToneGenerator.TONE_PROP_BEEP, 90);
            ui.postDelayed(t::release, 400);
        } catch (Exception ignored) {}
    }

    // ================================================================= conversation

    private void onTap() {
        if (alarmRinging) { stopAlarm(); return; }
        switch (state) {
            case OrbView.LISTENING: engine.endCommand(); break;
            case OrbView.THINKING: case OrbView.SPEAKING: cancelAll(); break;
            default:
                if (muted) return;   // tap the microphone icon to listen again
                listen();
        }
    }

    private void cancelAll() {
        cancelTurn.set(true);
        speaker.stop();
        setState(OrbView.IDLE);
    }

    private void listen() {
        if (muted) return;   // also covers the automatic follow-up listening after a question
        if (cfg.error != null) { reloadConfig(); if (cfg.error != null) { showError(cfg.error); return; } }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showError(de() ? "Mikrofon-Berechtigung fehlt" : "Microphone permission missing"); return;
        }
        speaker.stop();
        cancelTurn = new AtomicBoolean();
        setState(OrbView.LISTENING);
        engine.startCommand();
    }

    /** Debug/automation: adb shell am start -n dev.aura.echo/.MainActivity --es ask "question" */
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.getStringExtra("inject") != null && engine != null) {   // debug: --es inject /sdcard/x.wav --ef scale 0.01
            try {
                File src = new File(i.getStringExtra("inject"));
                if (!src.getCanonicalPath().startsWith(getExternalFilesDir(null).getCanonicalPath())) return;   // only our own files
                byte[] b = new byte[(int) src.length()];
                try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(src))) { in.readFully(b); }
                short[] pcm = new short[(b.length - 44) / 2];
                for (int k = 0; k < pcm.length; k++) pcm[k] = (short) ((b[44 + k * 2] & 0xff) | (b[45 + k * 2] << 8));
                engine.inject(pcm, i.getFloatExtra("scale", 0.01f));
            } catch (Exception e) { Log.e("Aura", "inject", e); }
            return;
        }
        final String q = i.getStringExtra("ask");
        if (q == null || q.isEmpty()) return;
        speaker.stop();
        final AtomicBoolean cancel = new AtomicBoolean();
        cancelTurn = cancel;
        setState(OrbView.THINKING);
        new Thread(() -> answer(q, cancel), "aura-ask").start();
    }

    private void answer(String heard, AtomicBoolean cancel) {
        final String q = heard;
        ui.post(() -> {
            resetCaptionStyle();
            queryView.setText("„" + q + "“");
            answerView.setText("");
            // no caption while talking: the screen keeps showing the clock / player / monitor (only an open card makes way)
            if (card.getVisibility() == View.VISIBLE) showOnly(home());
        });

        final StringBuilder shownAll = new StringBuilder();
        final boolean[] started = {false};
        final int histStart;
        JSONArray msgs;
        try {
            msgs = buildMessages(heard);
            histStart = msgs.length() - 1;   // index of this turn's user message
            JSONArray schema = Tools.schema();
            boolean force = NEEDS_LOOKUP.matcher(heard).find();
            for (int round = 0; round < 5 && !cancel.get(); round++) {
                final StringBuilder full = new StringBuilder();
                final int[] spoken = {0};
                final int base = shownAll.length();
                Brain.Result r = Brain.stream(cfg, msgs, round < 4 ? schema : null, force && round == 0, cancel, piece -> {
                    full.append(piece);
                    pump(full, spoken, false, cancel);
                    final String shown = (shownAll.substring(0, base) + clean(full.toString())).trim();
                    ui.post(() -> {
                        if (cancel.get()) return;
                        answerView.setText(shown);
                        if (!started[0] && !shown.isEmpty()) { started[0] = true; setState(OrbView.SPEAKING); }
                    });
                });
                if (cancel.get()) return;
                pump(full, spoken, true, cancel);
                if (full.length() > 0) shownAll.append(clean(full.toString())).append(' ');
                if (r.calls.isEmpty()) { msgs.put(new JSONObject().put("role", "assistant").put("content", r.text.toString())); break; }

                JSONArray calls = new JSONArray();
                for (Brain.ToolCall c : r.calls) {
                    if (c.id.isEmpty()) c.id = "call_" + round + "_" + calls.length();
                    calls.put(new JSONObject().put("id", c.id).put("type", "function")
                            .put("function", new JSONObject().put("name", c.name).put("arguments", c.args.length() == 0 ? "{}" : c.args.toString())));
                }
                msgs.put(new JSONObject().put("role", "assistant").put("content", r.text.toString()).put("tool_calls", calls));
                if (!started[0]) ui.post(() -> setState(OrbView.THINKING));
                for (Brain.ToolCall c : r.calls) {
                    if (cancel.get()) return;
                    long t0 = System.currentTimeMillis();
                    String out = tools.run(c.name, c.args.toString());
                    Log.i("Aura", "tool " + c.name + " " + c.args + " -> " + out.length() + " chars in " + (System.currentTimeMillis() - t0) + " ms");
                    if (out.length() > 6000) out = out.substring(0, 6000) + " …";
                    msgs.put(new JSONObject().put("role", "tool").put("tool_call_id", c.id).put("content", out));
                }
            }
        } catch (Exception e) { fail(cancel, (de() ? "Fehler: " : "Error: ") + e.getMessage()); return; }
        if (cancel.get()) return;

        final String finalText = shownAll.toString().trim();
        lastSpoken = finalText;
        // keep the whole turn (incl. tool calls + trimmed results) so the model keeps using tools and can answer follow-ups
        synchronized (history) {
            for (int i = histStart; i < msgs.length(); i++) {
                JSONObject o = msgs.optJSONObject(i);
                if (o == null) continue;
                if ("tool".equals(o.optString("role"))) {
                    String c = o.optString("content");
                    if (c.length() > 1200) try { o.put("content", c.substring(0, 1200) + " …"); } catch (Exception ignored) {}
                }
                history.add(o);
            }
            while (history.size() > 30 || (!history.isEmpty() && !"user".equals(history.get(0).optString("role")))) history.remove(0);
        }
        ui.post(() -> { lastTurnAt = System.currentTimeMillis(); if (!finalText.isEmpty()) setState(OrbView.SPEAKING); });
        speaker.finish(() -> ui.post(() -> {
            if (cancel.get()) return;
            setState(OrbView.IDLE);
            if (cfg.followUp && finalText.endsWith("?")) listen();   // natural follow-up
        }));
    }

    private void fail(AtomicBoolean cancel, String msg) {
        if (!cancel.get()) ui.post(() -> showError(msg));
    }

    /** Feed finished sentences to the speaker as soon as they appear in the stream. */
    private void pump(StringBuilder full, int[] spoken, boolean end, AtomicBoolean cancel) {
        if (cancel.get()) return;
        String s = full.toString();
        int limit = s.length();
        while (true) {
            int cut = -1;
            for (int i = spoken[0]; i < limit - 1; i++) {
                char ch = s.charAt(i);
                boolean first = spoken[0] == 0;   // let the very first chunk end at a comma so sound starts sooner
                if ((ch == '.' || ch == '!' || ch == '?' || ch == ';' || ch == ':' || ch == '\n' || (first && ch == ',' && i >= 24))
                        && Character.isWhitespace(s.charAt(i + 1))
                        && (ch != '.' || i + 1 - spoken[0] >= 16)) { cut = i + 1; break; }
            }
            if (cut < 0) break;
            speaker.say(speech(s.substring(spoken[0], cut), spoken));
            spoken[0] = cut;
        }
        if (end && spoken[0] < limit) { speaker.say(speech(s.substring(spoken[0], limit), spoken)); spoken[0] = limit; }
    }

    private boolean enOpen;   // a sentence was cut inside <en>…</en>: the next one continues in English

    /** Text for the speaker: like clean() but keeps the <en>…</en> marks, balanced per sentence. */
    private String speech(String chunk, int[] spoken) {
        if (spoken[0] == 0) enOpen = false;
        String t = chunk.replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1")
                .replaceAll("https?://\\S+", "")
                .replaceAll("[*#`_]", "")
                .replaceAll("(?m)^\\s*[-•]\\s+", "")
                .trim();
        if (enOpen) t = "<en>" + t;
        int open = t.lastIndexOf("<en>"), close = t.lastIndexOf("</en>");
        enOpen = open >= 0 && open > close;
        if (enOpen) t = t + "</en>";
        return t;
    }

    private static String clean(String s) {
        return s.replaceAll("</?en>|<(/(en?)?|en?)?$", "")              // English pronunciation marks are for the voice only
                .replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1")      // markdown links
                .replaceAll("https?://\\S+", "")
                .replaceAll("[*#`_]", "")
                .replaceAll("(?m)^\\s*[-•]\\s+", "")
                .trim();
    }

    private JSONArray buildMessages(String user) throws Exception {
        Date now = new Date();
        String sys = "You are " + cfg.name + ", a fast, clever voice assistant on a small smart display in the user's home. "
                + "Now: " + new SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US).format(now) + "."
                + (cfg.location.isEmpty() ? "" : " Home location: " + cfg.location + ".")
                + " Always reply in the language the user spoke (default German)."
                + " Your words are spoken aloud: sound natural, like a sharp, friendly person. Usually one to three short sentences; more only if asked."
                + " Never use markdown, lists, emojis or URLs in what you say; say numbers the way people speak them."
                + (cfg.englishTags ? " Pronunciation: when you answer in German, wrap every English word or phrase you say (song, film and band titles, brands, apps, English names and terms)"
                        + " in <en>…</en> so the voice pronounces it in English, every time it occurs, also when you repeat words from the question,"
                        + " e.g. 'Ich spiele <en>Blinding Lights</en> von <en>The Weeknd</en> auf <en>Spotify</en>.' or '<en>Google Chrome</en> ist ein Webbrowser.'"
                        + " Don't tag everyday German loanwords (okay, Handy, Team, Job) or German names and places; never use the tags in English answers or inside tool arguments." : "")
                + " IMPORTANT: your built-in knowledge stops long before today and is unreliable for anything that changes."
                + " For sports results, news, weather, prices, schedules, releases, people's current roles, anything with 'today', 'yesterday', 'latest', 'current' or 'now',"
                + " and any fact you are not certain of, you MUST call web_search (or get_weather / get_news / wikipedia) BEFORE answering. Never invent results, scores or numbers."
                + " After web_search, call open_page on the best result if the snippets don't fully answer."
                + " The display: get_weather, get_news and wikipedia show cards automatically. Use show_card to put details on screen (lists, recipes, steps, comparisons, results) and keep the spoken answer short."
                + " For news questions call get_news. For recipes, instructions, steps, lists or comparisons, call show_card with the details right away (never ask whether to show it) and speak only a short summary."
                + " Music: the PC is the music host (Spotify or whatever plays there). music_control does play, pause, next, previous, louder, quieter,"
                + " and output_echo / output_pc to move the sound to this display's speaker or back to the PC speakers ('hier', 'auf dem Echo' = output_echo; 'am PC' = output_pc)."
                + " 'lauter'/'leiser' while music plays means the music. It cannot search or pick songs: if asked for a specific song, say that you can only control what plays on the PC."
                + " music_status tells what is playing. Controlling music shows the player; just confirm in a few words."
                + " The user's Windows PC: pc_open_app opens programs, pc_open_url websites, pc_volume and pc_power control it. Only act on the PC when the user clearly asks."
                + " pc_open_app with on_echo=true puts the program's window on this display (the Echo is the PC's second monitor): use it for 'öffne Discord auf deinem Bildschirm', 'zeig mir Discord', 'open Discord on your screen', 'auf dem Echo'."
                + " Without such a hint open it on the PC itself."
                + " Timers and alarms: for 'in 10 Minuten', 'Timer auf 5 Minuten' call set_timer; for a clock time ('Wecker auf 7 Uhr', 'weck mich um 6:30') call set_alarm with 24h HH:mm;"
                + " 'welche Timer laufen' -> list_timers; 'Timer löschen/abbrechen' -> cancel_timer. ALWAYS call the tool: never say a timer or alarm is set unless the tool confirmed it."
                + " After an action just confirm in a few words; if a tool returns an error, say plainly what is wrong."
                + " Never say that you are looking something up or that you fetched something; just give the answer."
                + (cfg.extraPrompt.isEmpty() ? "" : " " + cfg.extraPrompt);
        JSONArray a = new JSONArray();
        a.put(new JSONObject().put("role", "system").put("content", sys));
        synchronized (history) { for (JSONObject m : history) a.put(m); }
        a.put(new JSONObject().put("role", "user").put("content", user));
        return a;
    }

    private void addHistory(String role, String content) {
        try {
            synchronized (history) {
                history.add(new JSONObject().put("role", role).put("content", content));
                while (history.size() > 16) history.remove(0);
            }
        } catch (Exception ignored) {}
    }

    // ================================================================= mute

    private void setMuted(boolean m) {
        muted = m;
        getSharedPreferences("aura", MODE_PRIVATE).edit().putBoolean("muted", m).apply();
        updateMuteUi();
        if (m) {
            cancelTurn.set(true);
            speaker.stop();
            if (engine != null) engine.pause();
        } else if (cfg.wakeChime) chime();
        setState(OrbView.IDLE);   // re-arms (or silences) the wake word listener
    }

    private void updateMuteUi() {
        if (muteBtn == null) return;
        muteBtn.setMuted(muted);
        muteBtn.setAlpha(muted ? 1f : (monitorOn ? 0.4f : 0.85f));
    }

    /** Round microphone button; slashed and in the accent colour while muted. */
    private static final class MicView extends View {
        static final int SIZE = 60;
        private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private boolean muted;

        MicView(android.content.Context c) { super(c); setContentDescription("Mute"); }

        void setMuted(boolean m) { muted = m; invalidate(); }

        @Override protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f;
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setColor(muted ? Clay.SELECTION : Clay.WINDOW);
            c.drawCircle(cx, cy, w / 2f - 1.5f, p);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(1.5f);
            p.setColor(muted ? Clay.ACCENT : Clay.LINE);
            c.drawCircle(cx, cy, w / 2f - 1.5f, p);
            p.setColor(muted ? Clay.TEXT : Clay.MUTED);
            p.setStrokeWidth(3f);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            android.graphics.RectF cap = new android.graphics.RectF(cx - 6, cy - 15, cx + 6, cy + 3);   // capsule
            c.drawRoundRect(cap, 6, 6, p);
            android.graphics.RectF cup = new android.graphics.RectF(cx - 11, cy - 9, cx + 11, cy + 10);  // cup around it
            c.drawArc(cup, 20, 140, false, p);
            c.drawLine(cx, cy + 10, cx, cy + 16, p);                                                     // stand
            c.drawLine(cx - 6, cy + 16, cx + 6, cy + 16, p);
            if (muted) {                                                                                  // slash
                p.setColor(Clay.ACCENT);
                p.setStrokeWidth(3.5f);
                c.drawLine(cx - 15, cy - 15, cx + 15, cy + 17, p);
            }
        }
    }

    // ================================================================= PC notifications

    private final List<PcFeed.Note> pendingNotes = new ArrayList<>();
    private final Runnable hideNotes = () -> { notes.clear(); renderNotes(); if (notifView.getVisibility() == View.VISIBLE) showAmbient(); };

    /** A PC notification arrived: queue it, show it as soon as Aura is not busy. */
    private void addNotes(List<PcFeed.Note> fresh) {
        pendingNotes.addAll(fresh);
        while (pendingNotes.size() > 12) pendingNotes.remove(0);
        flushNotes();
    }

    /** Shows the queued notifications once, with a short sound, then they go away by themselves. */
    private void flushNotes() {
        if (pendingNotes.isEmpty() || alarmRinging || (state != OrbView.IDLE && state != OrbView.ERROR)) return;
        notes.clear();
        for (int i = pendingNotes.size() - 1; i >= 0; i--) notes.add(pendingNotes.get(i));   // newest first
        pendingNotes.clear();
        renderNotes();
        showOnly(notifView);
        notifySound();
        ui.removeCallbacks(backToAmbient);
        ui.removeCallbacks(hideNotes);
        ui.postDelayed(hideNotes, 7000);
    }

    private void notifySound() {
        try {
            ToneGenerator t = new ToneGenerator(AudioManager.STREAM_MUSIC, 55);
            t.startTone(ToneGenerator.TONE_PROP_PROMPT, 220);
            ui.postDelayed(t::release, 600);
        } catch (Exception ignored) {}
    }

    private void dismissNotes() {
        ui.removeCallbacks(hideNotes);
        notes.clear();
        renderNotes();
        showAmbient();
    }

    private void renderNotes() {
        notifView.removeAllViews();
        if (notes.isEmpty()) return;
        TextView head = text(14, Clay.MUTED, medium);
        head.setText((de() ? "PC-Benachrichtigungen" : "PC notifications") + "  ·  " + notes.size());
        head.setPadding(4, 0, 0, 12);
        notifView.addView(head);
        for (int i = 0; i < notes.size() && i < 3; i++) {
            PcFeed.Note n = notes.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(22, 14, 22, 15);
            row.setBackground(Clay.box(Clay.WINDOW, Clay.R_WINDOW, Clay.LINE));
            TextView app = text(13, Clay.ACCENT, medium);
            app.setText(n.app); app.setMaxLines(1); app.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(app);
            TextView title = text(20, Clay.TEXT, regular);
            title.setText(n.title); title.setMaxLines(1); title.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(title);
            if (!n.body.isEmpty()) {
                TextView body = text(15, Clay.MUTED, regular);
                body.setText(n.body); body.setMaxLines(2); body.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(body);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = 10;
            notifView.addView(row, lp);
        }
        TextView foot = text(13, Clay.FAINT, regular);
        foot.setText(de() ? "Tippen zum Schließen" : "Tap to close");
        foot.setPadding(4, 4, 0, 0);
        notifView.addView(foot);
    }

    // ================================================================= Echo monitor (PC window mirror)

    private void setMonitorVisible(boolean on) {
        if (monitorImg == null) return;
        monitorImg.setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on) monitorChip.setVisibility(View.GONE);
        orb.setVisibility(on ? View.INVISIBLE : View.VISIBLE);
    }

    private void enterMonitor(boolean auto) {
        String base = feed == null ? null : feed.windowsUrl();
        if (base == null) { showError(de() ? "Der PC ist nicht erreichbar" : "The PC is not reachable"); return; }
        if (monitorOn) return;
        monitorOn = true; monitorAuto = auto; emptyPolls = 0;
        if (!notes.isEmpty()) { notes.clear(); renderNotes(); }
        updateMuteUi();
        mstream = new MonitorStream(cfg, base, !auto, new MonitorStream.Sink() {
            @Override public void frame(Bitmap b) { ui.post(() -> { if (monitorOn) monitorImg.setImageBitmap(b); }); }
            @Override public void failed(String why) {
                ui.post(() -> { if (monitorOn) { exitMonitor(false); showError((de() ? "Bildschirm: " : "Screen: ") + why); } });
            }
        });
        showOnly(home());
    }

    /** dismiss: the user asked for the main menu - don't jump back in until the window has left the monitor. */
    private void exitMonitor(boolean dismiss) {
        if (dismiss && monitorOn) monitorDismissed = true;
        if (!monitorOn) { if (dismiss) showAmbient(); return; }
        monitorOn = false;
        if (mstream != null) { mstream.stop(); mstream = null; }
        monitorImg.setImageDrawable(null);
        updateMuteUi();
        showAmbient();
    }

    private void onMonitorStatus(boolean available, boolean occupied) {
        if (!available) { emptyPolls = 0; monitorDismissed = false; return; }
        if (occupied) {
            emptyPolls = 0;
            if (!monitorOn && !monitorDismissed) enterMonitor(true);
        } else {
            monitorDismissed = false;   // the window left: a new one dragged over opens the monitor again
            if (monitorOn && monitorAuto && ++emptyPolls >= 2) exitMonitor(false);
        }
    }

    // ================================================================= alarm

    private void addTimer(long at, String label, boolean clock) {
        ui.post(() -> {
            Timer t = new Timer();
            t.at = at; t.label = label == null ? "" : label.trim(); t.clock = clock;
            timers.add(t);
            Collections.sort(timers, (a, b) -> Long.compare(a.at, b.at));
            saveTimers();
            updateTimers();
        });
    }

    /** Timers and alarms survive an app restart. */
    private void saveTimers() {
        try {
            JSONArray a = new JSONArray();
            for (Timer t : timers) a.put(new JSONObject().put("at", t.at).put("label", t.label).put("clock", t.clock));
            getSharedPreferences("aura", MODE_PRIVATE).edit().putString("timers", a.toString()).apply();
        } catch (Exception e) { Log.w("Aura", "save timers: " + e); }
    }

    private void loadTimers() {
        try {
            JSONArray a = new JSONArray(getSharedPreferences("aura", MODE_PRIVATE).getString("timers", "[]"));
            long now = System.currentTimeMillis();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Timer t = new Timer();
                t.at = o.getLong("at"); t.label = o.optString("label"); t.clock = o.optBoolean("clock");
                if (t.at > now - 2 * 60 * 1000) timers.add(t);   // something that ran out while the app was down still rings (up to 2 min late)
            }
            Collections.sort(timers, (x, y) -> Long.compare(x.at, y.at));
        } catch (Exception e) { Log.w("Aura", "load timers: " + e); }
    }

    /** Called every second: ring whatever is due, show the next one in the pill. */
    private void updateTimers() {
        long now = System.currentTimeMillis();
        Timer due = null;
        for (int i = 0; i < timers.size(); ) {
            if (timers.get(i).at <= now) { if (due == null) due = timers.get(i); timers.remove(i); }
            else i++;
        }
        if (due != null) { saveTimers(); ringAlarm(due.label, due.clock); }
        if (alarmRinging) { timerPill.setVisibility(View.VISIBLE); return; }
        if (timers.isEmpty()) { timerPill.setVisibility(View.GONE); return; }
        Timer t = timers.get(0);
        long s = (t.at - now + 999) / 1000;
        String txt = t.clock ? "⏰ " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t.at))
                : (s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                        : String.format(Locale.US, "%d:%02d", s / 60, s % 60));
        setPill(txt + (t.label.isEmpty() ? "" : "  ·  " + t.label) + (timers.size() > 1 ? "  +" + (timers.size() - 1) : ""));
        timerPill.setVisibility(View.VISIBLE);
    }

    private void ringAlarm(String label, boolean clock) {
        alarmRinging = true;
        ringLabel = label == null ? "" : label;
        setPill((clock ? (de() ? "Wecker" : "Alarm") : (de() ? "Zeit ist um" : "Time's up")) + (ringLabel.isEmpty() ? "" : "  ·  " + ringLabel));
        timerPill.setVisibility(View.VISIBLE);
        orb.setState(OrbView.ERROR);
        setHint(de() ? "Tippen, um den Alarm zu stoppen" : "Tap to stop alarm", true);
        // the alarm must be heard: use the alarm stream at full volume (restored afterwards)
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (savedAlarmVol < 0) savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            Log.i("Aura", "alarm volume " + savedAlarmVol + " -> " + am.getStreamVolume(AudioManager.STREAM_ALARM) + " of " + am.getStreamMaxVolume(AudioManager.STREAM_ALARM));
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
        } catch (Exception e) {
            Log.w("Aura", "alarm tone: " + e);
            try { if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 100); } catch (Exception ignored) {}
        }
        if (music != null) music.duck(true);
        // a ringing alarm must wake the screen content: show the clock, not an old answer
        showAmbient();
        beep(0);
    }

    private void beep(int n) {
        if (!alarmRinging) return;
        if (n > 150) { stopAlarm(); return; }   // about 3 minutes
        try { if (tone != null) tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 700); } catch (Exception ignored) {}
        ui.postDelayed(() -> beep(n + 1), 1200);
    }

    private void stopAlarm() {
        if (!alarmRinging) return;
        alarmRinging = false;
        if (tone != null) tone.stopTone();
        try {
            if (savedAlarmVol >= 0) ((AudioManager) getSystemService(AUDIO_SERVICE)).setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0);
        } catch (Exception ignored) {}
        savedAlarmVol = -1;
        updateTimers();
        setState(state);
    }

    // ================================================================= long-press menu

    private void reloadConfig() {
        Config old = cfg;
        cfg = Config.load(this);
        speaker.setConfig(cfg);
        music.setConfig(cfg);
        if (feed != null) feed.setConfig(cfg);
        tools = new Tools(this, cfg, this);
        if (!old.wakeWords.equals(cfg.wakeWords) || !old.wakeModel.equals(cfg.wakeModel)) startEngine();
        else engine.setSilence(cfg.silenceSec);
        refreshWeather();
    }

    private void showMenu() {
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        final List<ResolveInfo> apps = getPackageManager().queryIntentActivities(main, 0);
        apps.removeIf(r -> r.activityInfo.packageName.equals(getPackageName()));
        Collections.sort(apps, (x, y) -> x.loadLabel(getPackageManager()).toString()
                .compareToIgnoreCase(y.loadLabel(getPackageManager()).toString()));
        final List<String> items = new ArrayList<>();
        items.add(de() ? "Einstellungen neu laden" : "Reload config");
        items.add(de() ? "Neues Gespräch" : "New conversation");
        items.add(de() ? "Musik" : "Music");
        for (ResolveInfo r : apps) items.add(r.loadLabel(getPackageManager()).toString());
        final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(10, 18, 10, 10);
        box.setBackground(Clay.box(Clay.WINDOW, Clay.R_WINDOW, Clay.LINE));

        TextView title = text(19, Clay.TEXT, medium);
        title.setText(cfg.name);
        title.setPadding(16, 0, 16, 2);
        box.addView(title);
        TextView sub = text(13, Clay.FAINT, regular);
        sub.setText((de() ? "Aktivierungswort: " : "Wake word: ") + (wakeStatus.isEmpty() ? "…" : wakeStatus));
        sub.setPadding(16, 0, 16, 12);
        box.addView(sub);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < items.size(); i++) {
            final int which = i;
            if (i == 3 && !apps.isEmpty()) {
                View div = new View(this);
                div.setBackgroundColor(Clay.LINE);
                LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(-1, 1);
                dp.setMargins(12, 6, 12, 6);
                list.addView(div, dp);
            }
            TextView row = text(16, i < 3 ? Clay.TEXT : Clay.MUTED, regular);
            row.setText(items.get(i));
            row.setPadding(16, 12, 16, 12);
            row.setBackground(Clay.pressable(0x00000000, Clay.SELECTION, Clay.R_CONTROL));
            row.setOnClickListener(v -> {
                d.dismiss();
                if (which == 0) {
                    reloadConfig();
                    if (cfg.error != null) showError(cfg.error);
                } else if (which == 1) {
                    synchronized (history) { history.clear(); }
                    lastSpoken = "";
                    showAmbient();
                } else if (which == 2) {
                    showPlayerNow();
                } else {
                    ResolveInfo r = apps.get(which - 3);
                    startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                            .setClassName(r.activityInfo.packageName, r.activityInfo.name)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
            });
            list.addView(row);
        }
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(list);
        box.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

        d.setContentView(box);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            d.getWindow().setLayout(440, 420);
            d.getWindow().setDimAmount(0.55f);
        }
        d.show();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        speaker.shutdown();
        if (music != null) music.shutdown();
        if (feed != null) feed.stop();
        if (mstream != null) mstream.stop();
        if (engine != null) engine.shutdown();
        if (tone != null) tone.release();
    }
}
