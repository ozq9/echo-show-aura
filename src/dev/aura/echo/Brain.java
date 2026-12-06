package dev.aura.echo;

import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** NVIDIA API (OpenAI-compatible): speech-to-text via the omni model, answers + tool calls via a streaming chat model. */
final class Brain {
    private static final String URL_CHAT = "https://integrate.api.nvidia.com/v1/chat/completions";

    interface DeltaListener { void onDelta(String text); }

    static final class ToolCall {
        String id = "", name = "";
        final StringBuilder args = new StringBuilder();
    }

    static final class Result {
        final StringBuilder text = new StringBuilder();
        final List<ToolCall> calls = new ArrayList<>();
    }

    /** Junk an audio LLM sometimes returns instead of a transcript. */
    private static final java.util.regex.Pattern NO_SPEECH = java.util.regex.Pattern.compile(
            "(?iu)^\\W*(keine (verständliche )?sprache.*|kein(e)? (text|ton|audio).*|stille|\\(?stille\\)?|no (intelligible )?speech.*|silence|"
            + "\\[?(musik|music|geräusch\\w*|noise|unverständlich|inaudible|blank_audio)\\]?|untertitel.*|subtitles by.*|vielen dank fürs zuschauen\\W*|"
            + ".*im auftrag des (zdf|ard|wdr|swr|ndr|br).*|.*amara\\.org.*|copyright.*|tschüss\\W*|bis zum nächsten mal\\W*)\\W*$");

    /**
     * Speech-to-text. Whisper (any OpenAI-compatible /audio/transcriptions endpoint, e.g. Groq) when stt_key is set –
     * far better German than the omni LLM – otherwise / on failure the NVIDIA omni model.
     * @param context the assistant's last spoken line (helps with follow-up answers like "ja, den zweiten"), may be empty
     */
    static String transcribe(Config cfg, byte[] wav, String context) throws Exception {
        if (!cfg.sttKey.isEmpty()) {
            try { return transcribeWhisper(cfg, wav, context); }
            catch (Exception e) { android.util.Log.w("Aura", "whisper failed, using omni: " + e.getMessage()); }
        }
        return transcribeOmni(cfg, wav, context);
    }

