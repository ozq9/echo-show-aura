"""
Aura PC helper (Windows and Linux): lets the Echo Show assistant open programs and websites, change the
volume and lock / sleep this PC. Only answers requests from the home network that carry the secret key.

Endpoints (POST, JSON body, header X-Aura-Key):
  /open    {"name": "spotify"}          start an installed program (Start menu apps, incl. Store apps)
           {"name": "discord", "screen": "echo"}   ...and move its window onto the Echo monitor (Windows)
  /url     {"url": "https://..."}       open a website in the default browser
  /volume  {"level": 0-100} | {"mute": true} | {"change": +10/-10}
  /power   {"action": "lock" | "sleep"}
  /ping    (GET)                        health check
  /poll    (GET ?after=<id>)            Windows: new PC notifications + whether a window sits on the Echo monitor
  /screen  (GET ?mirror=1)              Windows: MJPEG stream of the monitor reserved for the Echo (aura_screen.py)
  /media, /media/cover, /output, /stream  music player, see aura_media.py
"""
import ctypes, difflib, glob, hmac, ipaddress, json, os, re, secrets, socket, subprocess, sys, threading, time, unicodedata, webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WIN = sys.platform == "win32"
NOWINDOW = 0x08000000 if WIN else 0      # subprocess creationflags: no console window on Windows

try:
    if WIN:       # needs: pip install winrt-Windows.Media.Control winrt-Windows.Storage.Streams soundcard numpy pycaw
        import aura_media
    else:         # needs: playerctl, pactl, parec (apt install playerctl pulseaudio-utils)
        import aura_media_linux as aura_media
except Exception as _e:         # the rest of the helper keeps working without it
    aura_media = None
    _media_error = str(_e)

if WIN:
    try:      # PC notifications and the Echo monitor (Windows only)
        import aura_notify
    except Exception as _e:
        aura_notify = None
    try:
        import aura_screen
    except Exception as _e:
        aura_screen = None
else:
    aura_notify = aura_screen = None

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
    """All Start menu apps (Windows) / .desktop launchers (Linux) as (name, AppID); cached for 10 minutes."""
    global _apps, _apps_at
    with _lock:
        if _apps and time.time() - _apps_at < 600:
            return _apps
        if WIN:
            out = subprocess.run(["powershell", "-NoProfile", "-Command",
                                  "Get-StartApps | ConvertTo-Json -Compress"],
                                 capture_output=True, text=True, encoding="utf-8",
                                 creationflags=NOWINDOW, timeout=30).stdout
            data = json.loads(out or "[]")
            if isinstance(data, dict):
                data = [data]
            _apps = [(a["Name"], a["AppID"]) for a in data if a.get("Name") and a.get("AppID")]
        else:
            _apps = linux_apps()
        _apps_at = time.time()
        return _apps


def linux_apps():
    """Visible .desktop launchers as (Name, desktop-file id)."""
    home = os.path.expanduser("~")
    dirs = [os.path.join(os.environ.get("XDG_DATA_HOME", home + "/.local/share"), "applications")]
    dirs += [os.path.join(d, "applications") for d in
             os.environ.get("XDG_DATA_DIRS", "/usr/local/share:/usr/share").split(":")]
    dirs += [home + "/.local/share/flatpak/exports/share/applications",
             "/var/lib/flatpak/exports/share/applications", "/var/lib/snapd/desktop/applications"]
    seen, out = set(), []
    for d in dirs:
        for path in glob.glob(os.path.join(d, "**", "*.desktop"), recursive=True):
            did = os.path.relpath(path, d).replace(os.sep, "-")
            if did in seen:
                continue
            seen.add(did)
            name, hidden, in_entry = None, False, False
            try:
                for line in open(path, encoding="utf-8", errors="replace"):
                    line = line.strip()
                    if line.startswith("["):
                        in_entry = line == "[Desktop Entry]"
                    elif in_entry and line.startswith("Name=") and name is None:
                        name = line[5:]
                    elif in_entry and line in ("NoDisplay=true", "Hidden=true"):
                        hidden = True
                    elif in_entry and line.startswith("Type=") and line != "Type=Application":
                        hidden = True
            except OSError:
                continue
            if name and not hidden:
                out.append((name, did))
    return out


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

