package dev.aura.echo;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Process;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Owns the microphone for the whole life of the app.
 *
 * Two threads, so the mic is never starved (Fire OS logs "Record overrun" and drops audio otherwise):
 *  - capture thread: only reads 20 ms frames from AudioRecord into a queue
 *  - processing thread: gain, VAD, offline wake word (Vosk grammar) and command recording
 *
 * The Echo Show's AudioRecord path is very quiet (room noise RMS ≈ 10), so a noise-adaptive digital
 * pre-gain brings it up before Vosk, the VAD and the uploaded WAV see it.
 */
final class AudioEngine {
    interface Listener {
        void onWake();                                   // wake word heard (engine is already recording the command)
        void onLevel(float level);
        void onPartial(String text);                     // live offline transcript while recording
        void onCommand(byte[] wavOrNull, String offline); // null = nobody spoke; offline = Vosk transcript ("" if none)
        void onWakeStatus(String status);                // "ready", "off", or an error
    }

    static final int RATE = 16000;
    private static final int FRAME = 320;                 // 20 ms
    private static final int FPS = RATE / FRAME;          // 50 frames per second
    private static final int CHUNK = 5;                   // feed Vosk 100 ms at a time (much cheaper than 20 ms calls)
    private static final int IDLE = 0, WAKE = 1, COMMAND = 2;
    private static final int RING = RATE * 3 / 2;         // 1.5 s pre-roll history
    private static final int PREROLL_WAKE = RATE * 6 / 5; // 1.2 s: covers detector latency after "Aura"
    private static final int PREROLL_TAP = RATE / 4;      // 0.25 s: catches a quick start after a tap
    private static final double TARGET_NOISE = 60;        // pre-gain aims the room noise at this RMS
    private static final double MAX_GAIN = 12;
    /**
     * Decoys stop noise from being forced onto "aura". Only words that sound clearly different are used:
     * near-homophones (aua, ora, laura, nora, maura, dauer …) were stealing real "Aura"s.
     */
    private static final String[] DECOYS = {"auch", "aber", "oder", "aus", "auf", "ja", "nein", "hallo", "hey",
            "okay", "danke", "die", "der", "das", "und", "ist", "es", "ich", "du", "wir", "so", "mal", "jetzt", "gut",
            "morgen", "bitte", "wetter"};

    private final Listener l;
    private final File modelDir, debugDir;
    private final List<String> wakeWords;
    private final boolean useEffects, liveTranscript;
    private volatile double silenceSec;
    private volatile int mode = IDLE;
    private volatile boolean wakeEnabled = true;
    private volatile boolean finishCommand;
    private volatile boolean running = true;
    private volatile int pendingPreroll, pendingDeaf;
    private Model model;
    private Recognizer rec, cmdRec;
    private double noiseRaw = 20, gain = 3;
    private int wakeDeaf, gateHang;
    private boolean gateOpen;
    private final short[] ring = new short[RING];
    private int ringPos;
    private final List<AudioEffect> effects = new ArrayList<>();
    private final StringBuilder offlineText = new StringBuilder();   // finished Vosk segments of the current command
    private final ArrayBlockingQueue<short[]> queue = new ArrayBlockingQueue<>(FPS * 20);
    // stats
    private int dropped, maxBacklog; private long voskNanos, statFrames; private double peakRms;

    AudioEngine(File modelDir, File debugDir, List<String> wakeWords, double silenceSec, boolean useEffects, boolean liveTranscript, Listener l) {
        this.modelDir = modelDir; this.debugDir = debugDir; this.wakeWords = wakeWords; this.silenceSec = silenceSec;
        this.useEffects = useEffects; this.liveTranscript = liveTranscript; this.l = l;
        Thread cap = new Thread(this::capture, "aura-mic");
        cap.setDaemon(true);
        cap.start();
        Thread proc = new Thread(this::process, "aura-audio");
        proc.setDaemon(true);
        proc.start();
    }

