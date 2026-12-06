package dev.aura.echo;

import android.text.Html;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Everything the assistant can do besides talking: internet lookups, device control and on-screen cards. */
final class Tools {

    /** Something to put on the screen. */
    static final class Card {
        String title = "", subtitle = "", big = "", icon = "", body = "", imageUrl = "";
        final List<String[]> rows = new ArrayList<>();   // {left, right}
    }

    interface Host {
        void showCard(Card c);
        void setTimer(long seconds, String label);
        void setAlarm(long atMillis, String label);
        String timersSummary();
        void cancelTimer();
        void setVolume(int level0to10);
        void status(String text);
        Music music();
        void showPlayer();
    }

    private static final String UA = "Mozilla/5.0 (Linux; Android 7.1.2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    private final Config cfg;
    private final Host host;

    Tools(android.content.Context ctx, Config cfg, Host host) {
        this.cfg = cfg; this.host = host;
    }

    // ------------------------------------------------------------------ schema

    static JSONArray schema() {
        JSONArray a = new JSONArray();
        try {
            a.put(fn("web_search", "Search the internet. Use for anything current (news, prices, sports, events, opening hours, people, products) or facts you are not sure about.",
                    props("query", "string", "search query, in the best language for the topic"), "query"));
            a.put(fn("open_page", "Read the text of a web page (e.g. a result from web_search) to get details.",
                    props("url", "string", "full URL"), "url"));
            JSONObject w = props("place", "string", "city or place; omit for the user's home location");
            w.getJSONObject("properties").put("days", new JSONObject().put("type", "integer").put("description", "forecast days 1-7, default 3"));
            a.put(fn("get_weather", "Current weather and daily forecast. Shows a weather card on screen.", w));
            JSONObject n = props("topic", "string", "optional topic or search term; omit for top headlines");
            a.put(fn("get_news", "Latest news headlines. Shows them on screen.", n));
            a.put(fn("wikipedia", "Look up a person, place, thing or concept on Wikipedia. Shows a card with picture on screen.",
                    props("query", "string", "what to look up"), "query"));
            JSONObject t = props("seconds", "integer", "duration in seconds");
            t.getJSONObject("properties").put("label", new JSONObject().put("type", "string").put("description", "short name, e.g. Pasta"));
            a.put(fn("set_timer", "Start a countdown timer.", t, "seconds"));
            JSONObject al = props("time", "string", "clock time in 24h format HH:mm, e.g. 07:00 or 18:30");
            al.getJSONObject("properties").put("label", new JSONObject().put("type", "string").put("description", "short name, e.g. Aufstehen"));
            a.put(fn("set_alarm", "Set an alarm for a clock time (the next time it occurs, today or tomorrow). For 'Wecker um 7 Uhr', 'weck mich um 6:30'.", al, "time"));
            a.put(fn("list_timers", "List the timers and alarms that are set.", new JSONObject().put("type", "object").put("properties", new JSONObject())));
            a.put(fn("cancel_timer", "Cancel all timers and alarms, or stop a ringing alarm.", new JSONObject().put("type", "object").put("properties", new JSONObject())));
            a.put(fn("set_volume", "Set speaker volume.", props("level", "integer", "0 (mute) to 10 (max)"), "level"));
            JSONObject card = new JSONObject().put("type", "object").put("properties", new JSONObject()
                    .put("title", new JSONObject().put("type", "string"))
                    .put("subtitle", new JSONObject().put("type", "string"))
                    .put("big", new JSONObject().put("type", "string").put("description", "one big highlighted value, e.g. '42 €' or '3:15'"))
                    .put("rows", new JSONObject().put("type", "array").put("description", "list lines; use 'left | right' to show a value on the right")
                            .put("items", new JSONObject().put("type", "string")))
                    .put("text", new JSONObject().put("type", "string").put("description", "short paragraph"))
                    .put("image_url", new JSONObject().put("type", "string")))
                    .put("required", new JSONArray().put("title"));
            a.put(fn("show_card", "Show information on the display: lists, steps, recipes, comparisons, numbers, results. Use it whenever seeing it helps; keep the spoken answer short then.", card));

            JSONObject mc = new JSONObject().put("type", "object").put("properties", new JSONObject()
                    .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray().put("play").put("pause").put("toggle").put("next").put("previous")
                            .put("louder").put("quieter").put("output_echo").put("output_pc"))
                            .put("description", "louder/quieter change the music volume where it plays; output_echo moves the sound to this display, output_pc back to the PC speakers")))
                    .put("required", new JSONArray().put("action"));
            a.put(fn("music_control", "Control the music playing on the user's PC (Spotify or any player, via Windows media controls) and choose where it is heard. play starts Spotify on the PC if nothing is open. Shows the player on screen.", mc));
            a.put(fn("music_status", "What is playing on the PC right now, and whether it is heard on the PC or on this display.", new JSONObject().put("type", "object").put("properties", new JSONObject())));

