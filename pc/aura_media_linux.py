"""
Linux backend for the Aura music player: same interface as aura_media.py (Windows), built on
MPRIS (via `playerctl`, so it works with Spotify, browsers, VLC, mpv ...) and PulseAudio/PipeWire
(`pactl`, `parec`; no extra Python packages needed).

  sudo apt install playerctl pulseaudio-utils      # Debian/Ubuntu/Mint

Output "echo" mutes the PC speakers and streams the default output's monitor to the Echo Show.
"""
import collections, hashlib, re, subprocess, threading, time, urllib.request

RATE, CHANNELS = 48000, 2
SEP = "\x1f"
FMT = SEP.join(["{{playerName}}", "{{status}}", "{{title}}", "{{artist}}", "{{album}}",
                "{{position}}", "{{mpris:length}}", "{{mpris:artUrl}}"])


def _run(args, timeout=5):
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout).stdout


# ------------------------------------------------------------------ MPRIS

def _players():
    out = []
    for name in _run(["playerctl", "-l"]).split():
        row = _run(["playerctl", "-p", name, "metadata", "--format", FMT]).rstrip("\n").split(SEP)
        if len(row) == 8:
            out.append(row)
    return out


def _session():
    """A playing player first, else the first one that has a title."""
    best = None
    for row in _players():
        if not row[2]:
            continue
        if row[1] == "Playing":
            return row
        best = best or row
    return best


_cover = {"url": None, "id": "", "data": b"", "type": ""}


def _read_cover(url):
    if _cover["url"] == url:
        return
    data, ctype = b"", ""
    try:
        if url.startswith("file://"):
            from urllib.parse import unquote
            with open(unquote(url[7:]), "rb") as f:
                data = f.read(4_000_000)
        elif url.startswith(("http://", "https://")):
            with urllib.request.urlopen(url, timeout=3) as r:
                data = r.read(4_000_000)
        ctype = "image/png" if data[:4] == b"\x89PNG" else "image/jpeg"
    except Exception:
        data = b""
    _cover.update(url=url, data=data, type=ctype, id=hashlib.md5(data).hexdigest()[:12] if data else "")


def now_playing():
    row = _session()
    if row is None:
        return {"ok": True, "title": "", "playing": False, "output": output, "echo_listening": bool(_clients)}
    name, status, title, artist, album, pos, length, art = row
    _read_cover(art)
    dur = int(length or 0) // 1000
    return {"ok": True, "title": title, "artist": artist, "album": album, "playing": status == "Playing",
            "position_ms": int(float(pos or 0)) // 1000,
            "duration_ms": dur, "app": name.split(".")[0], "cover": _cover["id"], "output": output,
            "pc_volume": pc_volume(), "echo_listening": bool(_clients)}


def cover():
    return _cover["data"], _cover["type"]


CMD = {"toggle": "play-pause", "play": "play", "pause": "pause", "next": "next", "previous": "previous"}


def control(action, open_app=None):
    if action in ("louder", "quieter"):
        if output == "echo":
            return {"ok": True, "output": "echo", "note": "volume is set on the Echo"}
        v = set_pc_volume(pc_volume() + (10 if action == "louder" else -10))
        return {"ok": True, "pc_volume": v}
    if action not in CMD:
        return {"ok": False, "error": "unknown action " + action}
    row = _session()
    if row is None:
        if action in ("play", "toggle") and open_app:
            r = open_app("spotify")
            if not r.get("ok"):
                return {"ok": False, "error": "nothing is playing on the PC and Spotify could not be started"}
            for _ in range(30):
                time.sleep(0.5)
                row = _session()
                if row is not None:
                    break
            time.sleep(1.0)
        if row is None:
            return {"ok": False, "error": "nothing is playing on the PC"}
    _run(["playerctl", "-p", row[0], CMD[action]])
    time.sleep(0.6)
    return now_playing()


# ------------------------------------------------------------------ PC volume / mute (pactl)

def pc_volume():
    try:
        m = re.search(r"(\d+)%", _run(["pactl", "get-sink-volume", "@DEFAULT_SINK@"]))
        return int(m.group(1)) if m else -1
    except Exception:
        return -1


def set_pc_volume(v):
    v = max(0, min(100, int(v)))
    _run(["pactl", "set-sink-volume", "@DEFAULT_SINK@", "%d%%" % v])
    return v


def _mute(on):
    try:
        _run(["pactl", "set-sink-mute", "@DEFAULT_SINK@", "1" if on else "0"])
    except Exception:
        pass


# ------------------------------------------------------------------ output + monitor streaming

output = "pc"
_clients = []
_clients_lock = threading.Lock()
_capture = None
_last_client = 0.0
MAX_QUEUE = 30


def set_output(to):
    global output, _last_client
    if to not in ("pc", "echo"):
        return {"ok": False, "error": "output must be pc or echo"}
    output = to
    if to == "echo":
        _last_client = time.time()
        _mute(True)
        _ensure_capture()
    else:
        _mute(False)
    return {"ok": True, "output": output}


def _ensure_capture():
    global _capture
    if _capture is None or not _capture.is_alive():
        _capture = threading.Thread(target=_capture_loop, name="monitor", daemon=True)
        _capture.start()


def _capture_loop():
    global output
    p = subprocess.Popen(["parec", "--device=@DEFAULT_MONITOR@", "--format=s16le", "--rate=%d" % RATE,
                          "--channels=%d" % CHANNELS, "--latency-msec=20"],
                         stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    try:
        while output == "echo":
            pcm = p.stdout.read(1920)       # 10 ms
            if not pcm:
                break
            with _clients_lock:
                listeners = list(_clients)
            for q in listeners:
                q.append(pcm)
            if not listeners and time.time() - _last_client > 20:
                output = "pc"
                _mute(False)
    finally:
        p.kill()


def stream_to(wfile):
    """Blocks while writing the PC's sound to one listener."""
    global _last_client
    if output != "echo":
        return
    _ensure_capture()
    q = collections.deque(maxlen=MAX_QUEUE)
    with _clients_lock:
        _clients.append(q)
    try:
        while output == "echo":
            if not q:
                time.sleep(0.004)
                continue
            wfile.write(q.popleft())
    except (ConnectionError, OSError):
        pass
    finally:
        with _clients_lock:
            _clients.remove(q)
        _last_client = time.time()
