"""
Windows "second monitor" for the Echo Show: finds the monitor reserved for the Echo, tells whether a window
sits on it, and streams it as MJPEG (960x480). Needs: pip install pillow

The Echo only becomes a real monitor when Windows has one to drag windows onto: install a virtual display
(e.g. an Indirect Display driver such as "Virtual Display Driver" / usbmmidd) and set it to 960x480.
Config (aura_pc.json): "echo_monitor": "auto" (default: smallest non-primary monitor) | monitor number from
/screen/monitors | "primary" (mirror the main screen).
"""
import ctypes, io, time
from ctypes import wintypes

try:
    from PIL import Image, ImageDraw, ImageGrab
except Exception as _e:               # the helper keeps working without it
    Image = ImageDraw = ImageGrab = None
    PIL_ERROR = str(_e)

try:                                   # physical pixels, so monitor and window rectangles match what ImageGrab sees
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass

user32 = ctypes.windll.user32
dwm = ctypes.windll.dwmapi
HWND = ctypes.c_void_p


class RECT(ctypes.Structure):
    _fields_ = [("left", wintypes.LONG), ("top", wintypes.LONG), ("right", wintypes.LONG), ("bottom", wintypes.LONG)]


class MONITORINFOEXW(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD), ("rcMonitor", RECT), ("rcWork", RECT),
                ("dwFlags", wintypes.DWORD), ("szDevice", wintypes.WCHAR * 32)]


MONITORENUMPROC = ctypes.WINFUNCTYPE(wintypes.BOOL, ctypes.c_void_p, ctypes.c_void_p, ctypes.POINTER(RECT), wintypes.LPARAM)
WNDENUMPROC = ctypes.WINFUNCTYPE(wintypes.BOOL, HWND, wintypes.LPARAM)

user32.EnumDisplayMonitors.argtypes = [ctypes.c_void_p, ctypes.c_void_p, MONITORENUMPROC, wintypes.LPARAM]
user32.GetMonitorInfoW.argtypes = [ctypes.c_void_p, ctypes.POINTER(MONITORINFOEXW)]
user32.EnumWindows.argtypes = [WNDENUMPROC, wintypes.LPARAM]
for _f in ("IsWindowVisible", "IsIconic", "GetWindowTextLengthW"):
    getattr(user32, _f).argtypes = [HWND]
user32.GetWindowRect.argtypes = [HWND, ctypes.POINTER(RECT)]
user32.GetClassNameW.argtypes = [HWND, wintypes.LPWSTR, ctypes.c_int]
user32.GetWindowTextW.argtypes = [HWND, wintypes.LPWSTR, ctypes.c_int]
user32.ShowWindow.argtypes = [HWND, ctypes.c_int]
user32.MoveWindow.argtypes = [HWND, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, wintypes.BOOL]
user32.SetForegroundWindow.argtypes = [HWND]
user32.GetForegroundWindow.restype = HWND
user32.GetWindowLongW.argtypes = [HWND, ctypes.c_int]
dwm.DwmGetWindowAttribute.argtypes = [HWND, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD]

class CURSORINFO(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD), ("flags", wintypes.DWORD), ("hCursor", ctypes.c_void_p),
                ("ptScreenPos", wintypes.POINT)]


user32.GetCursorInfo.argtypes = [ctypes.POINTER(CURSORINFO)]


def cursor_pos():
    """Screen position of the mouse pointer if it is visible, else None (ImageGrab does not capture the pointer)."""
    ci = CURSORINFO()
    ci.cbSize = ctypes.sizeof(CURSORINFO)
    if user32.GetCursorInfo(ctypes.byref(ci)) and ci.flags & 1:   # CURSOR_SHOWING
        return ci.ptScreenPos.x, ci.ptScreenPos.y
    return None


def draw_cursor(img, rect, scale):
    """Paint an arrow pointer where the mouse is (before the frame is scaled down)."""
    pos = cursor_pos()
    if pos is None:
        return
    x, y = pos[0] - rect[0], pos[1] - rect[1]
    if not (0 <= x < img.width and 0 <= y < img.height):
        return
    k = max(1.0, 22 / scale) / 19.0                      # about 22 px tall on the Echo's screen
    arrow = [(0, 0), (0, 16), (4, 12), (7, 19), (10, 18), (7, 11), (12, 11)]
    pts = [(x + px * k, y + py * k) for px, py in arrow]
    d = ImageDraw.Draw(img)
    d.polygon(pts, fill=(255, 255, 255), outline=(0, 0, 0))
    d.line(pts + [pts[0]], fill=(0, 0, 0), width=max(1, int(k * 1.2)))


GWL_EXSTYLE = -20
WS_EX_TOOLWINDOW, WS_EX_APPWINDOW = 0x80, 0x40000
DWMWA_CLOAKED = 14
SHELL_CLASSES = {"Progman", "WorkerW", "Shell_TrayWnd", "Shell_SecondaryTrayWnd", "XamlExplorerHostIslandWindow"}


def monitors():
    """[{"index", "name", "primary", "rect": (l, t, r, b)}]"""
    out = []

    def cb(hmon, hdc, rect, lparam):
        info = MONITORINFOEXW()
        info.cbSize = ctypes.sizeof(MONITORINFOEXW)
        user32.GetMonitorInfoW(hmon, ctypes.byref(info))
        r = info.rcMonitor
        out.append({"name": info.szDevice, "primary": bool(info.dwFlags & 1), "rect": (r.left, r.top, r.right, r.bottom)})
        return True

    user32.EnumDisplayMonitors(None, None, MONITORENUMPROC(cb), 0)
    for i, m in enumerate(out):
        m["index"] = i
    return out