            a.put(fn("pc_open_app", "Open a program on the user's Windows PC (e.g. Spotify, Discord, Valorant, Calculator, Notepad, Settings, File Explorer). Windows is in English: prefer the English program name.",
                    props("name", "string", "program name"), "name"));
            a.getJSONObject(a.length() - 1).getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
                    .put("on_echo", new JSONObject().put("type", "boolean").put("description",
                            "true when the user wants it on THIS display / 'your screen' / 'on the Echo' / 'zeig mir X': the program's window is moved onto the Echo's screen"));
            a.put(fn("pc_open_url", "Open a website in the browser on the user's PC.", props("url", "string", "full URL, e.g. https://www.youtube.com/results?search_query=..."), "url"));
            JSONObject pv = new JSONObject().put("type", "object").put("properties", new JSONObject()
                    .put("level", new JSONObject().put("type", "integer").put("description", "0-100"))
                    .put("change", new JSONObject().put("type", "integer").put("description", "relative change, e.g. 10 or -10"))
                    .put("mute", new JSONObject().put("type", "boolean").put("description", "true toggles mute")));
            a.put(fn("pc_volume", "Set the PC's system volume (not the Echo's). Give exactly one of level, change, mute.", pv));
            a.put(fn("pc_power", "Lock the PC screen, put the PC to sleep, or shut it down (shutdown only when the user clearly asks for it).", new JSONObject().put("type", "object").put("properties", new JSONObject()
                    .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray().put("lock").put("sleep").put("shutdown")))).put("required", new JSONArray().put("action"))));
            a.put(fn("pc_wake", "Wake the user's PC from sleep or switch it on (Wake-on-LAN). Use when the PC is off or asleep, or when the user asks to wake / turn on the PC.", new JSONObject().put("type", "object").put("properties", new JSONObject())));
        } catch (Exception ignored) {}
        return a;
    }

    private static JSONObject fn(String name, String desc, JSONObject params, String... required) throws Exception {
        if (required.length > 0) {
            JSONArray r = new JSONArray(); for (String s : required) r.put(s);
            params.put("required", r);
        }
        return new JSONObject().put("type", "function").put("function",
                new JSONObject().put("name", name).put("description", desc).put("parameters", params));
    }

    private static JSONObject props(String name, String type, String desc) throws Exception {
        return new JSONObject().put("type", "object").put("properties",
                new JSONObject().put(name, new JSONObject().put("type", type).put("description", desc)));
    }

    // ------------------------------------------------------------------ dispatch

    String run(String name, String argsJson) {
        try {
            JSONObject a = argsJson == null || argsJson.trim().isEmpty() ? new JSONObject() : new JSONObject(argsJson);
            switch (name) {
                case "web_search": host.status("Suche im Web…"); return webSearch(a.optString("query"));
                case "open_page": host.status("Lese Seite…"); return openPage(a.optString("url"));
                case "get_weather": host.status("Wetter…"); return weather(a.optString("place", ""), a.optInt("days", 3));
                case "get_news": host.status("Nachrichten…"); return news(a.optString("topic", ""));
                case "wikipedia": host.status("Wikipedia…"); return wikipedia(a.optString("query"));
                case "set_timer": {
                    long s = a.optLong("seconds", 0);
                    if (s <= 0) return "error: seconds must be > 0";
                    host.setTimer(s, a.optString("label", ""));
                    return "timer started for " + s + " seconds";
                }
                case "set_alarm": {
                    java.util.regex.Matcher tm = Pattern.compile("(\\d{1,2})\\s*[:.hH]?\\s*(\\d{2})?").matcher(a.optString("time", ""));
                    if (!tm.find()) return "error: time must look like 07:30";
                    int hh = Integer.parseInt(tm.group(1)), mm = tm.group(2) == null ? 0 : Integer.parseInt(tm.group(2));
                    if (hh > 23 || mm > 59) return "error: invalid time";
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.set(java.util.Calendar.HOUR_OF_DAY, hh); c.set(java.util.Calendar.MINUTE, mm);
                    c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0);
                    if (c.getTimeInMillis() <= System.currentTimeMillis() + 1000) c.add(java.util.Calendar.DAY_OF_YEAR, 1);
                    host.setAlarm(c.getTimeInMillis(), a.optString("label", ""));
                    long mins = (c.getTimeInMillis() - System.currentTimeMillis()) / 60000;
                    return String.format(Locale.US, "alarm set for %02d:%02d (in %d h %d min)", hh, mm, mins / 60, mins % 60);
                }
                case "list_timers": return host.timersSummary();
                case "cancel_timer": host.cancelTimer(); return "all timers and alarms cancelled";
                case "set_volume": host.setVolume(a.optInt("level", 5)); return "volume set";
                case "show_card": {
                    Card c = new Card();
                    c.title = a.optString("title", ""); c.subtitle = a.optString("subtitle", "");
                    c.big = a.optString("big", ""); c.body = a.optString("text", ""); c.imageUrl = a.optString("image_url", "");
                    JSONArray rows = a.optJSONArray("rows");
                    if (rows == null && !a.optString("rows", "").isEmpty()) {   // model sometimes sends one string
                        rows = new JSONArray();
                        for (String part : a.optString("rows").split("\\s*(\\n|;|•)\\s*")) if (!part.trim().isEmpty()) rows.put(part.trim());
                    }
                    if (rows != null) for (int i = 0; i < rows.length() && i < 12; i++) {
                        String r = rows.optString(i, "");
                        int p = r.lastIndexOf(" | ");
                        c.rows.add(p > 0 ? new String[]{r.substring(0, p), r.substring(p + 3)} : new String[]{r, ""});
                    }
                    host.showCard(c);
                    return "shown on screen";
                }
                case "music_control": {
                    host.status("Musik…");
                    String r = host.music().command(a.optString("action", "toggle"));
                    if (!r.startsWith("error")) host.showPlayer();
                    return r;
                }
                case "music_status": host.showPlayer(); return host.music().status();
                case "pc_open_app": host.status("PC…");
                    if (a.optBoolean("on_echo", false)) return Pc.callWindows(cfg, "/open", new JSONObject().put("name", a.optString("name")).put("screen", "echo"));
                    return pcOpen(a.optString("name"));
                case "pc_open_url": host.status("PC…"); return pc("/url", new JSONObject().put("url", a.optString("url")));
                case "pc_volume": {
                    JSONObject b = new JSONObject();
                    if (a.has("mute")) b.put("mute", true); else if (a.has("change")) b.put("change", a.optInt("change")); else b.put("level", a.optInt("level", 50));
                    return pc("/volume", b);
                }
                case "pc_wake": host.status("PC…"); return Pc.wake(cfg);
                case "pc_power": return pc("/power", new JSONObject().put("action", a.optString("action")));
                default: return "error: unknown tool " + name;
            }
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    // ------------------------------------------------------------------ PC helper (AuraPC on the Windows PC)

    String pcOpen(String app) {
        try { return pc("/open", new JSONObject().put("name", app)); } catch (Exception e) { return "error: " + e.getMessage(); }
    }

    /** POST to the PC helper (AuraPC). */
    private String pc(String path, JSONObject body) { return Pc.call(cfg, path, body); }

    // ------------------------------------------------------------------ internet

    private String webSearch(String q) throws Exception {
        String html = http("https://html.duckduckgo.com/html/?q=" + enc(q) + "&kl=" + (cfg.lang.equals("de") ? "de-de" : "us-en"));
        Matcher m = Pattern.compile("<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?class=\"result__snippet\"[^>]*>(.*?)</a>",
                Pattern.DOTALL).matcher(html);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (m.find() && n < 6) {
            String url = m.group(1);
            int u = url.indexOf("uddg=");
            if (u >= 0) { url = URLDecoder.decode(url.substring(u + 5).split("&")[0], "UTF-8"); }
            if (url.contains("duckduckgo.com/y.js")) continue;   // ads
            sb.append(++n).append(". ").append(text(m.group(2))).append("\n   ").append(text(m.group(3))).append("\n   ").append(url).append("\n");
        }
        return n == 0 ? "no results" : sb.toString();
    }

    private String openPage(String url) throws Exception {
        String html = http(url);
        html = html.replaceAll("(?is)<(script|style|noscript|svg|nav|footer|header)[^>]*>.*?</\\1>", " ");
        String t = text(html).replaceAll("\\s{2,}", " ").trim();
        return t.length() > 5000 ? t.substring(0, 5000) + " …" : t;
    }

    private String weather(String place, int days) throws Exception {
        if (place.isEmpty()) place = cfg.location;
        if (place.isEmpty()) return "error: no place given and no home location configured; ask the user where";
        days = Math.max(1, Math.min(7, days));
        JSONObject g = geocode(place);
        if (g == null) return "error: place not found";
        String name = g.optString("name");
        JSONObject w = new JSONObject(http("https://api.open-meteo.com/v1/forecast?latitude=" + g.getDouble("latitude") + "&longitude=" + g.getDouble("longitude")
                + "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m,relative_humidity_2m"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
                + "&timezone=auto&forecast_days=" + Math.max(days, 3)));
        JSONObject cur = w.getJSONObject("current");
        JSONObject d = w.getJSONObject("daily");
        Card c = new Card();
        c.title = name; c.subtitle = wxText(cur.optInt("weather_code"));
        c.big = Math.round(cur.optDouble("temperature_2m")) + "°";
        c.icon = wxIcon(cur.optInt("weather_code"));
        StringBuilder sb = new StringBuilder("weather in " + name + " now: " + cur.optDouble("temperature_2m") + "°C, feels like "
                + cur.optDouble("apparent_temperature") + "°C, " + wxText(cur.optInt("weather_code")) + ", wind " + cur.optDouble("wind_speed_10m")
                + " km/h, humidity " + cur.optInt("relative_humidity_2m") + "%.\nforecast:\n");
        JSONArray time = d.getJSONArray("time");
        for (int i = 0; i < time.length() && i < Math.max(days, 3); i++) {
            String day = dayName(time.getString(i), i);
            int code = d.getJSONArray("weather_code").optInt(i);
            long hi = Math.round(d.getJSONArray("temperature_2m_max").optDouble(i)), lo = Math.round(d.getJSONArray("temperature_2m_min").optDouble(i));
            int rain = d.getJSONArray("precipitation_probability_max").optInt(i);
            if (i < days) sb.append(day).append(": ").append(wxText(code)).append(", ").append(lo).append(" to ").append(hi).append("°C, rain chance ").append(rain).append("%\n");
            c.rows.add(new String[]{wxIcon(code) + "  " + day, hi + "° / " + lo + "°" + (rain >= 30 ? "   💧" + rain + "%" : "")});
        }
        host.showCard(c);
        return sb.toString();
    }

    /**
     * "Meckenheim, Nordrhein-Westfalen" → the right Meckenheim: the part after the comma must match the
     * region/district/country; without a hint the biggest town wins. A bare name that equals the home
     * location's name resolves to the home location.
     */
    private JSONObject geocode(String place) throws Exception {
        String[] parts = place.split(",", 2);
        String name = parts[0].trim();
        String hint = parts.length > 1 ? parts[1].trim().toLowerCase(Locale.ROOT) : "";
        if (hint.isEmpty() && !cfg.location.isEmpty()) {
            String[] home = cfg.location.split(",", 2);
            if (home[0].trim().equalsIgnoreCase(name) && home.length > 1) hint = home[1].trim().toLowerCase(Locale.ROOT);
        }
        JSONArray res = new JSONObject(http("https://geocoding-api.open-meteo.com/v1/search?count=10&language=" + cfg.lang + "&name=" + enc(name))).optJSONArray("results");
        if (res == null || res.length() == 0) return null;
        JSONObject best = null;
        for (int i = 0; i < res.length(); i++) {
            JSONObject r = res.getJSONObject(i);
            String where = (r.optString("admin1") + " " + r.optString("admin2") + " " + r.optString("admin3") + " " + r.optString("country")).toLowerCase(Locale.ROOT);
            if (!hint.isEmpty() && where.contains(hint)) return r;
            if (best == null || r.optLong("population", 0) > best.optLong("population", 0)) best = r;
        }
        return best;
    }

    /** Compact current weather for the idle screen, e.g. "☀️ 18° Lisboa"; null on failure. */
    String ambientWeather() {
        try {
            if (cfg.location.isEmpty()) return null;
            JSONObject g = geocode(cfg.location);
            if (g == null) return null;
            JSONObject cur = new JSONObject(http("https://api.open-meteo.com/v1/forecast?latitude=" + g.getDouble("latitude") + "&longitude=" + g.getDouble("longitude")
                    + "&current=temperature_2m,weather_code&timezone=auto")).getJSONObject("current");
            return wxIcon(cur.optInt("weather_code")) + "  " + Math.round(cur.optDouble("temperature_2m")) + "°  " + g.optString("name");
        } catch (Exception e) { return null; }
    }

    private String news(String topic) throws Exception {
        if (topic.trim().toLowerCase(Locale.ROOT).matches("(top|top news|headlines|schlagzeilen|nachrichten|news|aktuell|aktuelles|neues|allgemein|general|latest|today|heute)?( news| nachrichten)?")) topic = "";
        String hl = cfg.lang.equals("de") ? "hl=de&gl=DE&ceid=DE:de" : "hl=en-US&gl=US&ceid=US:en";
        String url = topic.isEmpty() ? "https://news.google.com/rss?" + hl : "https://news.google.com/rss/search?q=" + enc(topic) + "&" + hl;
        String xml = http(url);
        Matcher m = Pattern.compile("<item>.*?<title>(.*?)</title>.*?<pubDate>(.*?)</pubDate>.*?(?:<source[^>]*>(.*?)</source>)?.*?</item>", Pattern.DOTALL).matcher(xml);
        Card c = new Card();
        c.title = topic.isEmpty() ? (cfg.lang.equals("de") ? "Nachrichten" : "News") : topic;
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (m.find() && n < 8) {
            String title = text(m.group(1)), src = m.group(3) == null ? "" : text(m.group(3));
            if (!src.isEmpty() && title.endsWith(" - " + src)) title = title.substring(0, title.length() - src.length() - 3);
            sb.append("- ").append(title).append(src.isEmpty() ? "" : " (" + src + ")").append(", ").append(m.group(2)).append("\n");
            if (n < 6) c.rows.add(new String[]{title, src});
            n++;
        }
        if (n == 0) return "no news found";
        host.showCard(c);
        return sb.toString();
    }

    private String wikipedia(String q) throws Exception {
        String lang = cfg.lang;
        JSONArray s = new JSONArray(http("https://" + lang + ".wikipedia.org/w/api.php?action=opensearch&limit=1&format=json&search=" + enc(q)));
        JSONArray titles = s.optJSONArray(1);
        if (titles == null || titles.length() == 0) return "not found on wikipedia";
        String title = titles.getString(0);
        JSONObject p = new JSONObject(http("https://" + lang + ".wikipedia.org/api/rest_v1/page/summary/" + enc(title.replace(' ', '_')).replace("+", "%20")));
        Card c = new Card();
        c.title = p.optString("title", title);
        c.subtitle = p.optString("description", "");
        String extract = p.optString("extract", "");
        c.body = extract.length() > 420 ? extract.substring(0, extract.lastIndexOf(' ', 420)) + " …" : extract;
        JSONObject th = p.optJSONObject("thumbnail");
        if (th != null) c.imageUrl = th.optString("source", "");
        host.showCard(c);
        return c.title + ": " + extract;
    }

    // ------------------------------------------------------------------ helpers

    static String http(String url) throws Exception {
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(7000);
            c.setReadTimeout(10000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "de-DE,de;q=0.9,en;q=0.8");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code / 100 != 2) { c.disconnect(); throw new Exception("HTTP " + code); }
            Charset cs = StandardCharsets.UTF_8;
            String ct = c.getContentType();
            if (ct != null && ct.toLowerCase(Locale.ROOT).contains("charset=")) {
                try { cs = Charset.forName(ct.substring(ct.toLowerCase(Locale.ROOT).indexOf("charset=") + 8).replace("\"", "").trim()); } catch (Exception ignored) {}
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192]; int n, total = 0;
                while ((n = in.read(b)) > 0 && total < 1_500_000) { bo.write(b, 0, n); total += n; }
                return new String(bo.toByteArray(), cs);
            } finally { c.disconnect(); }
        }
        throw new Exception("too many redirects");
    }

    @SuppressWarnings("deprecation")
    static String text(String html) {
        return Html.fromHtml(html.replaceAll("(?s)<!\\[CDATA\\[(.*?)]]>", "$1")).toString().replace(' ', ' ').trim();
    }

    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }

    private String dayName(String iso, int i) {
        boolean de = cfg.lang.equals("de");
        if (i == 0) return de ? "Heute" : "Today";
        if (i == 1) return de ? "Morgen" : "Tomorrow";
        try {
            java.util.Date d = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso);
            return new java.text.SimpleDateFormat("EEEE", de ? Locale.GERMAN : Locale.ENGLISH).format(d);
        } catch (Exception e) { return iso; }
    }

    static String wxIcon(int c) {
        if (c == 0) return "☀️";
        if (c <= 2) return "🌤️";
        if (c == 3) return "☁️";
        if (c == 45 || c == 48) return "🌫️";
        if (c >= 51 && c <= 67) return "🌧️";
        if (c >= 71 && c <= 77) return "❄️";
        if (c >= 80 && c <= 82) return "🌦️";
        if (c >= 85 && c <= 86) return "🌨️";
        if (c >= 95) return "⛈️";
        return "🌡️";
    }

    private String wxText(int c) {
        boolean de = cfg.lang.equals("de");
        if (c == 0) return de ? "Klar" : "Clear";
        if (c <= 2) return de ? "Leicht bewölkt" : "Partly cloudy";
        if (c == 3) return de ? "Bedeckt" : "Overcast";
        if (c == 45 || c == 48) return de ? "Nebel" : "Fog";
        if (c >= 51 && c <= 57) return de ? "Nieselregen" : "Drizzle";
        if (c >= 61 && c <= 67) return de ? "Regen" : "Rain";
        if (c >= 71 && c <= 77) return de ? "Schnee" : "Snow";
        if (c >= 80 && c <= 82) return de ? "Regenschauer" : "Showers";
        if (c >= 85 && c <= 86) return de ? "Schneeschauer" : "Snow showers";
        if (c >= 95) return de ? "Gewitter" : "Thunderstorm";
        return "";
    }
}
