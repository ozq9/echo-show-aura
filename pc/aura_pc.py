"""
Aura PC helper: lets the Echo Show assistant open programs and websites, change the volume and
lock / sleep this PC. Only answers requests from the home network that carry the secret key.

Endpoints (POST, JSON body, header X-Aura-Key):
  /open    {"name": "spotify"}          start an installed program (Start menu apps, incl. Store apps)
  /url     {"url": "https://..."}       open a website in the default browser
  /volume  {"level": 0-100} | {"mute": true} | {"change": +10/-10}
  /power   {"action": "lock" | "sleep"}
  /ping    (GET)                        health check
  /media, /media/cover, /output, /stream  music player, see aura_media.py
"""
import ctypes, difflib, hmac, ipaddress, json, os, re, secrets, subprocess, sys, threading, time, unicodedata, webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    import aura_media           # needs: pip install winrt-Windows.Media.Control winrt-Windows.Storage.Streams soundcard numpy pycaw
except Exception as _e:         # the rest of the helper keeps working without it
    aura_media = None
    _media_error = str(_e)

HERE = os.path.dirname(os.path.abspath(__file__))
CONF = os.path.join(HERE, "aura_pc.json")
LOG = os.path.join(HERE, "aura_pc.log")


def load_conf():
    c = {}
    if os.path.exists(CONF):
        with open(CONF, encoding="utf-8") as f:
            c = json.load(f)
    changed = False
    if not c.get("key"):
        c["key"] = secrets.token_urlsafe(24); changed = True
    if not c.get("port"):
        c["port"] = 8765; changed = True
    if changed:
        with open(CONF, "w", encoding="utf-8") as f:
            json.dump(c, f, indent=2)
    return c


def log(msg):
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + msg + "\n")
        if os.path.getsize(LOG) > 512_000:
            os.replace(LOG, LOG + ".old")
    except Exception:
        pass


# ------------------------------------------------------------------ apps

_apps, _apps_at = [], 0.0
_lock = threading.Lock()


def norm(s):
    s = unicodedata.normalize("NFKD", s.lower())
    s = "".join(ch for ch in s if not unicodedata.combining(ch))
    return re.sub(r"[^a-z0-9]+", " ", s).strip()


def apps():
    """All Start menu apps as (name, AppID); cached for 10 minutes."""
    global _apps, _apps_at
    with _lock:
        if _apps and time.time() - _apps_at < 600:
            return _apps
        out = subprocess.run(["powershell", "-NoProfile", "-Command",
                              "Get-StartApps | ConvertTo-Json -Compress"],
                             capture_output=True, text=True, encoding="utf-8",
                             creationflags=0x08000000, timeout=30).stdout
        data = json.loads(out or "[]")
        if isinstance(data, dict):
            data = [data]
        _apps = [(a["Name"], a["AppID"]) for a in data if a.get("Name") and a.get("AppID")]
        _apps_at = time.time()
        return _apps


JUNK = ("uninstall", "deinstall", "readme", "help", "hilfe", "documentation", "website", "release notes")


ALIASES = {   # German / spoken names -> Windows (English UI) names
    "rechner": "calculator", "taschenrechner": "calculator", "einstellungen": "settings",
    "editor": "notepad", "texteditor": "notepad", "datei explorer": "file explorer", "explorer": "file explorer",
    "dateien": "file explorer", "browser": "microsoft edge", "edge": "microsoft edge", "kamera": "camera",
    "fotos": "photos", "bilder": "photos", "uhr": "clock", "wecker": "clock", "kalender": "calendar",
    "systemsteuerung": "control panel", "task manager": "task manager", "aufgabenverwaltung": "task manager",
    "eingabeaufforderung": "command prompt", "cmd": "command prompt", "vs code": "visual studio code",
    "vscode": "visual studio code", "code": "visual studio code", "paint": "paint", "store": "microsoft store",
    "valo": "valorant", "lol": "league of legends", "epic": "epic games launcher", "nvidia": "nvidia app",
}


def find_app(query):
    q = norm(query)
    q = ALIASES.get(q, q)
    if not q:
        return None, []
    cands = [(n, i) for n, i in apps() if not any(j in n.lower() for j in JUNK)]
    scored = []
    for n, i in cands:
        nn = norm(n)
        if nn == q:
            s = 100
        elif nn.startswith(q + " ") or nn.startswith(q):
            s = 90 - len(nn) / 100
        elif re.search(r"\b" + re.escape(q) + r"\b", nn):
            s = 80 - len(nn) / 100
        elif q in nn:
            s = 70 - len(nn) / 100
        elif all(w in nn for w in q.split()):
            s = 65
        else:
            s = difflib.SequenceMatcher(None, q, nn).ratio() * 60
        scored.append((s, n, i))
    scored.sort(reverse=True)
    best = scored[0] if scored else None
    if not best or best[0] < 45:
        return None, [n for _, n, _ in scored[:5]]
    return (best[1], best[2]), [n for _, n, _ in scored[:5]]


def open_app(name):
    hit, alts = find_app(name)
    if not hit:
        return {"ok": False, "error": "no matching program", "closest": alts}
    title, appid = hit
    subprocess.Popen(["explorer.exe", "shell:AppsFolder\\" + appid], creationflags=0x08000000)
    return {"ok": True, "opened": title}


