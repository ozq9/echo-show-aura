package dev.aura.echo;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** HTTP to AuraPC on the Windows PC; pc_url may list several candidates ("http://a:8765, http://b:8765"). */
final class Pc {
    private Pc() {}

    private static volatile String working;   // the candidate that answered last

    static boolean configured(Config cfg) { return !cfg.pcUrl.isEmpty() && !cfg.pcKey.isEmpty(); }

    private static List<String> urls(Config cfg) {
        List<String> urls = new ArrayList<>();
        if (working != null && cfg.pcUrl.contains(working)) urls.add(working);
        for (String u : cfg.pcUrl.split("\\s*,\\s*")) {
            u = u.replaceAll("/+$", "");
            if (!u.isEmpty() && !urls.contains(u)) urls.add(u);
        }
        return urls;
    }

    /** Opens a connection to the first candidate that answers. Caller reads and disconnects. body == null: GET. */
    static HttpURLConnection open(Config cfg, String path, JSONObject body, int readTimeout) throws Exception {
        if (!configured(cfg)) throw new Exception("PC control is not set up (pc_url / pc_key missing)");
        Exception last = null;
        for (String u : urls(cfg)) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u + path).openConnection();
                c.setConnectTimeout(2500); c.setReadTimeout(readTimeout);
                c.setRequestProperty("X-Aura-Key", cfg.pcKey);
                if (body != null) {
                    c.setRequestMethod("POST"); c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    try (java.io.OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
                }
                int code = c.getResponseCode();
                working = u;
                if (code == 403) { c.disconnect(); throw new SecurityException("the PC refused the request (wrong pc_key)"); }
                return c;
            } catch (SecurityException e) {
                throw new Exception(e.getMessage());
            } catch (Exception e) {
                last = e;
                if (c != null) c.disconnect();
            }
        }
        throw new Exception("the PC is not reachable (off, asleep or AuraPC not running)" + (last == null ? "" : ": " + last.getMessage()));
    }

    static byte[] bytes(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192]; int n;
        while (in != null && (n = in.read(b)) > 0 && bo.size() < 4_000_000) bo.write(b, 0, n);
        if (in != null) in.close();
        return bo.toByteArray();
    }

    /** JSON request; returns the body, or "error: …" (never throws). */
    static String call(Config cfg, String path, JSONObject body) {
        HttpURLConnection c = null;
        try {
            c = open(cfg, path, body, 20000);
            String r = new String(bytes(c), StandardCharsets.UTF_8);
            return new JSONObject(r).optBoolean("ok") ? r : "error: " + r;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
