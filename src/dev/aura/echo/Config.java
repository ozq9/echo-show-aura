package dev.aura.echo;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;

/** Settings live in /sdcard/Android/data/dev.aura.echo/files/config.json (pushed over adb), so keys never sit inside the APK. */
final class Config {
    String nvidiaKey = "";
    String fishKey = "";
    String chatModel = "nvidia/nemotron-3.5-super-vl-120b-a12b";
    String asrModel = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning";
    String fishModel = "s2.1-pro-free";
    String fishVoice = "88b18e0d81474a0ca08e2ea6f9df5ff4";   // Fish Audio voice id ("Christa deutsch"); "" = default voice
    double fishTemperature = 0.5;   // lower = steadier, more consistent delivery
    String pcUrl = "";              // AuraPC helper, e.g. "http://192.168.178.111:8765" (comma-separated candidates allowed)
    String pcMac = "";              // MAC address(es) of the PC(s) for Wake-on-LAN, comma-separated
    String pcKey = "";              // the key from AuraPC/aura_pc.json
    boolean englishTags = true;     // LLM marks English words with <en>…</en>; Fish gets an inline "say this in English" cue
    String lang = "de";             // UI / news / weather / wikipedia language
    String sttLanguage = "de";      // speech-to-text language: "de", "en", ... or "auto"
    java.util.List<String> wakeWords = java.util.Arrays.asList("aura", "hey aura", "hallo aura");
    String wakeModel = "vosk-de";   // folder inside the app files dir
    boolean wakeChime = true;
    String name = "Aura";
    String location = "";           // e.g. "Berlin, Germany" – helps the model with local answers
    String extraPrompt = "";        // appended to the system prompt
    double silenceSec = 0.8;        // pause that ends an utterance
    boolean followUp = true;        // keep listening after a question
    boolean audioEffects = true;    // platform noise suppression / echo cancel / AGC on the mic
    boolean liveTranscript = false; // offline Vosk transcript while you talk (+ fallback). Costs CPU/RAM on the Echo; German small model is weak
    String sttKey = "";             // key for an OpenAI-compatible Whisper endpoint (Groq is free) – much better German
    String sttUrl = "https://api.groq.com/openai/v1/audio/transcriptions";
    String sttModel = "whisper-large-v3";
    String sttHints = "";           // extra words/names the speech-to-text should expect, comma separated
    String error = null;

    static Config load(Context c) {
        Config cfg = new Config();
        try {
            File f = new File(c.getExternalFilesDir(null), "config.json");
            if (!f.exists()) { cfg.error = "No config at " + f.getAbsolutePath(); return cfg; }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] b = new byte[4096]; int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            }
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            cfg.nvidiaKey = j.optString("nvidia_key", cfg.nvidiaKey);
            cfg.fishKey = j.optString("fish_key", cfg.fishKey);
            cfg.chatModel = j.optString("chat_model", cfg.chatModel);
            cfg.asrModel = j.optString("asr_model", cfg.asrModel);
            cfg.fishModel = j.optString("fish_model", cfg.fishModel);
            cfg.fishVoice = j.optString("fish_voice", cfg.fishVoice);
            cfg.fishTemperature = j.optDouble("fish_temperature", cfg.fishTemperature);
            cfg.englishTags = j.optBoolean("english_tags", cfg.englishTags);
            cfg.pcUrl = j.optString("pc_url", cfg.pcUrl);
            cfg.pcKey = j.optString("pc_key", cfg.pcKey);
            cfg.pcMac = j.optString("pc_mac", cfg.pcMac);
            cfg.lang = j.optString("lang", cfg.lang);
            cfg.sttLanguage = j.optString("stt_language", cfg.sttLanguage);
            if (j.has("wake_words")) cfg.wakeWords = AudioEngine.parseWords(j.optJSONArray("wake_words"));
            cfg.wakeModel = j.optString("wake_model", cfg.wakeModel);
            cfg.wakeChime = j.optBoolean("wake_chime", cfg.wakeChime);
            cfg.name = j.optString("name", cfg.name);
            cfg.location = j.optString("location", cfg.location);
            cfg.extraPrompt = j.optString("extra_prompt", cfg.extraPrompt);
            cfg.silenceSec = j.optDouble("silence_sec", cfg.silenceSec);
            cfg.followUp = j.optBoolean("follow_up", cfg.followUp);
            cfg.audioEffects = j.optBoolean("audio_effects", cfg.audioEffects);
            cfg.liveTranscript = j.optBoolean("live_transcript", cfg.liveTranscript);
            cfg.sttHints = j.optString("stt_hints", cfg.sttHints);
            cfg.sttKey = j.optString("stt_key", cfg.sttKey);
            cfg.sttUrl = j.optString("stt_url", cfg.sttUrl);
            cfg.sttModel = j.optString("stt_model", cfg.sttModel);
            if (cfg.nvidiaKey.isEmpty()) cfg.error = "nvidia_key missing in config.json";
        } catch (Exception e) {
            cfg.error = "Config error: " + e.getMessage();
        }
        return cfg;
    }
}