LINUX_ALIASES = {   # spoken names -> likely names of Linux apps (first one that is installed wins)
    "rechner": ["calculator", "kcalc", "gnome calculator"], "taschenrechner": ["calculator", "kcalc"],
    "einstellungen": ["system settings", "settings"], "editor": ["kate", "text editor", "gedit", "kwrite"],
    "texteditor": ["kate", "text editor", "gedit"], "dateien": ["dolphin", "files", "nautilus"],
    "datei explorer": ["dolphin", "files", "nautilus"], "explorer": ["dolphin", "files", "nautilus"],
    "browser": ["firefox", "chromium", "brave", "google chrome", "vivaldi"],
    "edge": ["microsoft edge", "firefox"], "kamera": ["camera", "webcam", "cheese"],
    "fotos": ["gwenview", "photos", "image viewer"], "bilder": ["gwenview", "photos"],
    "uhr": ["clock", "clocks"], "kalender": ["korganizer", "calendar"],
    "terminal": ["konsole", "terminal", "gnome terminal"], "eingabeaufforderung": ["konsole", "terminal"],
    "cmd": ["konsole", "terminal"], "task manager": ["system monitor", "plasma system monitor"],
    "aufgabenverwaltung": ["system monitor"], "vs code": ["visual studio code", "code"],
    "vscode": ["visual studio code", "code"], "code": ["visual studio code"], "store": ["discover", "software"],
}


def find_app(query):
    q0 = norm(query)
    if not q0:
        return None, []
    if WIN:
        return _find(ALIASES.get(q0, q0))
    for q in [q0] + LINUX_ALIASES.get(q0, []):   # Linux: try the spoken name, then its usual app names
        hit, alts = _find(q, 70 if q != q0 else 45)
        if hit:
            return hit, alts
    return None, alts


def _find(q, minimum=45):
    q = norm(q)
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
    if not best or best[0] < minimum:
        return None, [n for _, n, _ in scored[:5]]
    return (best[1], best[2]), [n for _, n, _ in scored[:5]]


