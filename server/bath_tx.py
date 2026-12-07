#!/usr/bin/env python3
"""
bath-tx — يصغّر الفيديو من TorrServer وهو شغال، عشان الموبايل يسحب أقل باقة.

  GET /info?hash=H&index=I            → {"duration": ثواني}
  GET /tx?hash=H&index=I&p=480&ss=S   → فيديو MPEG-TS مصغّر (480 أو 360) يبدأ من الثانية S

نفس يوزر وباسورد TorrServer (من accs.db). البورت 8091، ومقفول بالفايرول زي 8090.
"""
import base64, json, os, shutil, signal, subprocess, sys, threading, time, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TS_DIR = os.environ.get("TS_DIR", "/opt/torrserver")
TS_URL = os.environ.get("TS_URL", "http://127.0.0.1:8090")
PORT = int(os.environ.get("TX_PORT", "8091"))
FFMPEG = shutil.which("ffmpeg") or "ffmpeg"
FFPROBE = shutil.which("ffprobe") or "ffprobe"
PROXY_DIR = os.environ.get("BATH_PROXY_DIR", "/opt/bath-proxy")   # browser saver (mitmproxy)
THREADS = os.environ.get("TX_THREADS", "0")  # 0 = all cores

PROFILES = {
    # height, video crf, max bitrate, audio bitrate
    "480": (480, 30, "550k", "64k"),
    "360": (360, 32, "300k", "48k"),
}

_info_cache = {}
_active = {}            # client key -> ffmpeg process (one stream per video at a time)
_lock = threading.Lock()


def accounts():
    try:
        with open(os.path.join(TS_DIR, "accs.db")) as f:
            return json.load(f)
    except Exception:
        return {}


def ts_auth_header():
    accs = accounts()
    if not accs:
        return None
    user, pw = next(iter(accs.items()))
    return "Basic " + base64.b64encode(f"{user}:{pw}".encode()).decode()


def stream_url(h, i):
    return f"{TS_URL}/stream?link={urllib.parse.quote(h)}&index={int(i)}&play"


def probe_info(h, i):
    """{"duration", "vcodec" (HEVC is too heavy to shrink live), "height", "audio": [{i, lang, title, codec, ch}]}"""
    key = (h, int(i))
    if key in _info_cache:
        return _info_cache[key]
    auth = ts_auth_header()
    cmd = [FFPROBE, "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams"]
    if auth:
        cmd += ["-headers", f"Authorization: {auth}\r\n"]
    cmd += [stream_url(h, i)]
    out = json.loads(subprocess.run(cmd, capture_output=True, timeout=90).stdout or b"{}")
    dur = float(out.get("format", {}).get("duration") or 0)
    streams = out.get("streams") or []
    video = next((x for x in streams if x.get("codec_type") == "video"), {})
    audio = []
    for x in streams:
        if x.get("codec_type") != "audio":
            continue
        tags = x.get("tags") or {}
        audio.append({"i": len(audio), "lang": (tags.get("language") or "").lower(),
                      "title": tags.get("title") or "", "codec": x.get("codec_name", ""),
                      "ch": x.get("channels", 0)})
    info = {"duration": dur, "vcodec": video.get("codec_name", ""), "height": video.get("height", 0), "audio": audio}
    if dur > 0:
        _info_cache[key] = info
    return info


# ───────────────────────── Search (Prowlarr) ─────────────────────────
# Prowlarr (on 127.0.0.1:9696, set up by setup-search.sh) searches hundreds of public torrent sites.
# The app asks here; the Prowlarr key never leaves the server.
SEARCH_DIR = os.environ.get("BATH_SEARCH_DIR", "/opt/bath-search")
PROWLARR = os.environ.get("BATH_PROWLARR", "http://127.0.0.1:9696")
DUB_RE = __import__("re").compile(
    r"(مدبلج|دبلج|arabic[ ._-]*dub|ar[ ._-]?dub|dubbed[ ._-]*(to[ ._-]*)?arabic|arabic[ ._-]*audio|\bar[ ._-]?audio\b|\barabic[ ._-]+(dubbed|dubbing)\b)", 2)
DUB_WORDS = ["مدبلج", "Arabic Dubbed", "Arabic Dub", "AR DUB", "مدبلج للعربية"]
_grab = {}            # id → Prowlarr download url (for results without a magnet)
_grab_lock = threading.Lock()


def prowlarr_key():
    try:
        with open(os.path.join(SEARCH_DIR, "apikey")) as f:
            return f.read().strip()
    except OSError:
        return None


_ix_cache = {"t": 0, "ids": []}


