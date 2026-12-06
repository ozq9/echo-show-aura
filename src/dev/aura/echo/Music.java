package dev.aura.echo;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;
import org.json.JSONObject;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.Locale;

/**
 * Music player for whatever plays on the PC (the host), through the Windows media controls via AuraPC.
 * Output "pc": the PC's speakers. Output "echo": the PC mutes itself and streams its sound here (raw PCM).
 */
final class Music {
    static final class State {
        boolean ok, playing;
        String title = "", artist = "", album = "", app = "", cover = "", output = "pc", error = "";
        long positionMs, durationMs, at;
        int pcVolume = -1;

        boolean hasTrack() { return ok && !title.isEmpty(); }
        long position() { return Math.min(durationMs > 0 ? durationMs : Long.MAX_VALUE, positionMs + (playing ? System.currentTimeMillis() - at : 0)); }
    }

    interface Listener { void onMusic(State s); void onCover(Bitmap cover); }

    private static final int RATE = 48000;
    private final Context ctx;
    private volatile Config cfg;
    private final Listener listener;
    private final SharedPreferences prefs;
    private volatile State state = new State();
    private volatile boolean active;            // player on screen: poll fast
    private volatile boolean running = true;
    private volatile boolean ducked;
    private volatile float gain;                // Echo music volume 0.05..1
    private final Object wake = new Object();
    private String coverId = "";

    private volatile Thread streamThread;
    private volatile AudioTrack track;
    private volatile HttpURLConnection streamConn;

    Music(Context ctx, Config cfg, Listener l) {
        this.ctx = ctx; this.cfg = cfg; this.listener = l;
        prefs = ctx.getSharedPreferences("music", Context.MODE_PRIVATE);
        gain = prefs.getFloat("gain", 0.8f);
        Thread t = new Thread(this::pollLoop, "aura-music");
        t.setDaemon(true);
        t.start();
    }

    void setConfig(Config c) { cfg = c; refresh(); }
    State state() { return state; }
    void setActive(boolean on) { active = on; if (on) refresh(); }
    void refresh() { synchronized (wake) { wake.notifyAll(); } }
    int echoVolume() { return Math.round(gain * 100); }

    /** Quieter music while Aura listens or speaks. */
    void duck(boolean on) { ducked = on; applyGain(); }

    void shutdown() { running = false; stopStream(); refresh(); }

    // ------------------------------------------------------------------ commands (call off the UI thread)

    /** play | pause | toggle | next | previous | louder | quieter | output_echo | output_pc */
    String command(String action) {
        action = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (!Pc.configured(cfg)) return "error: PC control is not set up (pc_url / pc_key missing)";
        String r;
        switch (action) {
            case "output_echo": case "play_on_echo": case "echo":
                r = Pc.call(cfg, "/output", put("to", "echo"));
                if (!r.startsWith("error")) { startStream(); r = "music now plays on the Echo; " + describe(poll()); }
                break;
            case "output_pc": case "play_on_pc": case "pc":
                stopStream();
                r = Pc.call(cfg, "/output", put("to", "pc"));
                if (!r.startsWith("error")) r = "music now plays on the PC speakers; " + describe(poll());
                break;
            case "louder": case "quieter":
                if ("echo".equals(state.output) || streamThread != null) {
                    float g = Math.max(0.05f, Math.min(1f, gain + ("louder".equals(action) ? 0.1f : -0.1f)));
                    if (g >= 1f && "louder".equals(action) && gain >= 1f) bumpSystemVolume();
                    gain = g;
                    prefs.edit().putFloat("gain", g).apply();
                    applyGain();
                    r = "Echo music volume " + echoVolume() + "%";
                } else {
                    r = Pc.call(cfg, "/media", put("action", action));
                    if (!r.startsWith("error")) try { r = "PC volume " + new JSONObject(r).optInt("pc_volume") + "%"; } catch (Exception ignored) {}
                }
                break;
            case "play": case "pause": case "toggle": case "next": case "previous":
                r = Pc.call(cfg, "/media", put("action", action));
                if (!r.startsWith("error")) r = describe(parse(r));
                break;
            default:
                return "error: unknown action " + action;
        }
        refresh();
        return r;
    }

    String status() {
        State s = poll();
        return s.ok ? describe(s) : "error: " + s.error;
    }

    private String describe(State s) {
        if (!s.ok) return "error: " + s.error;
        if (s.title.isEmpty()) return "nothing is playing on the PC (output: " + s.output + ")";
        return (s.playing ? "playing: " : "paused: ") + s.title + (s.artist.isEmpty() ? "" : " by " + s.artist)
                + " (" + s.app + ", sound on " + ("echo".equals(s.output) ? "the Echo" : "the PC") + ")";
    }

