"""
Music for Aura through the Windows media controls (the same ones the keyboard media keys and the
volume flyout use), so it works with Spotify, browsers, YouTube Music, VLC ... whatever plays on the PC.

The PC is the host: music always plays here. Output "echo" mutes the PC speakers and streams what the PC
plays (WASAPI loopback, which still captures while the speakers are muted) to the Echo Show.

  GET  /media            now playing: title, artist, album, playing, position/duration (ms), cover id, output
  GET  /media/cover      album cover (image bytes) of the current track
  POST /media            {"action": "toggle|play|pause|next|previous|louder|quieter"}
  POST /output           {"to": "echo" | "pc"}
  GET  /stream           raw PCM s16le, 48 kHz, stereo (only while output is "echo")
"""
import sys
sys.coinit_flags = 0          # COM multithreaded, the same mode soundcard uses
import asyncio, collections, ctypes, hashlib, threading, time, warnings
import numpy as np
import soundcard as sc
from pycaw.pycaw import AudioUtilities
from winrt.windows.media.control import GlobalSystemMediaTransportControlsSessionManager as Manager
from winrt.windows.storage.streams import Buffer, InputStreamOptions

warnings.filterwarnings("ignore", module="soundcard")

RATE, CHANNELS = 48000, 2
PLAYING = 4                   # GlobalSystemMediaTransportControlsSessionPlaybackStatus.PLAYING

# ------------------------------------------------------------------ WinRT media session (own event loop thread)

_loop = asyncio.new_event_loop()
threading.Thread(target=_loop.run_forever, name="media-loop", daemon=True).start()
_mgr = None


def _run(coro, timeout=6):
    return asyncio.run_coroutine_threadsafe(coro, _loop).result(timeout)


async def _manager():
    global _mgr
    if _mgr is None:
        _mgr = await asyncio.wait_for(Manager.request_async(), 5)
    return _mgr


async def _session():
    """The session Windows shows in its media flyout; else the first one that plays or has a title."""
    m = await _manager()
    cur = m.get_current_session()
    sessions = list(m.get_sessions())
    if cur is not None:
        sessions.insert(0, cur)
    best = None
    for s in sessions:
        try:
            p = await asyncio.wait_for(s.try_get_media_properties_async(), 3)
        except Exception:
            continue
        if not p.title:
            continue
        if s.get_playback_info().playback_status == PLAYING:
            return s, p
        if best is None:
            best = (s, p)
    return best or (None, None)


_cover = {"key": None, "id": "", "data": b"", "type": ""}


async def _read_cover(p):
    key = (p.title, p.artist, p.album_title)
    if _cover["key"] == key:
        return
    data, ctype = b"", ""
    if p.thumbnail is not None:
        try:
            st = await asyncio.wait_for(p.thumbnail.open_read_async(), 3)
            buf = Buffer(st.size)
            await asyncio.wait_for(st.read_async(buf, buf.capacity, InputStreamOptions.READ_AHEAD), 3)
            data, ctype = bytes(memoryview(buf))[:buf.length], st.content_type or "image/png"
        except Exception:
            data = b""
    _cover.update(key=key, data=data, type=ctype, id=hashlib.md5(data).hexdigest()[:12] if data else "")


async def _now():
    s, p = await _session()
    if s is None:
        return {"ok": True, "title": "", "playing": False, "output": output, "echo_listening": bool(_clients)}
    await _read_cover(p)
    playing = s.get_playback_info().playback_status == PLAYING
    tl = s.get_timeline_properties()
    pos = tl.position.total_seconds()
    if playing and tl.last_updated_time.year > 2000:   # Windows updates the position only now and then
        pos += time.time() - tl.last_updated_time.timestamp()
    dur = (tl.end_time - tl.start_time).total_seconds()
    app = s.source_app_user_model_id
    return {"ok": True, "title": p.title, "artist": p.artist or p.album_artist, "album": p.album_title,
            "playing": playing, "position_ms": int(max(0, min(pos, dur or pos)) * 1000), "duration_ms": int(dur * 1000),
            "app": app.split("!")[0].replace(".exe", ""), "cover": _cover["id"], "output": output,
            "pc_volume": pc_volume(), "echo_listening": bool(_clients)}