def prowlarr_indexers(key):
    """Enabled site ids (asked again every 10 minutes)."""
    if time.time() - _ix_cache["t"] < 600 and _ix_cache["ids"]:
        return _ix_cache["ids"]
    import urllib.request as ur
    req = ur.Request(f"{PROWLARR}/api/v1/indexer", headers={"X-Api-Key": key})
    with ur.urlopen(req, timeout=15) as r:
        ids = [x["id"] for x in json.loads(r.read() or b"[]") if x.get("enable")]
    _ix_cache.update(t=time.time(), ids=ids)
    return ids


def prowlarr_search(query, key, limit=100, indexer=None, timeout=25):
    params = {"query": query, "type": "search", "limit": limit}
    if indexer is not None:
        params["indexerIds"] = indexer
    url = f"{PROWLARR}/api/v1/search?" + urllib.parse.urlencode(params, quote_via=urllib.parse.quote)
    import urllib.request as ur
    req = ur.Request(url, headers={"X-Api-Key": key})
    with ur.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read() or b"[]")


def magnet_of(x):
    m = x.get("magnetUrl") or ""
    if m.startswith("magnet:"):
        return m
    h = x.get("infoHash")
    if h:
        dn = urllib.parse.quote(x.get("title") or "")
        return f"magnet:?xt=urn:btih:{h}&dn={dn}"
    return ""


def search(queries, dub=False):
    key = prowlarr_key()
    if not key:
        return None
    if dub:
        base = [q for q in queries if q]
        queries = [f"{q} {w}".strip() for q in (base or [""]) for w in DUB_WORDS] + base
    results, errors = [], []

    # Each site on its own, at most ~25 s: one slow site doesn't hold up the others.
    def run(q, ix):
        try:
            results.extend(prowlarr_search(q, key, indexer=ix))
        except Exception as e:
            errors.append(str(e))

    try:
        ids = prowlarr_indexers(key) or [None]
    except Exception:
        ids = [None]
    threads = [threading.Thread(target=run, args=(q, ix), daemon=True)
               for q in dict.fromkeys(queries) if q for ix in ids]
    for t in threads:
        t.start()
    deadline = time.time() + 30
    for t in threads:
        t.join(max(0.1, deadline - time.time()))
    results = list(results)
    seen, out = set(), []
    for x in results:
        if (x.get("protocol") or "torrent") != "torrent":
            continue
        mag = magnet_of(x)
        ident = (x.get("infoHash") or "").lower() or x.get("guid") or x.get("title")
        if ident in seen:
            continue
        seen.add(ident)
        item = {
            "title": x.get("title") or "",
            "size": x.get("size") or 0,
            "seeders": x.get("seeders") or 0,
            "leechers": x.get("leechers") or 0,
            "site": x.get("indexer") or "",
            "date": (x.get("publishDate") or "")[:10],
            "magnet": mag,
            "dub": bool(DUB_RE.search(x.get("title") or "")),
        }
        if not mag and x.get("downloadUrl"):
            gid = base64.urlsafe_b64encode(os.urandom(9)).decode()
            with _grab_lock:
                _grab[gid] = (x["downloadUrl"], time.time())
                for k in [k for k, (_, t0) in _grab.items() if time.time() - t0 > 7200]:
                    _grab.pop(k, None)
            item["grab"] = gid
        out.append(item)
    out.sort(key=lambda r: (not (dub and r["dub"]), -r["seeders"]))
    return {"results": out[:150], "errors": len(errors), "error": errors[0][:200] if errors else ""}


