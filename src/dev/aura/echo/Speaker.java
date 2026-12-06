package dev.aura.echo;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.speech.tts.TextToSpeech;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Sentence-by-sentence speech: each sentence is sent to Fish Audio as soon as the LLM finishes it,
 * up to 3 requests run in parallel, and clips play strictly in order. Falls back to the on-device TTS.
 */
final class Speaker {
    interface Listener { void onSpeakingChanged(boolean speaking); }

    private static final Object END = new Object();
    private final Context ctx;
    private final Listener listener;
    private final ExecutorService fetchers = Executors.newFixedThreadPool(3);
    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicInteger fileSeq = new AtomicInteger();
    private volatile Config cfg;
    private volatile MediaPlayer current;
    private TextToSpeech fallback;
    private volatile boolean fallbackReady;
    private volatile Runnable onDone;

    Speaker(Context ctx, Config cfg, Listener l) {
        this.ctx = ctx; this.cfg = cfg; this.listener = l;
        Thread t = new Thread(this::playLoop, "aura-player");
        t.setDaemon(true);
        t.start();
    }

    void setConfig(Config c) { cfg = c; }

    /** Queue one sentence. */
    void say(String sentence) {
        final String s = sentence.trim();
        if (s.isEmpty()) return;
        final int gen = generation.get();
        Future<File> f = fetchers.submit(() -> fetch(s, gen));
        queue.add(new Item(s, f, gen));
    }

    /** Marks the end of a reply; callback runs after the last clip finished playing. */
    void finish(Runnable done) { onDone = done; queue.add(END); }

    /** Stop everything immediately. */
    void stop() {
        generation.incrementAndGet();
        queue.clear();
        MediaPlayer p = current;
        if (p != null) try { p.stop(); } catch (Exception ignored) {}
        if (fallbackReady && fallback != null) fallback.stop();
        onDone = null;
    }

    private static final class Item {
        final String text; final Future<File> file; final int gen;
        Item(String t, Future<File> f, int g) { text = t; file = f; gen = g; }
    }

    private File fetch(String text, int gen) throws Exception {
        Config c = cfg;
        if (c.fishKey.isEmpty() || gen != generation.get()) return null;
        android.util.Log.i("Aura", "tts: " + fishText(text));
        JSONObject body = new JSONObject()
                .put("text", fishText(text))
                .put("format", "mp3")
                .put("mp3_bitrate", 64)
                .put("latency", "balanced")
                .put("normalize", true)
                .put("temperature", c.fishTemperature)
                .put("top_p", 0.6);
        if (!c.fishVoice.isEmpty()) body.put("reference_id", c.fishVoice);
        HttpURLConnection conn = null;
        try {
            conn = Brain.post("https://api.fish.audio/v1/tts", c.fishKey, body, c.fishModel);
            InputStream in = Brain.check(conn);
            File out = new File(ctx.getCacheDir(), "tts" + (fileSeq.incrementAndGet() % 16) + ".mp3");
            try (FileOutputStream fo = new FileOutputStream(out)) {
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) fo.write(b, 0, n);
            }
            return out;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** <en>…</en> → Fish S2 inline cues (S2 follows bracketed instructions and does not speak them). */
    static String fishText(String t) {
        t = t.replaceAll("<en>\\s*", "[in native American English] ")
             .replaceAll("\\s*</en>([.,!?;:]*)", "$1 [back to German] ");
        return t.replaceAll("\\s*\\[back to German]\\s*$", "").replaceAll("\\s+", " ").trim();
    }

    static String plain(String t) { return t.replaceAll("</?en>", "").trim(); }

    private void playLoop() {
        boolean active = false;
        while (true) {
            Object o;
            try { o = queue.take(); } catch (InterruptedException e) { return; }
            if (o == END) {
                if (active) { active = false; listener.onSpeakingChanged(false); }
                Runnable r = onDone; onDone = null;
                if (r != null) r.run();
                continue;
            }
            Item it = (Item) o;
            if (it.gen != generation.get()) continue;
            if (!active) { active = true; listener.onSpeakingChanged(true); }
            File f = null;
            try { f = it.file.get(20, TimeUnit.SECONDS); } catch (Exception e) { f = null; }
            if (it.gen != generation.get()) continue;
            if (f != null) playFile(f, it.gen); else speakFallback(it.text, it.gen);
            if (queue.isEmpty() && active && it.gen != generation.get()) { active = false; listener.onSpeakingChanged(false); }
        }
    }

    private void playFile(File f, int gen) {
        CountDownLatch done = new CountDownLatch(1);
        MediaPlayer p = new MediaPlayer();
        try {
            p.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            p.setDataSource(f.getAbsolutePath());
            p.setOnCompletionListener(mp -> done.countDown());
            p.setOnErrorListener((mp, w, e) -> { done.countDown(); return true; });
            p.prepare();
            current = p;
            if (gen == generation.get()) {
                p.start();
                while (!done.await(100, TimeUnit.MILLISECONDS)) {
                    if (gen != generation.get()) break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            current = null;
            try { p.release(); } catch (Exception ignored) {}
        }
    }

    private void speakFallback(String text, int gen) {
        if (fallback == null) {   // only start Amazon's on-device TTS if Fish Audio actually failed
            CountDownLatch ready = new CountDownLatch(1);
            fallback = new TextToSpeech(ctx, st -> { fallbackReady = (st == TextToSpeech.SUCCESS); ready.countDown(); });
            try { ready.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
        if (!fallbackReady) return;
        CountDownLatch done = new CountDownLatch(1);
        fallback.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
            @Override public void onStart(String id) {}
            @Override public void onDone(String id) { done.countDown(); }
            @Override public void onError(String id) { done.countDown(); }
        });
        fallback.speak(plain(text), TextToSpeech.QUEUE_FLUSH, null, "u" + gen);
        try {
            while (!done.await(100, TimeUnit.MILLISECONDS)) if (gen != generation.get()) { fallback.stop(); break; }
        } catch (InterruptedException ignored) {}
    }

    void shutdown() { stop(); fetchers.shutdownNow(); if (fallback != null) fallback.shutdown(); }
}
