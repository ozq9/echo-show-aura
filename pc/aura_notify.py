"""
Windows notification feed for the Aura PC helper: reads the toast notifications Windows keeps in its own
notification database (the same ones the Action Center shows) so the Echo can display them.
Windows only. Read-only; the database is copied to a temp folder before it is opened.
"""
import os, re, shutil, sqlite3, tempfile, threading, time
import xml.etree.ElementTree as ET

DB_DIR = os.path.join(os.environ.get("LOCALAPPDATA", ""), "Microsoft", "Windows", "Notifications")
FILETIME_EPOCH = 11644473600          # seconds between 1601-01-01 and 1970-01-01
MAX_AGE_S = 600                       # never show a notification that arrived more than 10 minutes ago


def _unix(filetime):
    return filetime / 1e7 - FILETIME_EPOCH


class Notifications:
    def __init__(self, name_lookup=None, ignore=()):
        self.name_lookup = name_lookup or (lambda app_id: None)
        self.ignore = [s.lower() for s in ignore]
        self._sig = None
        self._rows = []
        self._parsed = {}
        self._lock = threading.Lock()

    # ---------------------------------------------------------------- database
    def _signature(self):
        sig = []
        for f in ("wpndatabase.db", "wpndatabase.db-wal"):
            try:
                st = os.stat(os.path.join(DB_DIR, f))
                sig.append((st.st_mtime_ns, st.st_size))
            except OSError:
                sig.append(None)
        return tuple(sig)

    def _read(self):
        tmp = tempfile.mkdtemp(prefix="aura-wpn-")
        try:
            for f in os.listdir(DB_DIR):
                if f.startswith("wpndatabase.db"):
                    shutil.copy(os.path.join(DB_DIR, f), tmp)
            con = sqlite3.connect(os.path.join(tmp, "wpndatabase.db"))
            try:
                return con.execute(
                    "select n.Id, n.Payload, n.ArrivalTime, h.PrimaryId from Notification n "
                    "join NotificationHandler h on h.RecordId = n.HandlerId "
                    "where n.Type = 'toast' order by n.Id").fetchall()
            finally:
                con.close()
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    # ---------------------------------------------------------------- parsing
    def _app_name(self, app_id):
        name = self.name_lookup(app_id)
        if name:
            return name
        s = app_id.split("!")[-1] if "!" in app_id else app_id
        s = re.sub(r"^com\.squirrel\.", "", s)
        s = re.sub(r"\.exe$", "", s, flags=re.I)
        return s.split(".")[-1] if "." in s and "!" not in app_id else s

    def _parse(self, nid, payload, arrival, app_id):
        try:
            root = ET.fromstring(payload.decode("utf-8", "replace") if isinstance(payload, bytes) else payload)
        except ET.ParseError:
            return None
        binding = None
        for b in root.iter("binding"):
            binding = b
            break
        texts = [("".join(t.itertext())).strip() for t in (binding if binding is not None else []) if t.tag == "text"]
        texts = [t for t in texts if t]
        if not texts:
            return None
        app = self._app_name(app_id)
        if any(i in app.lower() or i in app_id.lower() for i in self.ignore):
            return None
        return {"id": nid, "app": app, "title": texts[0], "body": "  ".join(texts[1:]), "at": _unix(arrival)}

    # ---------------------------------------------------------------- public
    def poll(self, after):
        """after < 0: only report the newest id (so old notifications are not replayed). Otherwise everything newer."""
        with self._lock:
            sig = self._signature()
            if sig != self._sig:
                try:
                    self._rows = self._read()
                    self._sig = sig
                except Exception:
                    pass              # database busy: keep the last snapshot
            last = self._rows[-1][0] if self._rows else 0
            if after < 0 or after > last:
                return {"last": last, "notifications": []}
            out = []
            now = time.time()
            for nid, payload, arrival, app_id in self._rows:
                if nid <= after:
                    continue
                if nid not in self._parsed:
                    self._parsed[nid] = self._parse(nid, payload, arrival, app_id)
                n = self._parsed[nid]
                if n and now - n["at"] <= MAX_AGE_S:
                    out.append(n)
            for k in [k for k in self._parsed if k < last - 500]:
                del self._parsed[k]
            return {"last": last, "notifications": out[-10:]}
