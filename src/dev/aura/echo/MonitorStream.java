package dev.aura.echo;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Shows the PC's Echo monitor: reads the helper's MJPEG stream (/screen) and hands every frame to the UI. */
final class MonitorStream {
    interface Sink { void frame(Bitmap b); void failed(String why); }

    private final Config cfg;
    private final String baseUrl;
    private final boolean mirror;
    private final Sink sink;
    private volatile boolean running = true;
    private volatile HttpURLConnection conn;

    MonitorStream(Config cfg, String baseUrl, boolean mirror, Sink sink) {
        this.cfg = cfg; this.baseUrl = baseUrl; this.mirror = mirror; this.sink = sink;
        Thread t = new Thread(this::run, "aura-monitor");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        HttpURLConnection c = conn;
        if (c != null) new Thread(c::disconnect).start();
    }

    private void run() {
        int failures = 0;
        while (running) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(baseUrl + "/screen" + (mirror ? "?mirror=1" : "")).openConnection();
                conn = c;
                c.setConnectTimeout(2500); c.setReadTimeout(8000);
                c.setRequestProperty("X-Aura-Key", cfg.pcKey);
                if (c.getResponseCode() != 200) throw new Exception("PC answered " + c.getResponseCode());
                InputStream in = new BufferedInputStream(c.getInputStream(), 1 << 16);
                failures = 0;
                while (running) {
                    int len = header(in);
                    if (len < 0) break;
                    byte[] jpg = new byte[len];
                    int off = 0;
                    while (off < len) { int n = in.read(jpg, off, len - off); if (n < 0) throw new Exception("stream ended"); off += n; }
                    Bitmap b = BitmapFactory.decodeByteArray(jpg, 0, len);
                    if (b != null && running) sink.frame(b);
                }
                c.disconnect();
            } catch (Exception e) {
                if (!running) return;
                if (++failures >= 3) { sink.failed(e.getMessage() == null ? "stream error" : e.getMessage()); return; }
                try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    /** Reads boundary + part headers, returns Content-Length (or -1 at the end of the stream). */
    private int header(InputStream in) throws Exception {
        int len = -1;
        while (true) {
            String line = readLine(in);
            if (line == null) return -1;
            if (line.isEmpty()) { if (len > 0) return len; continue; }
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) len = Integer.parseInt(line.substring(15).trim());
        }
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int ch;
        while ((ch = in.read()) >= 0) {
            if (ch == '\n') return bo.toString("ISO-8859-1").trim();
            bo.write(ch);
            if (bo.size() > 512) throw new Exception("bad stream");
        }
        return null;
    }
}
