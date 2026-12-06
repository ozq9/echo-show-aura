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
    static volatile String windowsBase;       // the Windows helper (set by PcFeed), for things only Windows can do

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

    /** Wake-on-LAN: magic packet (6x FF + 16x MAC) as UDP broadcast, to every MAC in pc_mac. */
    static String wake(Config cfg) {
        if (cfg.pcMac == null || cfg.pcMac.trim().isEmpty()) return "error: Wake-on-LAN is not set up (pc_mac missing in config)";
        int sent = 0;
        try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
            s.setBroadcast(true);
            for (String m : cfg.pcMac.split("\\s*,\\s*")) {
                String hex = m.replaceAll("[^0-9A-Fa-f]", "");
                if (hex.length() != 12) continue;
                byte[] mac = new byte[6];
                for (int i = 0; i < 6; i++) mac[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
                byte[] p = new byte[102];
                for (int i = 0; i < 6; i++) p[i] = (byte) 0xff;
                for (int i = 0; i < 16; i++) System.arraycopy(mac, 0, p, 6 + i * 6, 6);
                for (String ip : new String[]{"255.255.255.255", subnetBroadcast()})
                    for (int port : new int[]{9, 7})
                        for (int rep = 0; rep < 3; rep++)
                            s.send(new java.net.DatagramPacket(p, p.length, java.net.InetAddress.getByName(ip), port));
                sent++;
            }
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
        return sent == 0 ? "error: pc_mac has no valid MAC address" : "{\"ok\":true,\"done\":\"wake signal sent, the PC needs a few seconds to start\"}";
    }

    private static String subnetBroadcast() {
        try {
            for (java.net.NetworkInterface n : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()))
                for (java.net.InterfaceAddress a : n.getInterfaceAddresses())
                    if (a.getBroadcast() != null && !n.isLoopback()) return a.getBroadcast().getHostAddress();
        } catch (Exception ignored) {}
        return "255.255.255.255";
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

    /** Like call(), but only to the Windows helper (e.g. putting a program on the Echo monitor). */
    static String callWindows(Config cfg, String path, JSONObject body) {
        String base = windowsBase;
        if (base == null) return "error: the Windows PC is not reachable";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + path).openConnection();
            c.setConnectTimeout(2500); c.setReadTimeout(30000);
            c.setRequestProperty("X-Aura-Key", cfg.pcKey);
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            String r = new String(bytes(c), StandardCharsets.UTF_8);
            return new JSONObject(r).optBoolean("ok") ? r : "error: " + r;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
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