async def _control(action):
    s, _ = await _session()
    if s is None:
        return False
    op = {"toggle": s.try_toggle_play_pause_async, "play": s.try_play_async, "pause": s.try_pause_async,
          "next": s.try_skip_next_async, "previous": s.try_skip_previous_async}[action]
    return await asyncio.wait_for(op(), 4)


# media keys as fallback (some players ignore the session commands)
VK = {"toggle": 0xB3, "play": 0xB3, "pause": 0xB3, "next": 0xB0, "previous": 0xB1}


def _key(vk):
    ctypes.windll.user32.keybd_event(vk, 0, 0, 0)
    ctypes.windll.user32.keybd_event(vk, 0, 2, 0)


def now_playing():
    return _run(_now())


def cover():
    return _cover["data"], _cover["type"]


def control(action, open_app=None):
    if action in ("louder", "quieter"):
        if output == "echo":   # the Echo turns its own stream up/down; nothing to do here
            return {"ok": True, "output": "echo", "note": "volume is set on the Echo"}
        v = set_pc_volume(pc_volume() + (10 if action == "louder" else -10))
        return {"ok": True, "pc_volume": v}
    if action not in VK:
        return {"ok": False, "error": "unknown action " + action}
    s, _ = _run(_session())
    if s is None:
        if action in ("play", "toggle") and open_app:
            # nothing open yet: start Spotify, wait for its session, then press play
            r = open_app("spotify")
            if not r.get("ok"):
                return {"ok": False, "error": "nothing is playing on the PC and Spotify could not be started"}
            for _ in range(20):
                time.sleep(0.5)
                if _run(_session())[0] is not None:
                    break
            time.sleep(1.0)
        else:
            return {"ok": False, "error": "nothing is playing on the PC"}
    try:
        done = _run(_control(action))
    except Exception:
        done = False
    if not done:
        _key(VK[action])
    time.sleep(0.6)
    return now_playing()


# ------------------------------------------------------------------ PC volume / mute (pycaw)

def _endpoint():
    return AudioUtilities.GetSpeakers().EndpointVolume


def pc_volume():
    try:
        return int(round(_endpoint().GetMasterVolumeLevelScalar() * 100))
    except Exception:
        return -1


def set_pc_volume(v):
    v = max(0, min(100, int(v)))
    _endpoint().SetMasterVolumeLevelScalar(v / 100.0, None)
    return v


def _mute(on):
    try:
        _endpoint().SetMute(1 if on else 0, None)
    except Exception:
        pass


# ------------------------------------------------------------------ output + loopback streaming

output = "pc"
_clients = []                  # one deque per connected /stream listener
_clients_lock = threading.Lock()
_capture = None
_last_client = 0.0
MAX_QUEUE = 30                 # x ~10 ms chunks; older audio is dropped so the Echo never lags behind


def set_output(to):
    global output
    if to not in ("pc", "echo"):
        return {"ok": False, "error": "output must be pc or echo"}
    output = to
    if to == "echo":
        global _last_client
        _last_client = time.time()
        _mute(True)
        _ensure_capture()
    else:
        _mute(False)
    return {"ok": True, "output": output}


def _ensure_capture():
    global _capture
    if _capture is None or not _capture.is_alive():
        _capture = threading.Thread(target=_capture_loop, name="loopback", daemon=True)
        _capture.start()


def _capture_loop():
    global output
    spk = sc.default_speaker()
    mic = sc.get_microphone(id=str(spk.name), include_loopback=True)
    with mic.recorder(samplerate=RATE, channels=CHANNELS, blocksize=480) as rec:
        while output == "echo":
            data = rec.record(numframes=None)
            if len(data) == 0:
                continue
            pcm = (np.clip(data, -1, 1) * 32767).astype("<i2").tobytes()
            with _clients_lock:
                listeners = list(_clients)
            for q in listeners:
                q.append(pcm)
            # Echo gone for 20 s (asleep, crashed, rebooted): give the PC its speakers back
            if not listeners and time.time() - _last_client > 20:
                output = "pc"
                _mute(False)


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