    /** Start recording a command right now (tap-to-talk). */
    void startCommand() { finishCommand = false; pendingPreroll = PREROLL_TAP; mode = COMMAND; }
    /** User tapped while recording: send what we have. */
    void endCommand() { finishCommand = true; }
    /** Listen for the wake word (while idle). */
    void listenForWake() {
        // Everything still queued was recorded before now (e.g. Aura's own voice while it was speaking): skip it + 600 ms tail
        if (mode != WAKE) pendingDeaf = queue.size() + 30;
        mode = wakeEnabled && rec != null ? WAKE : IDLE;
    }
    /** Ignore the mic (while thinking/speaking, so Aura doesn't wake itself up). */
    void pause() { mode = IDLE; }
    void setSilence(double s) { silenceSec = s; }
    boolean isCommand() { return mode == COMMAND; }
    void shutdown() { running = false; }

    // ============================================================ capture thread

    private void capture() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        while (running) {
            AudioRecord ar = open();
            if (ar == null) { sleep(2000); continue; }
            try {
                ar.startRecording();
                int errors = 0;
                while (running) {
                    short[] f = new short[FRAME];
                    int got = 0;
                    while (got < FRAME) {
                        int n = ar.read(f, got, FRAME - got);
                        if (n <= 0) break;
                        got += n;
                    }
                    if (got < FRAME) { if (++errors > 50) break; sleep(20); continue; }
                    errors = 0;
                    mixInjection(f);
                    if (!queue.offer(f)) { queue.poll(); queue.offer(f); dropped++; }   // never block the mic
                }
            } catch (Throwable e) {
                Log.e("Aura", "mic loop", e);
            } finally {
                try { ar.stop(); } catch (Exception ignored) {}
                ar.release();
                releaseEffects();
            }
            sleep(500);
        }
    }

    private AudioRecord open() {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        for (int src : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC}) {
            try {
                // 2 s of HAL-side buffer: survives GC pauses / swapping on this 1 GB device
                AudioRecord r = new AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE * 4));
                if (r.getState() == AudioRecord.STATE_INITIALIZED) { attachEffects(r.getAudioSessionId()); return r; }
                r.release();
            } catch (Exception ignored) {}
        }
        return null;
    }

    private void attachEffects(int session) {
        releaseEffects();
        if (!useEffects) return;
        try { if (NoiseSuppressor.isAvailable()) add(NoiseSuppressor.create(session), "NS"); } catch (Throwable ignored) {}
        try { if (AcousticEchoCanceler.isAvailable()) add(AcousticEchoCanceler.create(session), "AEC"); } catch (Throwable ignored) {}
        try { if (AutomaticGainControl.isAvailable()) add(AutomaticGainControl.create(session), "AGC"); } catch (Throwable ignored) {}
    }
    private void add(AudioEffect e, String name) {
        if (e == null) return;
        try { e.setEnabled(true); effects.add(e); Log.i("Aura", "audio effect on: " + name); } catch (Throwable ignored) {}
    }
    private void releaseEffects() {
        for (AudioEffect e : effects) try { e.release(); } catch (Throwable ignored) {}
        effects.clear();
    }

    private volatile short[] inject; private int injectPos; private volatile float injectScale;

    /** Debug/test: mix a 16 kHz mono clip into the live mic signal (scaled to the Echo's quiet mic level). */
    void inject(short[] clip, float scale) { Log.i("Aura", "inject " + clip.length / 16 + " ms"); injectScale = scale; injectPos = 0; inject = clip; }

    private void mixInjection(short[] f) {
        short[] c = inject;
        if (c == null) return;
        for (int i = 0; i < f.length && injectPos < c.length; i++, injectPos++) {
            int v = f[i] + Math.round(c[injectPos] * injectScale);
            f[i] = (short) Math.max(-32768, Math.min(32767, v));
        }
        if (injectPos >= c.length) inject = null;
    }

    // ============================================================ processing thread

    private void loadModel() {
        try {
            if (!new File(modelDir, "am/final.mdl").exists()) {
                wakeEnabled = false;
                l.onWakeStatus(wakeWords.isEmpty() ? "off" : "No wake model at " + modelDir);
                return;
            }
            LibVosk.setLogLevel(LogLevel.WARNINGS);
            long t0 = System.currentTimeMillis();
            model = new Model(modelDir.getAbsolutePath());
            if (liveTranscript) cmdRec = new Recognizer(model, RATE);
            if (wakeWords.isEmpty()) { wakeEnabled = false; l.onWakeStatus("off"); return; }
            JSONArray g = new JSONArray();
            for (String w : wakeWords) g.put(w);
            for (String d : DECOYS) if (!wakeWords.contains(d)) g.put(d);
            g.put("[unk]");
            rec = new Recognizer(model, RATE, g.toString());
            Log.i("Aura", "vosk model loaded in " + (System.currentTimeMillis() - t0) + " ms, grammar " + g);
            if (mode == IDLE) mode = WAKE;
            l.onWakeStatus("ready");
        } catch (Throwable e) {
            wakeEnabled = false;
            Log.e("Aura", "wake model failed", e);
            l.onWakeStatus("Wake word failed: " + e.getMessage());
        }
    }

    private void process() {
        loadModel();
        queue.clear();   // audio that piled up during the 8 s model load is stale
        ByteArrayOutputStream pcm = new ByteArrayOutputStream(RATE * 2 * 8);
        short[] chunk = new short[FRAME * CHUNK];
        int chunkLen = 0;
        int lastMode = -1;
        boolean speaking = false; int loud = 0, quiet = 0, frames = 0, voiced = 0;
        String lastPartial = "";
        long statAt = System.currentTimeMillis();

        while (running) {
            short[] buf;
            try { buf = queue.poll(200, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { continue; }
            if (buf == null) continue;
            maxBacklog = Math.max(maxBacklog, queue.size());
            int n = FRAME;

            // raw level → noise tracking → pre-gain
            double sum = 0;
            for (int i = 0; i < n; i++) sum += (double) buf[i] * buf[i];
            double rawRms = Math.sqrt(sum / n);
            int m = mode;
            if (m != COMMAND) {
                if (rawRms < noiseRaw * 1.5) noiseRaw = noiseRaw * 0.98 + rawRms * 0.02;
                else noiseRaw = noiseRaw * 0.999 + rawRms * 0.001;   // slow drift up in loud rooms
                gain = Math.max(1, Math.min(MAX_GAIN, TARGET_NOISE / Math.max(noiseRaw, 1)));
            }
            applyGain(buf, gain);
            double rms = rawRms * gain, noise = noiseRaw * gain;
            peakRms = Math.max(peakRms, rms);

            if (m != lastMode) {
                if (m == COMMAND) {
                    pcm.reset(); speaking = false; loud = 0; quiet = 0; frames = 0; voiced = 0; lastPartial = ""; offlineText.setLength(0);
                    chunkLen = 0;
                    if (cmdRec != null) cmdRec.reset();
                    int pre = pendingPreroll; pendingPreroll = 0;
                    if (pre > 0) preroll(pcm, pre);
                }
                if (m == WAKE && rec != null) { rec.reset(); wakeDeaf = Math.max(35, pendingDeaf); pendingDeaf = 0; chunkLen = 0; gateOpen = false; }   // skip 700 ms: echo of our own voice
                lastMode = m;
            }

            if (m != COMMAND) for (int i = 0; i < n; i++) { ring[ringPos] = buf[i]; ringPos = (ringPos + 1) % RING; }

            if (m == WAKE && wakeDeaf > 0) { wakeDeaf--; }
            else if (m == WAKE) {
                // Energy gate: Vosk only runs while there is sound (plus 1 s hangover), so a quiet room costs ~no CPU
                // and the recogniser never lags behind the mic when someone finally speaks.
                boolean active = rms > Math.max(noise * 2.2, 90);
                boolean flush = false;
                if (active) {
                    if (!gateOpen) {   // open: start 300 ms back (ring already holds this frame)
                        gateOpen = true; chunkLen = 0;
                        int pre = FRAME * 15, start = (ringPos - pre + RING) % RING;
                        short[] s = new short[pre];
                        for (int i = 0; i < pre; i++) s[i] = ring[(start + i) % RING];
                        rec.acceptWaveForm(s, pre);
                    } else { System.arraycopy(buf, 0, chunk, chunkLen, n); chunkLen += n; }
                    gateHang = FPS;
                } else if (gateOpen) {
                    System.arraycopy(buf, 0, chunk, chunkLen, n); chunkLen += n;
                    if (--gateHang <= 0) { gateOpen = false; flush = true; }
                }
                // process in 100 ms chunks, but catch up in bigger steps if we fell behind
                if (flush || chunkLen >= FRAME * CHUNK || gateOpen && queue.isEmpty() && chunkLen >= FRAME * 2) {
                    long t0 = System.nanoTime();
                    boolean endpoint = chunkLen > 0 && rec.acceptWaveForm(chunk, chunkLen);
                    String res;
                    if (endpoint) res = rec.getResult();
                    else if (flush) { res = rec.getFinalResult(); endpoint = true; }   // gate closed: finish the utterance
                    else res = rec.getPartialResult();
                    voskNanos += System.nanoTime() - t0; statFrames += chunkLen / FRAME;
                    chunkLen = 0;
                    String key = endpoint ? "text" : "partial";
                    if (endpoint) { String heard = text(res, "text"); if (!heard.isEmpty()) Log.i("Aura", "vosk heard: " + heard); }
                    int energy = heardWake(res, key) ? recentVoiceFrames(60, Math.max(noise * 2.5, 140)) : 0;
                    if (energy > 0 && energy < 4) {   // Vosk matched "aura" on faint noise: a real "Aura" has ≥120 ms of clear voice
                        Log.i("Aura", "wake rejected (too quiet, voice frames=" + energy + ")");
                        rec.reset(); gateOpen = false;
                    } else if (energy >= 4) {
                        boolean moreWords = wordsAfterWake(res, key);
                        rec.reset(); gateOpen = false;
                        mode = COMMAND; finishCommand = false;
                        lastMode = COMMAND; pcm.reset(); loud = 0; quiet = 0; frames = 0; voiced = 0; lastPartial = ""; offlineText.setLength(0);
                        if (cmdRec != null) cmdRec.reset();
                        preroll(pcm, PREROLL_WAKE);
                        // "Aura wie spät ist es" in one breath: the command may already be (partly) in the pre-roll.
                        // If the last 600 ms before the detector fired had speech, treat the user as mid-sentence.
                        int talk = recentVoiceFrames(30, Math.max(noise * 3.0, 160));
                        speaking = moreWords || talk >= 6;
                        voiced = talk;
                        Log.i("Aura", "wake → command, recent voice frames=" + talk + " moreWords=" + moreWords);
                        l.onWake();
                    }
                }
            } else if (m == COMMAND) {
                writePcm(pcm, buf, n);
                frames++;
                if (cmdRec != null) {
                    System.arraycopy(buf, 0, chunk, chunkLen, n); chunkLen += n;
                    if (chunkLen >= FRAME * CHUNK) {
                        try {
                            String p;
                            if (cmdRec.acceptWaveForm(chunk, chunkLen)) {   // Vosk endpoint: text moves to getResult()
                                append(offlineText, text(cmdRec.getResult(), "text"));
                                p = offlineText.toString();
                            } else p = (offlineText + " " + text(cmdRec.getPartialResult(), "partial")).trim();
                            if (!p.equals(lastPartial)) { lastPartial = p; l.onPartial(p); }
                        } catch (Throwable ignored) {}
                        chunkLen = 0;
                    }
                }
                l.onLevel((float) Math.min(1.0, rms / 3000.0));
                // hysteresis on the gained signal: harder to start "speech", easier to stay in it
                double on = Math.max(noise * 3.0, 160), off = Math.max(noise * 1.8, 100);
                if (frames > 8) {   // ignore the first 160 ms (wake chime / tap noise)
                    if (rms > (speaking ? off : on)) { loud++; quiet = 0; if (loud >= 3) speaking = true; if (speaking) voiced++; }
                    else { loud = 0; quiet++; }
                }
                // short utterances get a longer grace pause ("Aura … [überlegt] … mach das Licht an")
                double pauseSec = voiced < FPS * 0.8 ? silenceSec + 0.6 : silenceSec;
                boolean done = finishCommand
                        || (speaking && quiet >= (int) (pauseSec * FPS))
                        || (!speaking && frames >= 6 * FPS)
                        || frames >= 15 * FPS;
                if (done) {
                    boolean got = speaking || (finishCommand && frames > 25);
                    String offline = "";
                    if (cmdRec != null && got) {
                        try {
                            if (chunkLen > 0 && cmdRec.acceptWaveForm(chunk, chunkLen)) append(offlineText, text(cmdRec.getResult(), "text"));
                            append(offlineText, text(cmdRec.getFinalResult(), "text"));
                            offline = offlineText.toString();
                        } catch (Throwable ignored) {}
                    }
                    chunkLen = 0;
                    Log.i("Aura", String.format(Locale.US, "cmd %.1fs voiced=%.1fs noise=%d gain=%.1f speaking=%b offline=%s",
                            frames / (double) FPS, voiced / (double) FPS, (int) noise, gain, speaking, offline));
                    mode = IDLE; lastMode = IDLE;
                    l.onLevel(0);
                    byte[] wav = got ? wav(prepare(pcm.toByteArray(), noise)) : null;
                    if (wav != null) saveDebug(wav);
                    l.onCommand(wav, offline);
                }
            }

            long now = System.currentTimeMillis();
            if (now - statAt > 60_000) {
                Log.i("Aura", String.format(Locale.US, "mic: noiseRaw=%.1f gain=%.1f peak=%d backlog=%d dropped=%d vosk=%.0f%% realtime",
                        noiseRaw, gain, (int) peakRms, maxBacklog, dropped,
                        statFrames == 0 ? 0 : 100.0 * voskNanos / 1e9 / (statFrames / (double) FPS)));
                statAt = now; maxBacklog = 0; dropped = 0; voskNanos = 0; statFrames = 0; peakRms = 0;
            }
        }
    }

    private static void applyGain(short[] s, double g) {
        if (g <= 1.01) return;
        for (int i = 0; i < s.length; i++) {
            double v = s[i] * g, a = Math.abs(v);
            if (a > 20000) v = Math.signum(v) * (20000 + 12700 * Math.tanh((a - 20000) / 12700));   // soft limiter, no hard clipping
            s[i] = (short) Math.round(v);
        }
    }

    /** Last command as heard (after cleanup), for debugging: adb pull …/files/last_command.wav */
    private void saveDebug(byte[] wav) {
        if (debugDir == null) return;
        try (FileOutputStream o = new FileOutputStream(new File(debugDir, "last_command.wav"))) { o.write(wav); }
        catch (Exception ignored) {}
    }

    /** Number of 20 ms frames among the last {@code frames} in the ring that are louder than {@code thr}. */
    private int recentVoiceFrames(int frames, double thr) {
        int count = 0;
        for (int f = 1; f <= frames; f++) {
            int start = (ringPos - f * FRAME + RING * 2) % RING;
            double sum = 0;
            for (int i = 0; i < FRAME; i++) { double v = ring[(start + i) % RING]; sum += v * v; }
            if (Math.sqrt(sum / FRAME) > thr) count++;
        }
        return count;
    }

    /** Copy the last {@code samples} of mic history into the command buffer (and the live recogniser). */
    private void preroll(ByteArrayOutputStream pcm, int samples) {
        samples = Math.min(samples, RING);
        short[] s = new short[samples];
        int start = (ringPos - samples + RING) % RING;
        for (int i = 0; i < samples; i++) s[i] = ring[(start + i) % RING];
        writePcm(pcm, s, samples);
        if (cmdRec != null) try { if (cmdRec.acceptWaveForm(s, samples)) append(offlineText, text(cmdRec.getResult(), "text")); } catch (Throwable ignored) {}
    }

    private static void writePcm(ByteArrayOutputStream o, short[] s, int n) {
        byte[] b = new byte[n * 2];
        for (int i = 0; i < n; i++) { b[i * 2] = (byte) s[i]; b[i * 2 + 1] = (byte) (s[i] >> 8); }
        o.write(b, 0, b.length);
    }

    /**
     * Make the recording easy to transcribe: remove DC + rumble (high-pass ~100 Hz),
     * trim long silence at both ends (keeping some padding) and normalise the level.
     */
    static byte[] prepare(byte[] raw, double noiseFloor) {
        int n = raw.length / 2;
        if (n < FRAME * 5) return raw;
        float[] x = new float[n];
        for (int i = 0; i < n; i++) x[i] = (short) ((raw[i * 2] & 0xff) | (raw[i * 2 + 1] << 8));

        float a = (float) (1.0 / (1.0 + 2 * Math.PI * 100 / RATE)), prevX = x[0], prevY = 0;
        for (int i = 0; i < n; i++) { float y = a * (prevY + x[i] - prevX); prevX = x[i]; prevY = y; x[i] = y; }

        double thr = Math.max(noiseFloor * 2.2, 120);
        int frames = n / FRAME, first = -1, last = -1;
        for (int f = 0; f < frames; f++) {
            double s = 0;
            for (int i = f * FRAME; i < (f + 1) * FRAME; i++) s += x[i] * x[i];
            if (Math.sqrt(s / FRAME) > thr) { if (first < 0) first = f; last = f; }
        }
        int from = 0, to = n;
        if (first >= 0) {
            from = Math.max(0, (first - 15) * FRAME);           // keep 300 ms before
            to = Math.min(n, (last + 1 + 20) * FRAME);           // keep 400 ms after
        }

        float peak = 1;
        for (int i = from; i < to; i++) peak = Math.max(peak, Math.abs(x[i]));
        float g = Math.min(6f, 26000f / peak);

        byte[] out = new byte[(to - from) * 2];
        for (int i = from; i < to; i++) {
            int v = Math.round(x[i] * g);
            if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
            out[(i - from) * 2] = (byte) v; out[(i - from) * 2 + 1] = (byte) (v >> 8);
        }
        return out;
    }

    private static void append(StringBuilder sb, String t) {
        if (t.isEmpty()) return;
        if (sb.length() > 0) sb.append(' ');
        sb.append(t);
    }

    private static String text(String json, String key) {
        try { return new JSONObject(json).optString(key, "").replace("[unk]", "").trim(); }
        catch (Exception e) { return ""; }
    }

    private boolean heardWake(String json, String key) {
        String t = text(json, key).toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return false;
        String padded = " " + t + " ";
        for (String w : wakeWords) if (padded.contains(" " + w + " ")) {
            Log.i("Aura", "wake (" + key + "): " + t);
            return true;
        }
        return false;
    }

    /** True if the wake result already holds words after the wake word (the user didn't pause). */
    private boolean wordsAfterWake(String json, String key) {
        String t = " " + text(json, key).toLowerCase(Locale.ROOT) + " ";
        for (String w : wakeWords) {
            int i = t.lastIndexOf(" " + w + " ");
            if (i >= 0 && t.substring(i + w.length() + 2).trim().length() > 0) return true;
        }
        return false;
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }

    static byte[] wav(byte[] pcm) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(pcm.length + 44);
        writeStr(o, "RIFF"); writeInt(o, 36 + pcm.length); writeStr(o, "WAVE");
        writeStr(o, "fmt "); writeInt(o, 16); writeShort(o, 1); writeShort(o, 1);
        writeInt(o, RATE); writeInt(o, RATE * 2); writeShort(o, 2); writeShort(o, 16);
        writeStr(o, "data"); writeInt(o, pcm.length);
        o.write(pcm, 0, pcm.length);
        return o.toByteArray();
    }
    private static void writeStr(ByteArrayOutputStream o, String s) { for (char c : s.toCharArray()) o.write(c); }
    private static void writeInt(ByteArrayOutputStream o, int v) { o.write(v); o.write(v >> 8); o.write(v >> 16); o.write(v >> 24); }
    private static void writeShort(ByteArrayOutputStream o, int v) { o.write(v); o.write(v >> 8); }

    static List<String> parseWords(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i, "").toLowerCase(Locale.ROOT).trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }
}