    private void bumpSystemVolume() {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0);
    }

    private static JSONObject put(String k, String v) {
        try { return new JSONObject().put(k, v); } catch (Exception e) { return new JSONObject(); }
    }

    // ------------------------------------------------------------------ polling

    private void pollLoop() {
        while (running) {
            State s = poll();
            boolean fast = active || s.playing || streamThread != null;
            synchronized (wake) {
                try { wake.wait(!s.ok && !active ? 30000 : fast ? 1500 : 6000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private synchronized State poll() {
        State s;
        HttpURLConnection c = null;
        try {
            c = Pc.open(cfg, "/media", null, 8000);
            s = parse(new String(Pc.bytes(c), "UTF-8"));
        } catch (Exception e) {
            s = new State();
            s.error = e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
        if (!s.ok && state.ok && "echo".equals(state.output)) s.output = state.output;   // a missed poll changes nothing
        state = s;
        // keep the Echo stream in step with the PC (also after Aura or the PC restarts)
        if (s.ok) {
            if ("echo".equals(s.output) && streamThread == null) startStream();
            else if ("pc".equals(s.output) && streamThread != null) stopStream();
        }
        if (s.ok && !s.cover.equals(coverId)) loadCover(s.cover);
        listener.onMusic(s);
        return s;
    }

    private static State parse(String json) {
        State s = new State();
        try {
            JSONObject j = new JSONObject(json);
            s.ok = j.optBoolean("ok");
            s.error = j.optString("error", "");
            s.title = j.optString("title", "");
            s.artist = j.optString("artist", "");
            s.album = j.optString("album", "");
            s.app = j.optString("app", "");
            s.cover = j.optString("cover", "");
            s.output = j.optString("output", "pc");
            s.playing = j.optBoolean("playing");
            s.positionMs = j.optLong("position_ms");
            s.durationMs = j.optLong("duration_ms");
            s.pcVolume = j.optInt("pc_volume", -1);
        } catch (Exception e) { s.ok = false; s.error = "bad answer from the PC"; }
        s.at = System.currentTimeMillis();
        return s;
    }

    private void loadCover(String id) {
        coverId = id;
        if (id.isEmpty()) { listener.onCover(null); return; }
        HttpURLConnection c = null;
        try {
            c = Pc.open(cfg, "/media/cover?id=" + id, null, 8000);
            if (c.getResponseCode() != 200) { listener.onCover(null); return; }
            byte[] data = Pc.bytes(c);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= 260) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            listener.onCover(BitmapFactory.decodeByteArray(data, 0, data.length, o));
        } catch (Exception e) {
            Log.w("Aura", "cover: " + e.getMessage());
            coverId = "";   // try again next poll
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------------ PC sound -> Echo speaker

    private synchronized void startStream() {
        if (streamThread != null) return;
        Thread t = new Thread(this::streamLoop, "aura-stream");
        streamThread = t;
        t.start();
    }

    private synchronized void stopStream() {
        Thread t = streamThread;
        streamThread = null;
        HttpURLConnection c = streamConn;
        if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        if (t != null) t.interrupt();
    }

    private void applyGain() {
        AudioTrack t = track;
        if (t != null) try { t.setVolume(gain * (ducked ? 0.15f : 1f)); } catch (Exception ignored) {}
    }

    private void streamLoop() {
        int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack at = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(min * 2, RATE * 4 / 4))   // ~250 ms
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        track = at;
        applyGain();
        at.play();
        byte[] buf = new byte[RATE * 4 / 25];   // 40 ms
        int failures = 0;
        try {
            while (streamThread == Thread.currentThread()) {
                HttpURLConnection c = null;
                try {
                    c = Pc.open(cfg, "/stream", null, 5000);
                    if (c.getResponseCode() != 200) throw new Exception("stream " + c.getResponseCode());
                    streamConn = c;
                    failures = 0;
                    Log.i("Aura", "music stream connected");
                    InputStream in = c.getInputStream();
                    int fill = 0;
                    while (streamThread == Thread.currentThread()) {
                        int n = in.read(buf, fill, buf.length - fill);
                        if (n < 0) break;
                        fill += n;
                        int whole = fill - fill % 4;          // only complete stereo frames
                        if (whole > 0) {
                            at.write(buf, 0, whole);
                            System.arraycopy(buf, whole, buf, 0, fill - whole);
                            fill -= whole;
                        }
                    }
                } catch (Exception e) {
                    if (streamThread != Thread.currentThread()) break;
                    Log.w("Aura", "music stream: " + e.getMessage());
                    if (++failures > 8) { streamThread = null; break; }   // the PC went away: give up, polling restarts it
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                } finally {
                    if (c != null) c.disconnect();
                    streamConn = null;
                }
            }
        } finally {
            track = null;
            try { at.pause(); at.flush(); at.release(); } catch (Exception ignored) {}
            Log.i("Aura", "music stream stopped");
        }
    }
}
