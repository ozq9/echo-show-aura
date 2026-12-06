package dev.aura.echo;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Polls the PC helper every few seconds: new Windows notifications and whether a window sits on the Echo monitor.
 * Only a helper that reports os == "windows" counts; a Linux helper in pc_url is skipped.
 */
final class PcFeed {
    static final class Note {
        long id; String app = "", title = "", body = ""; long shownAt;
    }

    interface Listener {
        void onNotes(List<Note> fresh);
        /** available: a monitor is reserved for the Echo; occupied: a window is on it. */
        void onScreen(boolean available, boolean occupied);
        void onPcLost();
    }

    private volatile Config cfg;
    private final Listener listener;
    private volatile boolean running;
    private volatile String windowsUrl;
    private long last = -1;
    private boolean wasUp;

    PcFeed(Config cfg, Listener l) { this.cfg = cfg; this.listener = l; }

    void setConfig(Config c) { cfg = c; }
    /** Base URL of the Windows helper that answered last, or null. */
    String windowsUrl() { return windowsUrl; }

    void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::loop, "aura-feed");
        t.setDaemon(true);
        t.start();
    }

    void stop() { running = false; }

    private void loop() {
        while (running) {
            try {
                poll();
            } catch (Exception ignored) {}
            try { Thread.sleep(wasUp ? 2500 : 6000); } catch (InterruptedException e) { return; }
        }
    }

    private void poll() {
        Config c = cfg;
        if (!Pc.configured(c)) return;
        boolean up = false;
        for (String u : c.pcUrl.split("\\s*,\\s*")) {
            u = u.replaceAll("/+$", "");
            if (u.isEmpty()) continue;
            HttpURLConnection h = null;
            try {
                h = (HttpURLConnection) new URL(u + "/poll?after=" + last).openConnection();
                h.setConnectTimeout(1500); h.setReadTimeout(3000);
                h.setRequestProperty("X-Aura-Key", c.pcKey);
                if (h.getResponseCode() != 200) continue;
                JSONObject j = new JSONObject(new String(read(h.getInputStream()), StandardCharsets.UTF_8));
                if (!"windows".equals(j.optString("os"))) continue;
                windowsUrl = u;
                Pc.windowsBase = u;
                up = true;
                last = j.optLong("last", last);
                JSONArray arr = j.optJSONArray("notifications");
                if (arr != null && arr.length() > 0) {
                    List<Note> fresh = new ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        Note n = new Note();
                        n.id = o.optLong("id"); n.app = o.optString("app"); n.title = o.optString("title"); n.body = o.optString("body");
                        n.shownAt = System.currentTimeMillis();
                        fresh.add(n);
                    }
                    listener.onNotes(fresh);
                }
                JSONObject s = j.optJSONObject("screen");
                listener.onScreen(s != null && s.optBoolean("available"), s != null && s.optBoolean("occupied"));
                break;
            } catch (Exception ignored) {
            } finally {
                if (h != null) h.disconnect();
            }
        }
        if (!up) {
            windowsUrl = null;
            Pc.windowsBase = null;
            if (wasUp) listener.onPcLost();
            last = -1;   // the helper restarted or the PC slept: start fresh, never replay old notifications
        }
        wasUp = up;
    }

    private static byte[] read(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[4096]; int n;
        while ((n = in.read(b)) > 0 && bo.size() < 200_000) bo.write(b, 0, n);
        in.close();
        return bo.toByteArray();
    }
}