# ------------------------------------------------------------------ volume / power

KEYUP = 0x0002
VK_MUTE, VK_DOWN, VK_UP = 0xAD, 0xAE, 0xAF


def press(vk, times=1):
    for _ in range(times):
        ctypes.windll.user32.keybd_event(vk, 0, 0, 0)
        ctypes.windll.user32.keybd_event(vk, 0, KEYUP, 0)
        time.sleep(0.01)


def volume(body):
    if "mute" in body:
        press(VK_MUTE)
        return {"ok": True, "mute": "toggled"}
    if "change" in body:
        steps = int(round(float(body["change"]) / 2))
        press(VK_UP if steps > 0 else VK_DOWN, abs(steps))
        return {"ok": True, "changed_by": steps * 2}
    level = max(0, min(100, int(body.get("level", 50))))
    press(VK_DOWN, 50)                # each key press is 2 %
    press(VK_UP, level // 2)
    return {"ok": True, "level": level // 2 * 2}


def power(action):
    if action == "lock":
        ctypes.windll.user32.LockWorkStation()
        return {"ok": True, "done": "locked"}
    if action == "sleep":
        threading.Timer(1.5, lambda: ctypes.windll.powrprof.SetSuspendState(0, 1, 0)).start()
        return {"ok": True, "done": "going to sleep"}
    return {"ok": False, "error": "action must be lock or sleep"}


# ------------------------------------------------------------------ server

def allowed_ip(ip):
    try:
        a = ipaddress.ip_address(ip)
        return a.is_private or a.is_loopback or a.is_link_local
    except ValueError:
        return False


class Handler(BaseHTTPRequestHandler):
    def send(self, code, obj):
        b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def authorized(self):
        if not allowed_ip(self.client_address[0]):
            return False
        return hmac.compare_digest(self.headers.get("X-Aura-Key", ""), CFG["key"])

    def do_GET(self):
        if not self.authorized():
            return self.send(403, {"ok": False, "error": "forbidden"})
        if self.path == "/ping":
            return self.send(200, {"ok": True, "pc": os.environ.get("COMPUTERNAME", "")})
        if self.path.startswith(("/media", "/stream")) and aura_media is None:
            return self.send(500, {"ok": False, "error": "music support not installed on the PC: " + _media_error})
        try:
            if self.path == "/media":
                return self.send(200, aura_media.now_playing())
            if self.path.startswith("/media/cover"):
                data, ctype = aura_media.cover()
                if not data:
                    return self.send(404, {"ok": False, "error": "no cover"})
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Cache-Control", "max-age=3600")
                self.end_headers()
                self.wfile.write(data)
                return
            if self.path == "/stream":
                if aura_media.output != "echo":
                    return self.send(409, {"ok": False, "error": "output is not echo"})
                self.send_response(200)
                self.send_header("Content-Type", "audio/L16;rate=48000;channels=2")
                self.send_header("X-Audio-Format", "s16le 48000 2")
                self.end_headers()
                log("stream to %s started" % self.client_address[0])
                aura_media.stream_to(self.wfile)
                log("stream to %s ended" % self.client_address[0])
                return
        except Exception as e:
            log("error %s: %s" % (self.path, e))
            return self.send(500, {"ok": False, "error": str(e)})
        self.send(404, {"ok": False})

    def do_POST(self):
        if not self.authorized():
            log("rejected %s %s" % (self.client_address[0], self.path))
            return self.send(403, {"ok": False, "error": "forbidden"})
        try:
            n = min(int(self.headers.get("Content-Length", 0)), 65536)
            body = json.loads(self.rfile.read(n) or b"{}")
            if self.path == "/open":
                r = open_app(str(body.get("name", "")))
            elif self.path == "/url":
                url = str(body.get("url", ""))
                if not re.match(r"^https?://", url):
                    url = "https://" + url
                webbrowser.open(url)
                r = {"ok": True, "opened": url}
            elif self.path == "/volume":
                r = volume(body)
            elif self.path == "/power":
                r = power(str(body.get("action", "")))
            elif self.path in ("/media", "/output") and aura_media is None:
                r = {"ok": False, "error": "music support not installed on the PC: " + _media_error}
            elif self.path == "/media":
                r = aura_media.control(str(body.get("action", "toggle")), open_app)
            elif self.path == "/output":
                r = aura_media.set_output(str(body.get("to", "pc")))
            else:
                return self.send(404, {"ok": False, "error": "unknown path"})
            log("%s %s -> %s" % (self.path, json.dumps(body, ensure_ascii=False), json.dumps(r, ensure_ascii=False)))
            self.send(200, r)
        except Exception as e:
            log("error %s: %s" % (self.path, e))
            self.send(500, {"ok": False, "error": str(e)})

    def log_message(self, *a):
        pass


CFG = load_conf()

if __name__ == "__main__":
    if "--print-key" in sys.argv:
        print(CFG["key"]); sys.exit()
    threading.Thread(target=apps, daemon=True).start()   # warm the app list
    srv = ThreadingHTTPServer(("0.0.0.0", CFG["port"]), Handler)
    log("listening on port %d" % CFG["port"])
    srv.serve_forever()