def echo_monitor(setting="auto"):
    """The monitor reserved for the Echo (None if there is none)."""
    mons = monitors()
    if str(setting).lower() == "primary":
        return next((m for m in mons if m["primary"]), None)
    if str(setting).isdigit():
        return next((m for m in mons if m["index"] == int(setting)), None)
    secondary = [m for m in mons if not m["primary"]]
    if not secondary:
        return None
    return min(secondary, key=lambda m: (m["rect"][2] - m["rect"][0]) * (m["rect"][3] - m["rect"][1]))


def app_windows():
    """Real application windows: {hwnd: (title, class, (l, t, r, b))} (no tool windows, shell, cloaked or minimised ones)."""
    found = {}

    def cb(hwnd, lparam):
        try:
            if not user32.IsWindowVisible(hwnd) or user32.IsIconic(hwnd) or user32.GetWindowTextLengthW(hwnd) == 0:
                return True
            cloaked = ctypes.c_int(0)
            dwm.DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, ctypes.byref(cloaked), 4)
            if cloaked.value:
                return True
            ex = user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
            if ex & WS_EX_TOOLWINDOW and not ex & WS_EX_APPWINDOW:
                return True
            cls = ctypes.create_unicode_buffer(256)
            user32.GetClassNameW(hwnd, cls, 256)
            if cls.value in SHELL_CLASSES:
                return True
            title = ctypes.create_unicode_buffer(512)
            user32.GetWindowTextW(hwnd, title, 512)
            wr = RECT()
            user32.GetWindowRect(hwnd, ctypes.byref(wr))
            found[hwnd or 0] = (title.value, cls.value, (wr.left, wr.top, wr.right, wr.bottom))
        except Exception:
            pass
        return True

    user32.EnumWindows(WNDENUMPROC(cb), 0)
    return found


def windows_on(rect):
    """Classes of the real application windows whose centre lies on the given monitor rectangle."""
    l, t, r, b = rect
    return [cls for (title, cls, (wl, wt, wr, wb)) in app_windows().values()
            if l <= (wl + wr) // 2 < r and t <= (wt + wb) // 2 < b]


def wait_new_window(before, name, timeout=12.0):
    """The window an app just opened: a new one (the biggest, once things settle), else one titled like the app,
    else the foreground window. Returns an hwnd or None."""
    end = time.time() + timeout
    first = None
    while time.time() < end:
        now = app_windows()
        new = [h for h in now if h not in before]
        if new:
            first = first or time.time()
            if time.time() - first >= 1.2:
                break
        time.sleep(0.4)
    now = app_windows()
    new = [h for h in now if h not in before]
    if new:
        return max(new, key=lambda h: (now[h][2][2] - now[h][2][0]) * (now[h][2][3] - now[h][2][1]))
    q = name.lower()
    for h, (title, cls, _) in now.items():
        if q and q in title.lower():
            return h
    fg = user32.GetForegroundWindow()
    return fg if fg in now else None


def move_to(hwnd, rect):
    """Put a window on a monitor and maximise it there."""
    l, t, r, b = rect
    user32.ShowWindow(hwnd, 9)                         # SW_RESTORE (a maximised window can't be moved)
    user32.MoveWindow(hwnd, l + 20, t + 20, (r - l) - 40, (b - t) - 40, True)
    user32.ShowWindow(hwnd, 3)                         # SW_MAXIMIZE: fills the Echo screen
    user32.SetForegroundWindow(hwnd)


class Screen:
    def __init__(self, setting="auto"):
        self.setting = setting

    def status(self):
        m = echo_monitor(self.setting)
        s = {"available": m is not None and ImageGrab is not None, "occupied": False, "pillow": ImageGrab is not None}
        if m is not None:
            s["monitor"] = m["name"]
            s["size"] = [m["rect"][2] - m["rect"][0], m["rect"][3] - m["rect"][1]]
            s["occupied"] = bool(windows_on(m["rect"]))
        return s

    def stream(self, wfile, mirror=False, fps=8, width=960, height=480, quality=65):
        """Writes a multipart MJPEG stream until the client goes away. mirror=True: the main screen if there is no Echo monitor."""
        if ImageGrab is None:
            raise RuntimeError("Pillow is not installed on the PC (pip install pillow): " + PIL_ERROR)
        m = echo_monitor(self.setting)
        if m is None and mirror:
            m = echo_monitor("primary")
        if m is None:
            raise RuntimeError("no monitor reserved for the Echo (see echo_monitor in aura_pc.json)")
        rect = m["rect"]
        w, h = rect[2] - rect[0], rect[3] - rect[1]
        scale = min(width / w, height / h)
        size = (max(1, int(w * scale)), max(1, int(h * scale)))
        pad = ((width - size[0]) // 2, (height - size[1]) // 2)
        interval = 1.0 / fps
        while True:
            t0 = time.time()
            img = ImageGrab.grab(bbox=rect, all_screens=True).convert("RGB")
            draw_cursor(img, rect, scale)
            img = img.resize(size, Image.BILINEAR)
            if size != (width, height):
                canvas = Image.new("RGB", (width, height))
                canvas.paste(img, pad)
                img = canvas
            buf = io.BytesIO()
            img.save(buf, "JPEG", quality=quality)
            data = buf.getvalue()
            wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(data) + data + b"\r\n")
            wfile.flush()
            time.sleep(max(0.0, interval - (time.time() - t0)))