def open_app(name):
    hit, alts = find_app(name)
    if not hit:
        return {"ok": False, "error": "no matching program", "closest": alts}
    title, appid = hit
    if WIN:
        subprocess.Popen(["explorer.exe", "shell:AppsFolder\\" + appid], creationflags=NOWINDOW)
    else:
        subprocess.Popen(["gtk-launch", appid.removesuffix(".desktop")], stdin=subprocess.DEVNULL,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    return {"ok": True, "opened": title}


def open_on_echo(name):
    """Start a program and put its window on the Echo monitor (Windows only)."""
    if not WIN or aura_screen is None:
        return {"ok": False, "error": "showing programs on the Echo needs the Windows helper"}
    hit, alts = find_app(name)
    if not hit:
        return {"ok": False, "error": "no matching program", "closest": alts}
    mon = aura_screen.echo_monitor(CFG.get("echo_monitor", "auto"))
    if mon is None:
        return {"ok": False, "error": "no monitor is reserved for the Echo on the PC"}
    before = set(aura_screen.app_windows())
    open_app(name)
    hwnd = aura_screen.wait_new_window(before, hit[0])
    if not hwnd:
        return {"ok": False, "error": "opened %s but found no window to move" % hit[0]}
    aura_screen.move_to(hwnd, mon["rect"])
    return {"ok": True, "opened": hit[0], "on": "echo screen"}


# ------------------------------------------------------------------ volume / power

KEYUP = 0x0002
VK_MUTE, VK_DOWN, VK_UP = 0xAD, 0xAE, 0xAF


def press(vk, times=1):
    for _ in range(times):
        ctypes.windll.user32.keybd_event(vk, 0, 0, 0)
        ctypes.windll.user32.keybd_event(vk, 0, KEYUP, 0)
        time.sleep(0.01)


def volume_linux(body):
    def pactl(*a):
        return subprocess.run(["pactl", *a], capture_output=True, text=True, timeout=5).stdout
    if "mute" in body:
        pactl("set-sink-mute", "@DEFAULT_SINK@", "toggle")
        return {"ok": True, "mute": "toggled"}
    if "change" in body:
        d = int(round(float(body["change"])))
        pactl("set-sink-volume", "@DEFAULT_SINK@", "%+d%%" % d)
        return {"ok": True, "changed_by": d}
    level = max(0, min(100, int(body.get("level", 50))))
    pactl("set-sink-volume", "@DEFAULT_SINK@", "%d%%" % level)
    return {"ok": True, "level": level}


def volume(body):
    if not WIN:
        return volume_linux(body)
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
    if not WIN:
        if action == "lock":
            subprocess.Popen(["loginctl", "lock-session"])
            return {"ok": True, "done": "locked"}
        if action == "sleep":
            threading.Timer(1.5, lambda: subprocess.Popen(["systemctl", "suspend"])).start()
            return {"ok": True, "done": "going to sleep"}
        if action == "shutdown":
            threading.Timer(1.5, lambda: subprocess.Popen(["systemctl", "poweroff"])).start()
            return {"ok": True, "done": "shutting down"}
        return {"ok": False, "error": "action must be lock, sleep or shutdown"}
    if action == "lock":
        ctypes.windll.user32.LockWorkStation()
        return {"ok": True, "done": "locked"}
    if action == "sleep":
        threading.Timer(1.5, lambda: ctypes.windll.powrprof.SetSuspendState(0, 1, 0)).start()
        return {"ok": True, "done": "going to sleep"}
    if action == "shutdown":
        subprocess.Popen(["shutdown", "/s", "/t", "5"], creationflags=NOWINDOW)
        return {"ok": True, "done": "shutting down"}
    return {"ok": False, "error": "action must be lock, sleep or shutdown"}


# ------------------------------------------------------------------ notifications / Echo monitor

_feed = _screen = None


def poll(path):
    """One cheap request the Echo makes every few seconds."""
    global _feed, _screen
    out = {"ok": True, "os": "windows" if WIN else "linux"}
    if not WIN:
        return out
    if _feed is None and aura_notify is not None and CFG.get("notifications", True):
        def name_of(app_id):
            for n, i in apps():
                if i == app_id:
                    return n
            return None
        _feed = aura_notify.Notifications(name_of, CFG.get("notify_ignore", []))
    if _screen is None and aura_screen is not None and CFG.get("echo_screen", True):
        _screen = aura_screen.Screen(CFG.get("echo_monitor", "auto"))
    after = -1
    m = re.search(r"after=(-?\d+)", path)
    if m:
        after = int(m.group(1))
    try:
        if _feed is not None:
            out.update(_feed.poll(after))
    except Exception as e:
        out["notifications_error"] = str(e)
    try:
        if _screen is not None:
            out["screen"] = _screen.status()
    except Exception as e:
        out["screen"] = {"available": False, "occupied": False, "error": str(e)}
    return out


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
            return self.send(200, {"ok": True, "pc": os.environ.get("COMPUTERNAME") or socket.gethostname(), "os": "windows" if WIN else "linux"})
        if self.path.startswith("/poll"):
            return self.send(200, poll(self.path))
        if self.path.startswith("/screen"):
            if _screen is None:
                poll("/poll")
            if _screen is None:
                return self.send(404, {"ok": False, "error": "Echo monitor is Windows only"})
            try:
                self.send_response(200)
                self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                self.end_headers()
                log("screen to %s started" % self.client_address[0])
                _screen.stream(self.wfile, mirror="mirror=1" in self.path)
            except (BrokenPipeError, ConnectionError, OSError):
                pass
            except Exception as e:
                log("screen error: %s" % e)
            log("screen to %s ended" % self.client_address[0])
            return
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
                if body.get("screen") == "echo":
                    r = open_on_echo(str(body.get("name", "")))
                else:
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