def grab(gid):
    """A result without a magnet: ask Prowlarr for it → ("magnet", str) or ("torrent", bytes)."""
    with _grab_lock:
        hit = _grab.get(gid)
    if not hit:
        return None
    import urllib.request as ur

    class NoRedirect(ur.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None
    opener = ur.build_opener(NoRedirect)
    try:
        r = opener.open(ur.Request(hit[0], headers={"X-Api-Key": prowlarr_key() or ""}), timeout=40)
        data = r.read()
        return ("torrent", data) if data[:1] == b"d" else None
    except __import__("urllib.error").error.HTTPError as e:
        loc = e.headers.get("Location") or ""
        if loc.startswith("magnet:"):
            return ("magnet", loc)
        if loc.startswith("http"):
            with ur.urlopen(loc, timeout=40) as r2:
                data = r2.read()
                return ("torrent", data) if data[:1] == b"d" else None
    return None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "bath-tx/1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (time.strftime("%H:%M:%S"), fmt % args))

    def authorized(self):
        h = self.headers.get("Authorization", "")
        if not h.startswith("Basic "):
            return False
        try:
            user, pw = base64.b64decode(h[6:]).decode().split(":", 1)
        except Exception:
            return False
        return accounts().get(user) == pw

    def send_json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
        if u.path == "/echo":
            return self.send_json(200, {"ok": True, "cores": os.cpu_count()})
        if not self.authorized():
            self.send_response(401)
            self.send_header("WWW-Authenticate", 'Basic realm="bath"')
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if u.path == "/ca":
            # The browser saver's certificate (public part only): the app trusts pages signed by it.
            try:
                with open(os.path.join(PROXY_DIR, "conf", "mitmproxy-ca-cert.pem"), "rb") as f:
                    body = f.read()
            except OSError:
                return self.send_json(404, {"error": "browser saver not installed"})
            self.send_response(200)
            self.send_header("Content-Type", "application/x-pem-file")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if u.path == "/pstats":
            try:
                with open(os.path.join(PROXY_DIR, "stats.json")) as f:
                    return self.send_json(200, json.load(f))
            except Exception:
                return self.send_json(200, {})
        if u.path == "/search":
            qs = [x.strip() for x in (q.get("q") or "").split("|")]
            res = search(qs, dub=q.get("dub") == "1")
            if res is None:
                return self.send_json(503, {"error": "search not installed"})
            return self.send_json(200, res)
        if u.path == "/grab":
            g = grab(q.get("id", ""))
            if g is None:
                return self.send_json(404, {"error": "not found"})
            if g[0] == "magnet":
                return self.send_json(200, {"magnet": g[1]})
            self.send_response(200)
            self.send_header("Content-Type", "application/x-bittorrent")
            self.send_header("Content-Length", str(len(g[1])))
            self.end_headers()
            self.wfile.write(g[1])
            return
        try:
            h, i = q["hash"], int(q["index"])
        except Exception:
            return self.send_json(400, {"error": "hash and index required"})
        if u.path == "/info":
            try:
                return self.send_json(200, probe_info(h, i))
            except Exception as e:
                return self.send_json(500, {"error": str(e)})
        if u.path == "/tx":
            return self.transcode(h, i, q.get("p", "480"), float(q.get("ss", "0") or 0), int(q.get("a", "0") or 0))
        self.send_json(404, {"error": "not found"})

    def transcode(self, h, i, p, ss, audio=0):
        height, crf, maxrate, abr = PROFILES.get(p, PROFILES["480"])
        auth = ts_auth_header()
        cmd = [FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin"]
        if ss > 0:
            cmd += ["-ss", f"{ss:.3f}"]
        if auth:
            cmd += ["-headers", f"Authorization: {auth}\r\n"]
        cmd += [
            "-i", stream_url(h, i),
            "-map", "0:v:0", "-map", f"0:a:{max(0, audio)}?", "-sn", "-dn",
            "-vf", f"scale=-2:'min({height},ih)':flags=fast_bilinear,format=yuv420p",
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "fastdecode",
            "-crf", str(crf), "-maxrate", maxrate, "-bufsize", str(int(maxrate[:-1]) * 2) + "k",
            "-g", "48", "-keyint_min", "48", "-sc_threshold", "0",
            "-threads", THREADS,
            "-c:a", "aac", "-b:a", abr, "-ac", "2",
            "-f", "mpegts", "-muxdelay", "0", "pipe:1",
        ]
        # One running stream per video: a seek replaces the old ffmpeg.
        key = f"{self.client_address[0]}|{h}|{i}"
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        with _lock:
            old = _active.get(key)
            _active[key] = proc
        if old and old.poll() is None:
            old.kill()
        if old:
            threading.Thread(target=old.wait, daemon=True).start()   # reap → no zombies
        # Watchdog: if the phone hangs up while ffmpeg is still waiting for torrent data,
        # we would never notice (no write happens), so poll the socket and kill ffmpeg.
        def watchdog(sock=self.connection):
            import select, socket as _s
            while proc.poll() is None:
                try:
                    r, _, _ = select.select([sock], [], [], 2)
                    if r and not sock.recv(1, _s.MSG_PEEK):
                        proc.kill()
                        break
                except Exception:
                    proc.kill()
                    break
        threading.Thread(target=watchdog, daemon=True).start()
        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            while True:
                chunk = proc.stdout.read(64 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            if proc.poll() is None:
                proc.kill()
            try:
                proc.wait(timeout=5)
            except Exception:
                pass
            with _lock:
                if _active.get(key) is proc:
                    del _active[key]
            self.close_connection = True


def main():
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    srv.daemon_threads = True
    signal.signal(signal.SIGTERM, lambda *_: os._exit(0))   # shutdown() from the serving thread would deadlock
    print(f"bath-tx on :{PORT} (ffmpeg {FFMPEG}, cores {os.cpu_count()})", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