    static String transcribeWhisper(Config cfg, byte[] wav, String context) throws Exception {
        String boundary = "aura" + System.nanoTime();
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(wav.length + 2048);
        String lang = cfg.sttLanguage.isEmpty() || "auto".equals(cfg.sttLanguage) ? null : cfg.sttLanguage;
        part(b, boundary, "model", cfg.sttModel);
        if (lang != null) part(b, boundary, "language", lang);
        part(b, boundary, "temperature", "0");
        part(b, boundary, "response_format", "verbose_json");
        part(b, boundary, "prompt", whisperPrompt(cfg, context));
        b.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"command.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        b.write(wav);
        b.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        byte[] body = b.toByteArray();

        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(cfg.sttUrl).openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(6000);
                c.setReadTimeout(15000);
                c.setDoOutput(true);
                c.setRequestProperty("Authorization", "Bearer " + cfg.sttKey);
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream o = c.getOutputStream()) { o.write(body); }
                String resp;
                try { resp = readAll(check(c)); } finally { c.disconnect(); }
                JSONObject j = new JSONObject(resp);
                // Whisper invents text on noise ("Vielen Dank.", subtitles credits): drop segments it thinks are silence
                JSONArray segs = j.optJSONArray("segments");
                if (segs != null && segs.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < segs.length(); i++) {
                        JSONObject s = segs.getJSONObject(i);
                        if (s.optDouble("no_speech_prob", 0) > 0.6 && s.optDouble("avg_logprob", 0) < -0.8) continue;
                        sb.append(s.optString("text", "")).append(' ');
                    }
                    return cleanTranscript(sb.toString());
                }
                return cleanTranscript(j.optString("text", ""));
            } catch (Exception e) {
                last = e;
                if (String.valueOf(e.getMessage()).startsWith("HTTP 4")) break;
            }
        }
        throw last;
    }

    private static void part(java.io.ByteArrayOutputStream b, String boundary, String name, String value) throws Exception {
        b.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Whisper's prompt is "previous text", not an instruction: a short, well-spelled German example
     * steers spelling, punctuation, numbers as digits and the names it should expect.
     */
    private static String whisperPrompt(Config cfg, String context) {
        String town = cfg.location.isEmpty() ? "Berlin" : cfg.location.split(",")[0].trim();
        StringBuilder p = new StringBuilder();
        if ("de".equals(cfg.sttLanguage)) {
            p.append(cfg.name).append(", wie wird das Wetter morgen in ").append(town).append("? ")
             .append("Stell einen Timer auf 5 Minuten. Was gibt's Neues? Spiel Musik von Spotify.");
            if (!cfg.sttHints.isEmpty()) p.append(" Namen: ").append(cfg.sttHints).append('.');
        } else {
            p.append(cfg.name).append(", what's the weather tomorrow in ").append(town).append("? Set a timer for 5 minutes.");
            if (!cfg.sttHints.isEmpty()) p.append(" Names: ").append(cfg.sttHints).append('.');
        }
        if (context != null && !context.isEmpty())
            p.append(' ').append(context.length() > 200 ? context.substring(context.length() - 200) : context);
        return p.toString();
    }

    static String transcribeOmni(Config cfg, byte[] wav, String context) throws Exception {
        JSONObject audio = new JSONObject()
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
                .put("format", "wav");
        JSONArray content = new JSONArray()
                .put(new JSONObject().put("type", "input_audio").put("input_audio", audio))
                .put(new JSONObject().put("type", "text").put("text", sttPrompt(cfg, context)));
        JSONObject body = new JSONObject()
                .put("model", cfg.asrModel)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content",
                                "You are a precise speech-to-text engine. You never answer, summarise or comment on the audio; you only write down the words that were spoken."))
                        .put(new JSONObject().put("role", "user").put("content", content)))
                .put("max_tokens", 200)
                .put("temperature", 0)
                .put("top_p", 1)
                .put("chat_template_kwargs", new JSONObject().put("enable_thinking", false));
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {   // one quick retry on network hiccups / 5xx
            try {
                HttpURLConnection c = post(URL_CHAT, cfg.nvidiaKey, body, null);
                String resp;
                try { resp = readAll(check(c)); } finally { c.disconnect(); }
                JSONObject msg = new JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message");
                String t = msg.isNull("content") ? "" : msg.optString("content", "");
                return cleanTranscript(t);
            } catch (Exception e) {
                last = e;
                String m = String.valueOf(e.getMessage());
                if (m.startsWith("HTTP 4")) break;   // bad key / request: retrying won't help
            }
        }
        throw last;
    }

    static String cleanTranscript(String t) {
        t = t.replaceAll("(?s)<think>.*?</think>", "").trim();
        t = t.replaceFirst("(?iu)^(transkription|transcription|transcript|text)\\s*:\\s*", "");
        t = t.replaceAll("[\\[(](musik|music|geräusch\\w*|noise|lacht|laughs|unverständlich|inaudible)[\\])]", " ");
        t = t.replaceAll("\\s+", " ").trim();
        if (t.length() > 1 && (t.startsWith("\"") || t.startsWith("„") || t.startsWith("“"))
                && (t.endsWith("\"") || t.endsWith("“") || t.endsWith("”"))) t = t.substring(1, t.length() - 1).trim();
        if (NO_SPEECH.matcher(t).matches()) return "";
        return t;
    }

    private static String sttPrompt(Config cfg, String context) {
        String hints = cfg.name + (cfg.location.isEmpty() ? "" : ", " + cfg.location) + (cfg.sttHints.isEmpty() ? "" : ", " + cfg.sttHints);
        String ctx = context == null || context.isEmpty() ? "" : (context.length() > 300 ? context.substring(context.length() - 300) : context);
        if ("de".equals(cfg.sttLanguage)) {
            return "Die Aufnahme ist gesprochenes Deutsch: ein Sprachbefehl oder eine Frage an den Sprachassistenten „" + cfg.name + "“ "
                    + "(Fernfeld-Mikrofon, evtl. Raumhall und Hintergrundgeräusche). "
                    + "Transkribiere wortgetreu auf Deutsch, mit korrekter Rechtschreibung, Groß-/Kleinschreibung, Umlauten und Satzzeichen. "
                    + "Zahlen, Uhrzeiten und Mengen als Ziffern (z. B. „5 Minuten“, „7:30 Uhr“). "
                    + "Englische Eigennamen, Marken und Fachbegriffe in ihrer üblichen Schreibweise. "
                    + "Mögliche Namen und Begriffe: " + hints + ". "
                    + (ctx.isEmpty() ? "" : "Zuletzt hat der Assistent gesagt: „" + ctx + "“ – die Aufnahme ist vermutlich eine Antwort darauf. ")
                    + "Übersetze nichts, beantworte nichts, ergänze nichts. Gib ausschließlich die Transkription aus. "
                    + "Wenn keine verständliche Sprache zu hören ist, gib eine leere Antwort aus.";
        }
        String lang = cfg.sttLanguage.isEmpty() || "auto".equals(cfg.sttLanguage) ? "its original language"
                : "language '" + cfg.sttLanguage + "'";
        return "The audio is a voice command or question to the voice assistant \"" + cfg.name + "\" (far-field mic, possible room echo and noise). "
                + "Transcribe it verbatim in " + lang + ", with correct spelling, capitalisation and punctuation; write numbers and times as digits. "
                + "Names and terms that may occur: " + hints + ". "
                + (ctx.isEmpty() ? "" : "The assistant last said: \"" + ctx + "\" – the audio is probably a reply to that. ")
                + "Do not translate, answer or add anything. Output only the transcript. If there is no intelligible speech, output an empty reply.";
    }

    /** One streamed model turn. Text deltas are pushed as they arrive; tool calls are collected. */
    static Result stream(Config cfg, JSONArray messages, JSONArray tools, boolean forceTool, AtomicBoolean cancel, DeltaListener dl) throws Exception {
        JSONObject body = new JSONObject()
                .put("model", cfg.chatModel)
                .put("messages", messages)
                .put("stream", true)
                .put("max_tokens", 700)
                .put("temperature", 0.5)
                .put("chat_template_kwargs", new JSONObject().put("enable_thinking", false));
        if (tools != null && tools.length() > 0) body.put("tools", tools).put("tool_choice", forceTool ? "required" : "auto");
        HttpURLConnection c = post(URL_CHAT, cfg.nvidiaKey, body, null);
        Result r = new Result();
        try (BufferedReader rd = new BufferedReader(new InputStreamReader(check(c), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rd.readLine()) != null) {
                if (cancel.get()) break;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.equals("[DONE]")) break;
                JSONArray ch = new JSONObject(data).optJSONArray("choices");
                if (ch == null || ch.length() == 0) continue;
                JSONObject delta = ch.getJSONObject(0).optJSONObject("delta");
                if (delta == null) continue;
                if (!delta.isNull("content")) {
                    String piece = delta.optString("content", "");
                    if (!piece.isEmpty()) { r.text.append(piece); dl.onDelta(piece); }
                }
                JSONArray tc = delta.optJSONArray("tool_calls");
                if (tc != null) for (int i = 0; i < tc.length(); i++) {
                    JSONObject t = tc.getJSONObject(i);
                    int idx = t.optInt("index", r.calls.size());
                    while (r.calls.size() <= idx) r.calls.add(new ToolCall());
                    ToolCall call = r.calls.get(idx);
                    if (t.has("id") && !t.isNull("id")) call.id = t.getString("id");
                    JSONObject fn = t.optJSONObject("function");
                    if (fn != null) {
                        if (fn.has("name") && !fn.isNull("name")) call.name += fn.getString("name");
                        if (fn.has("arguments") && !fn.isNull("arguments")) call.args.append(fn.getString("arguments"));
                    }
                }
            }
        } finally {
            c.disconnect();
        }
        return r;
    }

    static HttpURLConnection post(String url, String key, JSONObject body, String fishModel) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + key);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "*/*");
        if (fishModel != null) c.setRequestProperty("model", fishModel);
        byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(b.length);
        try (OutputStream o = c.getOutputStream()) { o.write(b); }
        return c;
    }

    static InputStream check(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        if (code / 100 != 2) {
            String err = c.getErrorStream() != null ? readAll(c.getErrorStream()) : "";
            throw new Exception("HTTP " + code + " " + (err.length() > 200 ? err.substring(0, 200) : err));
        }
        return c.getInputStream();
    }

    static String readAll(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] b = new char[4096]; int n;
            while ((n = r.read(b)) > 0) sb.append(b, 0, n);
        }
        return sb.toString();
    }
}
