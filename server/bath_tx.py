#!/usr/bin/env python3
"""
bath-tx — يصغّر الفيديو من TorrServer وهو شغال، عشان الموبايل يسحب أقل باقة.

  GET /info?hash=H&index=I            → {"duration": ثواني}
  GET /tx?hash=H&index=I&p=480&ss=S   → فيديو MPEG-TS مصغّر (480 أو 360) يبدأ من الثانية S

نفس يوزر وباسورد TorrServer (من accs.db). البورت 8091، ومقفول بالفايرول زي 8090.
"""
import base64, hashlib, json, os, shutil, signal, subprocess, sys, threading, time, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TS_DIR = os.environ.get("TS_DIR", "/opt/torrserver")
TS_URL = os.environ.get("TS_URL", "http://127.0.0.1:8090")
PORT = int(os.environ.get("TX_PORT", "8091"))
FFMPEG = shutil.which("ffmpeg") or "ffmpeg"
FFPROBE = shutil.which("ffprobe") or "ffprobe"
PROXY_DIR = os.environ.get("BATH_PROXY_DIR", "/opt/bath-proxy")   # browser saver (mitmproxy)
THREADS = os.environ.get("TX_THREADS", "0")  # 0 = all cores
TG_URL = os.environ.get("TG_URL", "http://127.0.0.1:8092")      # bath-tg (Telegram), local only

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
DUB_WORDS = ["مدبلج", "Arabic Dubbed", "Arabic Dub", "AR DUB", "مدبلج للعربية", "MULTi"]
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
    url = f"{PROWLARR}/api/v1/search?" + urllib.parse.urlencode(params, doseq=True, quote_via=urllib.parse.quote)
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


def search(queries, dub=False, emit=None):
    """All sites, each on its own (≤ ~25 s). With [emit], each site's results are sent as they come."""
    key = prowlarr_key()
    if not key:
        return None
    if dub:
        base = [q for q in queries if q]
        queries = [f"{q} {w}".strip() for q in (base or [""]) for w in DUB_WORDS] + base
    out, errors, seen = [], [], set()
    lock = threading.Lock()

    def norm(x):
        if (x.get("protocol") or "torrent") != "torrent":
            return None
        mag = magnet_of(x)
        if not mag and str(x.get("guid") or "").startswith("magnet:"):
            mag = x["guid"]
        ident = (x.get("infoHash") or "").lower() or x.get("guid") or x.get("title")
        if ident in seen:
            return None
        seen.add(ident)
        item = {
            "title": x.get("title") or "",
            "size": x.get("size") or 0,
            # bitmagnet (your own DHT index) has no seeder counts: -1 = «unknown, but it's alive in the DHT»
            "seeders": (x.get("seeders") or 0) or (-1 if "bitmagnet" in (x.get("indexer") or "").lower() else 0),
            "leechers": x.get("leechers") or 0,
            "site": x.get("indexer") or "",
            "date": (x.get("publishDate") or "")[:10],
            "magnet": mag,
            "dub": bool(DUB_RE.search(x.get("title") or "")),
        }
        if not mag and (x.get("downloadUrl") or x.get("infoUrl")):
            gid = base64.urlsafe_b64encode(os.urandom(9)).decode()
            with _grab_lock:
                _grab[gid] = (x.get("downloadUrl") or "", time.time(), x.get("infoUrl") or "")
                for k in [k for k, v in _grab.items() if time.time() - v[1] > 43200]:
                    _grab.pop(k, None)
            item["grab"] = gid
        return item

    gate = threading.Semaphore(32)          # many sites × many words: don't drown Prowlarr

    def run(q, ix):
        try:
            with gate:
                if time.time() > deadline - 2:
                    return
                got = prowlarr_search(q, key, indexer=ix)
        except Exception as e:
            with lock:
                errors.append(str(e))
            return
        with lock:
            batch = [i for i in (norm(x) for x in got) if i]
            out.extend(batch)
            if emit and batch:
                try:
                    emit({"results": batch})
                except Exception:
                    pass

    try:
        ids = prowlarr_indexers(key) or [None]
    except Exception:
        ids = [None]
    # a few sites per request (Prowlarr asks them in parallel), so a slow site only holds back its group
    groups = [ids[i:i + 5] for i in range(0, len(ids), 5)] if ids != [None] else [None]
    deadline = time.time() + 32
    threads = [threading.Thread(target=run, args=(q, g), daemon=True)
               for q in dict.fromkeys(queries) if q for g in groups]
    for t in threads:
        t.start()
    for t in threads:
        t.join(max(0.1, deadline - time.time()))
    with lock:
        res = sorted(out, key=lambda r: (not (dub and r["dub"]), -r["seeders"]))
        return {"results": res[:300], "errors": len(errors), "error": errors[0][:200] if errors else ""}


MAGNET_RE = __import__("re").compile(r"magnet:\?xt=urn:btih:[^\"'<>\s]+", __import__("re").I)
BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"


def fetch_torrent(url, with_key):
    """Follows redirects by hand (they may end in a magnet: link) → ("magnet", str) / ("torrent", bytes) / None.
    A web page instead of a file: the first magnet link on it."""
    import urllib.request as ur
    import urllib.error as ue

    class NoRedirect(ur.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None
    opener = ur.build_opener(NoRedirect)
    for _ in range(6):
        if not url:
            return None
        if url.startswith("magnet:"):
            return ("magnet", url)
        hdrs = {"User-Agent": BROWSER_UA}
        if with_key and url.startswith(PROWLARR):
            hdrs["X-Api-Key"] = prowlarr_key() or ""
        try:
            with opener.open(ur.Request(url, headers=hdrs), timeout=40) as r:
                data = r.read(20 * 1024 * 1024)
                enc = (r.headers.get("Content-Encoding") or "").lower()
            if enc == "gzip" or data[:2] == b"\x1f\x8b":
                import gzip
                try:
                    data = gzip.decompress(data)
                except OSError:
                    pass
            if data[:1] == b"d" and b"4:info" in data[:400000]:
                return ("torrent", data)
            m = MAGNET_RE.search(data.decode("utf-8", "ignore"))
            return ("magnet", __import__("html").unescape(m.group(0))) if m else None
        except ue.HTTPError as e:
            loc = e.headers.get("Location") or ""
            if not loc:
                return None
            url = urllib.parse.urljoin(url, loc)
        except Exception:
            return None
    return None


def grab(gid):
    """A result without a magnet: ask Prowlarr for it (or the site's page) → ("magnet", str) or ("torrent", bytes)."""
    with _grab_lock:
        hit = _grab.get(gid)
    if not hit:
        return None
    got = fetch_torrent(hit[0], True)
    if not got and len(hit) > 2 and hit[2]:
        got = fetch_torrent(hit[2], False)          # the result's page on the site: look for a magnet there
    return got


# ───────────────────────── Arabic audio check ─────────────────────────
# Opens a result on TorrServer, reads the audio tracks of its biggest video, then lets it go.
# Costs the server's internet only (a few MB), never the phone's.
VIDEO_EXT = (".mkv", ".mp4", ".avi", ".m4v", ".ts", ".webm", ".mov")
_probe_cache = {}


def ts_call(body, timeout=20):
    import urllib.request as ur
    req = ur.Request(f"{TS_URL}/torrents", data=json.dumps(body).encode(), method="POST",
                     headers={"Content-Type": "application/json", **({"Authorization": ts_auth_header()} if ts_auth_header() else {})})
    with ur.urlopen(req, timeout=timeout) as r:
        raw = r.read()
        return json.loads(raw) if raw.strip() else None


def probe_audio(magnet):
    """→ {"arabic": True/False/None, "langs": [...]} (None = couldn't tell in time)."""
    m = __import__("re").search(r"btih:([0-9a-zA-Z]+)", magnet or "")
    if not m:
        return {"arabic": None, "langs": []}
    h = m.group(1).lower()
    if h in _probe_cache:
        return _probe_cache[h]
    existing = {t.get("hash", "").lower() for t in (ts_call({"action": "list"}) or [])}
    added = h not in existing
    try:
        if added:
            ts_call({"action": "add", "link": magnet, "save_to_db": False}, timeout=30)
        files, t0 = [], time.time()
        while time.time() - t0 < 25:
            t = ts_call({"action": "get", "hash": h}) or {}
            files = t.get("file_stats") or []
            if files:
                break
            time.sleep(1)
        vids = [f for f in files if f.get("path", "").lower().endswith(VIDEO_EXT)]
        if not vids:
            return {"arabic": None, "langs": []}
        big = max(vids, key=lambda f: f.get("length", 0))
        auth = ts_auth_header()
        cmd = [FFPROBE, "-v", "quiet", "-print_format", "json", "-show_streams", "-select_streams", "a"]
        if auth:
            cmd += ["-headers", f"Authorization: {auth}\r\n"]
        cmd += [stream_url(h, big["id"])]
        out = json.loads(subprocess.run(cmd, capture_output=True, timeout=40).stdout or b"{}")
        langs = []
        for x in out.get("streams") or []:
            tg = x.get("tags") or {}
            langs.append(((tg.get("language") or "") + " " + (tg.get("title") or "")).strip().lower())
        ar = any(l.split(" ")[0] in ("ar", "ara", "arb", "arz") or "arab" in l or "عرب" in l for l in langs)
        res = {"arabic": ar if out.get("streams") else None, "langs": langs}
        if out.get("streams"):
            _probe_cache[h] = res
        return res
    except Exception:
        return {"arabic": None, "langs": []}
    finally:
        if added:
            try:
                ts_call({"action": "rem", "hash": h})
            except Exception:
                pass


# ───────────────────────── Web videos (from any site, via the app's browser) ─────────────────────────
def web_headers(q):
    """The page's headers the site wants (Referer, User-Agent, Cookie) → ffmpeg's -headers string."""
    try:
        hd = json.loads(base64.urlsafe_b64decode((q.get("hd") or "e30=").encode()).decode() or "{}")
    except Exception:
        hd = {}
    allowed = {"referer", "user-agent", "cookie", "origin"}
    return "".join(f"{k}: {v}\r\n" for k, v in hd.items() if k.lower() in allowed and "\n" not in str(v))


def public_url(u):
    """Only real internet addresses (never this server's own services)."""
    import ipaddress, socket
    try:
        pu = urllib.parse.urlparse(u)
        if pu.scheme not in ("http", "https") or not pu.hostname:
            return False
        for fam, *_rest, addr in socket.getaddrinfo(pu.hostname, pu.port or (443 if pu.scheme == "https" else 80)):
            ip = ipaddress.ip_address(addr[0])
            if ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_reserved:
                return False
        return True
    except Exception:
        return False


_web_info = {}


def probe_web(u, headers):
    if u in _web_info:
        return _web_info[u]
    cmd = [FFPROBE, "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams"]
    if headers:
        cmd += ["-headers", headers]
    cmd += [u]
    out = json.loads(subprocess.run(cmd, capture_output=True, timeout=60).stdout or b"{}")
    dur = float(out.get("format", {}).get("duration") or 0)
    streams = out.get("streams") or []
    video = next((x for x in streams if x.get("codec_type") == "video"), {})
    audio = []
    for x in streams:
        if x.get("codec_type") == "audio":
            tg = x.get("tags") or {}
            audio.append({"i": len(audio), "lang": (tg.get("language") or "").lower(), "title": tg.get("title") or ""})
    info = {"duration": dur, "vcodec": video.get("codec_name", ""), "height": video.get("height", 0), "audio": audio}
    if streams:
        _web_info[u] = info
    return info


def tg_internal(u):
    """The app's own Telegram link (…:8091/tg/file?c=&m=) → bath-tg directly (no password needed inside)."""
    try:
        pu = urllib.parse.urlparse(u)
        if pu.path == "/tg/file" and pu.port == PORT:
            q = urllib.parse.parse_qs(pu.query)
            return f"{TG_URL}/file?c={int(q['c'][0])}&m={int(q['m'][0])}"
    except Exception:
        pass
    return None


# ───────────────────────── «جهّزلي»: shrink a film slowly, once, as small as possible ─────────────────────────
PREP_DIR = os.environ.get("BATH_PREP_DIR", "/opt/bath-tx/prep")
PREP_MAX_GB = float(os.environ.get("BATH_PREP_MAX_GB", "25"))
PREP_PROFILES = {
    # height, crf, vbv maxrate (kbit), opus audio
    "360": (360, 27, 380, "40k"),
    "480": (480, 26, 650, "56k"),
    "720": (720, 26, 1200, "64k"),
}
_prep_lock = threading.Lock()
_prep_wake = threading.Event()
_prep_proc = {}       # job id -> running ffmpeg


def prep_jobs():
    try:
        with open(os.path.join(PREP_DIR, "jobs.json")) as f:
            return json.load(f)
    except Exception:
        return []


def prep_save(jobs):
    os.makedirs(PREP_DIR, exist_ok=True)
    tmp = os.path.join(PREP_DIR, "jobs.json.tmp")
    with open(tmp, "w") as f:
        json.dump(jobs, f, ensure_ascii=False)
    os.replace(tmp, os.path.join(PREP_DIR, "jobs.json"))


def prep_update(jid, **kw):
    with _prep_lock:
        jobs = prep_jobs()
        for j in jobs:
            if j["id"] == jid:
                j.update(kw)
        prep_save(jobs)


def prep_file(jid):
    return os.path.join(PREP_DIR, f"{jid}.mp4")


def prep_source(j):
    """(ffmpeg input, headers) for a job: a torrent file on TorrServer, a web video, or Telegram."""
    if j.get("h"):
        auth = ts_auth_header()
        return stream_url(j["h"], j.get("i", 0)), (f"Authorization: {auth}\r\n" if auth else "")
    u = j["u"]
    tg = tg_internal(u)
    if tg:
        return tg, ""
    return u, web_headers({"hd": j.get("hd", "")})


def prep_make_room(need_gb=3):
    """Oldest finished films go first when the folder is over its limit or the disk is getting full."""
    with _prep_lock:
        jobs = prep_jobs()
        def used():
            return sum(os.path.getsize(prep_file(j["id"])) for j in jobs if os.path.exists(prep_file(j["id"]))) / 1e9
        for j in sorted([j for j in jobs if j["state"] == "done"], key=lambda j: j.get("at", 0)):
            free = shutil.disk_usage(PREP_DIR).free / 1e9
            if used() < PREP_MAX_GB and free > need_gb + 5:
                break
            try:
                os.remove(prep_file(j["id"]))
            except OSError:
                pass
            jobs.remove(j)
        prep_save(jobs)


def prep_run(j):
    height, crf, maxrate, abr = PREP_PROFILES.get(j.get("p", "480"), PREP_PROFILES["480"])
    src, headers = prep_source(j)
    dur = 0.0
    try:
        cmd = [FFPROBE, "-v", "quiet", "-print_format", "json", "-show_format"]
        if headers:
            cmd += ["-headers", headers]
        out = subprocess.run(cmd + [src], capture_output=True, timeout=180).stdout
        dur = float(json.loads(out or b"{}").get("format", {}).get("duration") or 0)
    except Exception:
        pass
    part = prep_file(j["id"]) + ".part"
    cmd = ["nice", "-n", "19", FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin", "-y"]
    if headers:
        cmd += ["-headers", headers]
    if ".m3u8" in src.split("?")[0].lower():
        cmd += ["-allowed_extensions", "ALL", "-protocol_whitelist", "file,http,https,tcp,tls,crypto"]
    cmd += [
        "-i", src,
        "-map", "0:v:0", "-map", f"0:a:{max(0, int(j.get('a', 0)))}?", "-sn", "-dn",
        "-vf", f"scale=-2:'min({height},ih)':flags=lanczos,format=yuv420p",
        "-c:v", "libx265", "-preset", "medium", "-crf", str(crf), "-tag:v", "hvc1",
        "-x265-params", f"vbv-maxrate={maxrate}:vbv-bufsize={maxrate * 2}:log-level=error",
        "-c:a", "libopus", "-b:a", abr, "-ac", "2",
        "-movflags", "+faststart", "-f", "mp4", "-progress", "pipe:1", part,
    ]
    started = time.time()
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    _prep_proc[j["id"]] = proc
    prep_update(j["id"], state="working", started=int(started), dur=int(dur))
    last = 0
    for line in proc.stdout:
        if line.startswith("out_time_us=") and dur > 0:
            try:
                t = int(line.split("=", 1)[1]) / 1e6
            except ValueError:
                continue
            if time.time() - last > 10:
                last = time.time()
                pct = min(99, int(t * 100 / dur))
                el = time.time() - started
                eta = int(el * (dur - t) / t) if t > 30 else 0
                prep_update(j["id"], pct=pct, eta=eta)
    err = proc.stderr.read()[-400:]
    code = proc.wait()
    _prep_proc.pop(j["id"], None)
    if not any(x["id"] == j["id"] for x in prep_jobs()):          # deleted meanwhile
        try:
            os.remove(part)
        except OSError:
            pass
        return
    if code == 0 and os.path.exists(part) and os.path.getsize(part) > 100_000:
        os.replace(part, prep_file(j["id"]))
        prep_update(j["id"], state="done", pct=100, eta=0, at=int(time.time()),
                    size=os.path.getsize(prep_file(j["id"])), took=int(time.time() - started))
    else:
        try:
            os.remove(part)
        except OSError:
            pass
        prep_update(j["id"], state="failed", error=(err.strip() or f"ffmpeg {code}")[-300:])


def prep_worker():
    """One film at a time, at the lowest priority (live watching always comes first)."""
    with _prep_lock:                                             # restart: unfinished work starts over
        jobs = prep_jobs()
        for j in jobs:
            if j["state"] == "working":
                j["state"], j["pct"] = "queued", 0
        prep_save(jobs)
    while True:
        nxt = next((j for j in prep_jobs() if j["state"] == "queued"), None)
        if not nxt:
            _prep_wake.wait(60)
            _prep_wake.clear()
            continue
        try:
            prep_make_room()
            prep_run(nxt)
        except Exception as e:
            prep_update(nxt["id"], state="failed", error=str(e)[:300])


def prep_add(q):
    p = q.get("p", "480")
    j = {"id": hashlib.sha1(f"{q.get('h')}|{q.get('i')}|{q.get('u')}|{p}|{q.get('a')}".encode()).hexdigest()[:12],
         "title": (q.get("t") or "فيلم")[:150], "p": p if p in PREP_PROFILES else "480",
         "a": int(q.get("a", "0") or 0), "state": "queued", "pct": 0, "added": int(time.time())}
    if q.get("h"):
        j["h"], j["i"] = q["h"], int(q.get("i", "0") or 0)
    else:
        u = q.get("u", "")
        if not (tg_internal(u) or public_url(u)):
            raise ValueError("bad url")
        j["u"], j["hd"] = u, q.get("hd", "")
    with _prep_lock:
        jobs = prep_jobs()
        old = next((x for x in jobs if x["id"] == j["id"]), None)
        if old and old["state"] != "failed":
            return old
        if old:
            jobs.remove(old)
        jobs.append(j)
        prep_save(jobs)
    _prep_wake.set()
    return j


def prep_delete(jid):
    with _prep_lock:
        jobs = [j for j in prep_jobs() if j["id"] != jid]
        prep_save(jobs)
    proc = _prep_proc.get(jid)
    if proc and proc.poll() is None:
        proc.kill()
    for f in (prep_file(jid), prep_file(jid) + ".part"):
        try:
            os.remove(f)
        except OSError:
            pass


# ───────────────────────── 📺 live TV: free, legal sources only ─────────────────────────
# iptv-org (public streams) + Free-TV (curated) + Pluto TV (free, ad-supported) + official YouTube lives.
import re as _re
LIVE_FILE = os.environ.get("BATH_LIVE_FILE", "/opt/bath-tx/live.json")
LOGO_DIR = os.environ.get("BATH_LOGO_DIR", "/opt/bath-tx/logos")
YTDLP = shutil.which("yt-dlp") or "/usr/local/bin/yt-dlp"
LIVE_API = "https://iptv-org.github.io/api"
ARAB = {"EG", "SA", "AE", "KW", "QA", "BH", "OM", "JO", "LB", "SY", "IQ", "PS", "MA", "DZ", "TN", "LY", "SD", "YE", "MR", "SO", "DJ", "KM"}
COUNTRY_CC = {"egypt": "EG", "saudi arabia": "SA", "united arab emirates": "AE", "kuwait": "KW", "qatar": "QA", "bahrain": "BH",
              "oman": "OM", "jordan": "JO", "lebanon": "LB", "syria": "SY", "iraq": "IQ", "palestine": "PS", "morocco": "MA",
              "algeria": "DZ", "tunisia": "TN", "libya": "LY", "sudan": "SD", "yemen": "YE", "uk": "GB", "usa": "US",
              "united states": "US", "france": "FR", "germany": "DE", "italy": "IT", "spain": "ES", "turkey": "TR", "japan": "JP"}
ANIME_RE = _re.compile(r"anime|أنمي|انمي|naruto|boruto|one piece|pokémon|pokemon|yu-gi|sailor moon|dragon ?ball|inuyasha|crunchyroll|hidive|ani-?monsters|conan|كونان", _re.I)
CARTOON_RE = _re.compile(r"cartoon|toon|كرتون|kids|أطفال|اطفال|nick|spacetoon|سبيستون|majid|ماجد|baraem|براعم|jeem|جيم|junior|babytv|baby ?tv|cbeebies|boomerang|teletubbies|paw patrol|smurf|tom and jerry|looney|garfield|mr\.? bean|animation", _re.I)
SPORTS_RE = _re.compile(r"sport|رياض|kass|الكأس|ontime|أون تايم|football|soccer|كرة|fight|wwe|ufc|nba|nfl|nhl|mlb|golf|tennis|racing|motor|f1|olymp|red ?bull|stadium|fifa|uefa|bein|ssc|ad sports|dubai sports|abu dhabi sports", _re.I)
QURAN_RE = _re.compile(r"quran|قرآن|القرآن|sunnah|السنة|makkah|مكة|madinah|المدينة|azhari|الأزهر|iqraa|اقرأ|resalah|الرسالة|majd|المجد", _re.I)
IPTV_CAT = {"animation": "cartoon", "kids": "kids", "sports": "sports", "news": "news", "religious": "religious", "movies": "movies",
            "series": "series", "documentary": "documentary", "music": "music", "entertainment": "entertainment", "general": "general",
            "education": "education", "cooking": "cooking", "family": "kids", "comedy": "entertainment", "classic": "movies"}
PLUTO_CAT = {"anime": "anime", "gaming + anime": "anime", "kids": "kids", "sports": "sports", "movies": "movies", "news + opinion": "news",
             "local news": "news", "drama": "series", "comedy": "series", "classic tv": "series", "sci-fi": "series", "westerns": "movies",
             "history + science": "documentary", "animals + nature": "documentary", "music videos": "music", "true crime": "documentary"}
# Official YouTube live channels (checked daily; ones that aren't live are dropped).
YT_LIVE = [
    ("@aljazeera", "الجزيرة", "QA", ["news"]), ("@AlArabiya", "العربية", "AE", ["news"]), ("@skynewsarabia", "سكاي نيوز عربية", "AE", ["news"]),
    ("@AsharqNews", "الشرق للأخبار", "SA", ["news"]), ("@AlHadath", "الحدث", "AE", ["news"]), ("@France24_ar", "فرانس 24 عربي", "FR", ["news"]),
    ("@BBCArabic", "بي بي سي عربي", "GB", ["news"]), ("@dwarabic", "DW عربية", "DE", ["news"]), ("@AlQaheraNews", "القاهرة الإخبارية", "EG", ["news"]),
    ("@SaudiQuranTv", "قناة القرآن الكريم (مكة)", "SA", ["religious"]), ("@SaudiSunnahTv", "قناة السنة النبوية (المدينة)", "SA", ["religious"]),
    ("@SpacetoonArabic", "سبيستون", "AE", ["kids", "cartoon"]), ("@MajidTV", "ماجد", "AE", ["kids", "cartoon"]),
    ("@KassChannel", "الكأس", "QA", ["sports"]), ("@ADSportsTV", "أبوظبي الرياضية", "AE", ["sports"]), ("@DubaiSportsTV", "دبي الرياضية", "AE", ["sports"]),
]
# Official YouTube channels for «ملخصات وأهداف» / free episodes (latest uploads).
YT_VOD = {
    "sports": [("@premierleague", "الدوري الإنجليزي"), ("@LaLiga", "الدوري الإسباني"), ("@SerieA", "الدوري الإيطالي"), ("@Bundesliga", "الدوري الألماني"),
               ("@Ligue1", "الدوري الفرنسي"), ("@ChampionsLeague", "دوري الأبطال"), ("@FIFA", "FIFA"), ("@SPL", "دوري روشن"), ("@beINSPORTS", "beIN SPORTS")],
    "anime": [("@MuseAsia", "Muse Asia"), ("@AniOneAsia", "Ani-One"), ("@SpacetoonArabic", "سبيستون")],
}
_live = {"items": [], "t": 0, "checking": False}
_ytcache = {}
_vodcache = {}


def norm_ar(t):
    t = (t or "").lower()
    for a, b in (("أ", "ا"), ("إ", "ا"), ("آ", "ا"), ("ة", "ه"), ("ى", "ي"), ("ـ", "")):
        t = t.replace(a, b)
    return _re.sub(r"[^\w]+", " ", t).strip()


TRANSLIT = {"الجزيره": "jazeera", "العربيه": "arabiya", "سبيستون": "spacetoon", "ماجد": "majid", "براعم": "baraem", "جيم": "jeem",
            "الكاس": "kass", "دبي": "dubai", "ابوظبي": "abu dhabi", "الشرق": "asharq", "قران": "quran", "القران": "quran", "كرتون": "cartoon",
            "انمي": "anime", "ناروتو": "naruto", "بوكيمون": "pokemon", "رياضه": "sport", "اخبار": "news", "اطفال": "kids", "سكاي": "sky",
            "نايل": "nile", "الحياه": "alhayat", "ام بي سي": "mbc", "روتانا": "rotana", "الكاس": "kass", "ون بيس": "one piece", "المحقق كونان": "conan"}


def live_get(name):
    import urllib.request as ur
    with ur.urlopen(ur.Request(f"{LIVE_API}/{name}.json", headers={"User-Agent": BROWSER_UA}), timeout=120) as r:
        return json.loads(r.read())


def http_text(url, timeout=60):
    import urllib.request as ur
    with ur.urlopen(ur.Request(url, headers={"User-Agent": BROWSER_UA}), timeout=timeout) as r:
        return r.read().decode("utf-8", "ignore")


def our_cats(name, cats):
    out = {IPTV_CAT.get(c.lower(), PLUTO_CAT.get(c.lower(), "")) for c in cats} - {""}
    if ANIME_RE.search(name):
        out.add("anime")
    if CARTOON_RE.search(name) or "kids" in out:
        out.add("cartoon" if ("anime" not in out) else "anime")
    if SPORTS_RE.search(name):
        out.add("sports")
    if QURAN_RE.search(name):
        out.add("religious")
    return sorted(out) or ["general"]


def parse_m3u(text):
    out, cur = [], None
    for ln in text.splitlines():
        ln = ln.strip()
        if ln.startswith("#EXTINF"):
            attrs = dict(_re.findall(r'([\w-]+)="([^"]*)"', ln))
            cur = {"name": ln.rsplit(",", 1)[-1].strip(), "group": attrs.get("group-title", ""), "logo": attrs.get("tvg-logo", "")}
        elif ln.startswith("#EXTVLCOPT:http-referrer=") and cur is not None:
            cur["ref"] = ln.split("=", 1)[1]
        elif ln.startswith("#EXTVLCOPT:http-user-agent=") and cur is not None:
            cur["ua"] = ln.split("=", 1)[1]
        elif ln.startswith("http") and cur is not None:
            cur["url"] = ln
            out.append(cur)
            cur = None
    return out


def live_sources():
    """Every channel from every source: [{name, alt, country, cats, logo, url, ref, ua, src}]"""
    raw = []
    try:                                                     # iptv-org
        chans = {c["id"]: c for c in live_get("channels")}
        logos = {}
        for lg in live_get("logos"):
            logos.setdefault(lg.get("channel"), lg.get("url"))
        for st in live_get("streams"):
            c = chans.get(st.get("channel")) or {}
            if c.get("is_nsfw") or c.get("closed") or not (st.get("url") or "").startswith("http"):
                continue
            name = c.get("name") or st.get("title") or ""
            raw.append({"name": name, "alt": " ".join(c.get("alt_names") or []), "country": c.get("country") or "",
                        "cats": our_cats(name + " " + " ".join(c.get("alt_names") or []), c.get("categories") or []),
                        "logo": logos.get(c.get("id")) or "", "url": st["url"], "ref": st.get("referrer") or "",
                        "ua": st.get("user_agent") or "", "src": "iptv-org"})
    except Exception as e:
        print("live iptv-org:", e, file=sys.stderr)
    try:                                                     # Free-TV (hand-checked list)
        for it in parse_m3u(http_text("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8")):
            g = it["group"].lower()
            if "vod" in g or "xxx" in g or "adult" in g:
                continue
            cc = COUNTRY_CC.get(g, "")
            raw.append({"name": it["name"], "alt": "", "country": cc, "cats": our_cats(it["name"] + " " + it["group"], [it["group"]]),
                        "logo": it["logo"], "url": it["url"], "ref": it.get("ref", ""), "ua": it.get("ua", ""), "src": "free-tv"})
    except Exception as e:
        print("live free-tv:", e, file=sys.stderr)
    try:                                                     # Pluto TV (the lineup for the server's country)
        dev = hashlib.md5(b"bath-pluto").hexdigest()
        for c in json.loads(http_text("https://api.pluto.tv/v2/channels.json")):
            urls = (c.get("stitched") or {}).get("urls") or []
            if not urls or not c.get("isStitched", True):
                continue
            u = urls[0]["url"].replace("deviceId=unknown", f"deviceId={dev}").replace("sid=&", f"sid={dev}&")
            cat = (c.get("category") or "").lower()
            if "test" in cat:
                continue
            raw.append({"name": c.get("name") or "", "alt": "", "country": "", "cats": our_cats(c.get("name", ""), [cat]),
                        "logo": ((c.get("colorLogoPNG") or c.get("logo") or {}).get("path") or ""), "url": u, "ref": "", "ua": "", "src": "pluto"})
    except Exception as e:
        print("live pluto:", e, file=sys.stderr)
    for h, name, cc, cats in YT_LIVE:                         # official YouTube lives
        raw.append({"name": name, "alt": h, "country": cc, "cats": cats, "logo": "", "url": f"yt:{h}", "ref": "", "ua": "", "src": "youtube"})
    return raw


def live_alive(st):
    """Does the stream answer right now?"""
    if st["url"].startswith("yt:"):
        return bool(yt_resolve(st["url"]))
    import urllib.request as ur
    hdrs = {"User-Agent": st.get("ua") or BROWSER_UA}
    if st.get("ref"):
        hdrs["Referer"] = st["ref"]
    try:
        with ur.urlopen(ur.Request(st["url"], headers=hdrs), timeout=10) as r:
            head = r.read(2048)
            ctype = (r.headers.get("Content-Type") or "").lower()
        return b"#EXTM3U" in head or "video" in ctype or "mpegurl" in ctype or head[:1] == b"\x47"
    except Exception:
        return False


def yt_resolve(ref):
    """yt:@handle (its live) or yt:https://youtube.com/watch?v=… → a playable URL (cached 1 h). Plays only via the server."""
    got = _ytcache.get(ref)
    if got and time.time() - got[1] < 3600:
        return got[0]
    target = ref[3:]
    if target.startswith("@"):
        target = f"https://www.youtube.com/{target}/live"
    try:
        out = subprocess.run([YTDLP, "-g", "--no-warnings", "--no-playlist", "-f",
                              "best[height<=720][vcodec!=none][acodec!=none]/18/best", target],
                             capture_output=True, text=True, timeout=60).stdout.strip().splitlines()
    except Exception:
        out = []
    url = out[0] if out and out[0].startswith("http") else ""
    _ytcache[ref] = (url, time.time())
    return url


def yt_vod(kind):
    """Latest uploads of the official channels for [kind] (cached 1 h)."""
    got = _vodcache.get(kind)
    if got and time.time() - got[1] < 3600:
        return got[0]
    import concurrent.futures

    def one(entry):
        h, label = entry
        try:
            out = subprocess.run([YTDLP, "-J", "--flat-playlist", "--playlist-end", "10", "--no-warnings",
                                  f"https://www.youtube.com/{h}/videos"], capture_output=True, text=True, timeout=90).stdout
            d = json.loads(out or "{}")
        except Exception:
            return []
        return [{"title": e.get("title") or "", "channel": label, "id": e.get("id"), "dur": int(e.get("duration") or 0),
                 "url": f"yt:https://www.youtube.com/watch?v={e.get('id')}",
                 "thumb": f"https://i.ytimg.com/vi/{e.get('id')}/mqdefault.jpg"} for e in d.get("entries") or [] if e.get("id")]
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        rows = [x for lst in pool.map(one, YT_VOD.get(kind, [])) for x in lst]
    _vodcache[kind] = (rows, time.time())
    return rows


def live_refresh():
    """Gathers every source, merges duplicates into one channel with several links, tries every link (daily)."""
    if _live["checking"]:
        return
    _live["checking"] = True
    try:
        raw = live_sources()
        chans = {}
        for r in raw:
            key = (norm_ar(r["name"]), r["country"])
            c = chans.get(key)
            if not c:
                c = chans[key] = {"id": hashlib.sha1(f"{key}".encode()).hexdigest()[:10], "name": r["name"], "alt": r["alt"],
                                  "country": r["country"], "cats": set(), "logo": r["logo"], "urls": [], "src": r["src"]}
            c["cats"].update(r["cats"])
            c["logo"] = c["logo"] or r["logo"]
            if all(u["u"] != r["url"] for u in c["urls"]):
                c["urls"].append({"u": r["url"], "r": r["ref"], "a": r["ua"]})
        items = list(chans.values())
        for c in items:
            c["cats"] = sorted(c["cats"])
            c["search"] = norm_ar(f"{c['name']} {c['alt']}")
        if not _live["items"]:
            _live.update(items=items)
        import concurrent.futures
        flat = [(c, u) for c in items for u in c["urls"]]
        with concurrent.futures.ThreadPoolExecutor(48) as pool:
            oks = list(pool.map(lambda cu: live_alive({"url": cu[1]["u"], "ref": cu[1]["r"], "ua": cu[1]["a"]}), flat))
        for (c, u), ok in zip(flat, oks):
            u["ok"] = ok
        alive = []
        for c in items:
            c["urls"] = [{k: v for k, v in u.items() if k != "ok"} for u in c["urls"] if u.get("ok")]
            if c["urls"]:
                alive.append(c)
        tmp = LIVE_FILE + ".tmp"
        with open(tmp, "w") as f:
            json.dump({"t": int(time.time()), "items": alive}, f, ensure_ascii=False)
        os.replace(tmp, LIVE_FILE)
        _live.update(items=alive, t=time.time())
        print(f"live: {len(alive)} of {len(items)} channels work", flush=True)
    except Exception as e:
        print("live refresh:", e, file=sys.stderr, flush=True)
    finally:
        _live["checking"] = False


def live_worker():
    try:
        with open(LIVE_FILE) as f:
            d = json.load(f)
        if d["items"] and "urls" in d["items"][0]:
            _live.update(items=d["items"], t=d["t"])
    except Exception:
        pass
    while True:
        if time.time() - _live["t"] > 20 * 3600:
            if os.path.exists(YTDLP):
                subprocess.run([YTDLP, "-U"], capture_output=True, timeout=120)
            live_refresh()
        time.sleep(1800)


def live_card(c):
    return {"id": c["id"], "name": c["name"], "country": c["country"], "cats": c["cats"], "logo": c["logo"], "urls": c["urls"][:4], "src": c["src"]}


def live_match(c, country, cat, words):
    if country == "arab":
        if c["country"] not in ARAB:
            return False
    elif country == "world":
        pass
    elif country and c["country"] != country:
        return False
    if cat and cat not in c["cats"]:
        return False
    return all(w in c["search"] for w in words)


def live_list(q):
    items = _live["items"]
    text = norm_ar(q.get("q", ""))
    words = [TRANSLIT.get(w, w) for w in ([text] if text in TRANSLIT else text.split())] if text else []
    out = [c for c in items if live_match(c, q.get("country", ""), q.get("cat", ""), words)]
    out.sort(key=lambda c: (c["country"] not in ARAB, c["src"] == "pluto", c["name"].lower()))
    countries = {}
    for c in items:
        countries[c["country"]] = countries.get(c["country"], 0) + 1
    return {"items": [live_card(c) for c in out[:int(q.get("limit", "500"))]], "total": len(out), "all": len(items),
            "updated": int(_live["t"]), "checking": _live["checking"], "countries": countries}


def live_home():
    """Rows for the live screen: what matters most first."""
    items = _live["items"]
    def row(title, cat, country="", key=""):
        got = [c for c in items if live_match(c, country, cat, [])]
        got.sort(key=lambda c: (c["country"] not in ARAB, c["src"] == "pluto", c["name"].lower()))
        return {"title": title, "cat": cat, "country": country, "key": key or f"{country}:{cat}", "items": [live_card(c) for c in got[:40]], "total": len(got)}
    rows = [row("🎌 أنمي", "anime", "world"), row("🧸 كرتون عربي", "cartoon", "arab"), row("🧸 كرتون وأطفال من العالم", "cartoon", "world"),
            row("⚽ رياضة عربي", "sports", "arab"), row("⚽ رياضة من العالم", "sports", "world"), row("📰 أخبار عربي", "news", "arab"),
            row("🕌 قرآن ودين", "religious", "arab"), row("🎬 أفلام", "movies", "world"), row("📺 مسلسلات", "series", "world"),
            row("🌍 وثائقي", "documentary", "world")]
    countries = {}
    for c in items:
        if c["country"]:
            countries[c["country"]] = countries.get(c["country"], 0) + 1
    return {"rows": [r for r in rows if r["items"]], "countries": countries, "all": len(items), "checking": _live["checking"],
            "youtube": os.path.exists(YTDLP)}


def live_logo(u):
    """A channel logo (or video picture), shrunk once to a tiny WebP and kept."""
    if not u.startswith("http"):
        return None
    os.makedirs(LOGO_DIR, exist_ok=True)
    path = os.path.join(LOGO_DIR, hashlib.sha1(u.encode()).hexdigest() + ".webp")
    if not os.path.exists(path):
        try:
            subprocess.run([FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-user_agent", BROWSER_UA, "-i", u,
                            "-frames:v", "1", "-vf", "scale=160:-2", "-c:v", "libwebp", "-quality", "55", path],
                           capture_output=True, timeout=30)
        except Exception:
            return None
    try:
        with open(path, "rb") as f:
            return f.read() or None
    except OSError:
        return None


# ───────────────────────── seek preview: one small picture at a time ─────────────────────────
_frames = {}          # (source, 5-second bucket) -> jpeg bytes
_frames_lock = threading.Lock()


def frame_source(q):
    """(input, headers) for /frame: a torrent file, a prepared film, Telegram, or a web video."""
    if q.get("hash"):
        auth = ts_auth_header()
        return stream_url(q["hash"], q.get("index", "0")), (f"Authorization: {auth}\r\n" if auth else "")
    u = q.get("u", "")
    pu = urllib.parse.urlparse(u)
    if pu.port == PORT and pu.path.startswith("/prep/file/"):
        jid = pu.path.rsplit("/", 1)[-1]
        return (prep_file(jid), "") if jid.isalnum() else (None, "")
    tg = tg_internal(u)
    if tg:
        return tg, ""
    if u.startswith("yt:"):
        return (yt_resolve(u) or None), ""
    return (u, web_headers(q)) if public_url(u) else (None, "")


def frame_at(q):
    src, headers = frame_source(q)
    if not src:
        return None
    t = max(0.0, float(q.get("t", "0") or 0))
    key = (src, int(t // 5))
    with _frames_lock:
        if key in _frames:
            return _frames[key]
    cmd = [FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin", "-ss", f"{t:.2f}"]
    if headers:
        cmd += ["-headers", headers]
    cmd += ["-i", src, "-map", "0:v:0", "-frames:v", "1", "-vf", "scale=240:-2", "-q:v", "9",
            "-f", "image2", "-c:v", "mjpeg", "pipe:1"]
    try:
        data = subprocess.run(cmd, capture_output=True, timeout=20).stdout
    except subprocess.TimeoutExpired:
        return None
    if not data:
        return None
    with _frames_lock:
        _frames[key] = data
        while len(_frames) > 600:
            _frames.pop(next(iter(_frames)))
    return data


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
            if q.get("stream") == "1" and prowlarr_key():
                # One JSON line per site as it answers, then {"done": …}.
                self.send_response(200)
                self.send_header("Content-Type", "application/x-ndjson")
                self.send_header("Connection", "close")
                self.end_headers()
                self.close_connection = True

                def emit(obj):
                    self.wfile.write((json.dumps(obj, ensure_ascii=False) + "\n").encode())
                    self.wfile.flush()
                res = search(qs, dub=q.get("dub") == "1", emit=emit)
                try:
                    emit({"done": True, "errors": res["errors"]})
                except Exception:
                    pass
                return
            res = search(qs, dub=q.get("dub") == "1")
            if res is None:
                return self.send_json(503, {"error": "search not installed"})
            return self.send_json(200, res)
        if u.path.startswith("/tg/"):
            return self.tg_proxy(u)
        if u.path == "/live/home":
            if not _live["items"] and not _live["checking"]:
                threading.Thread(target=live_refresh, daemon=True).start()
            return self.send_json(200, live_home())
        if u.path == "/live/vod":
            return self.send_json(200, {"items": yt_vod(q.get("kind", "sports")) if os.path.exists(YTDLP) else [], "youtube": os.path.exists(YTDLP)})
        if u.path == "/live/logo":
            data = live_logo(q.get("u", ""))
            if not data:
                return self.send_json(404, {"error": "no logo"})
            self.send_response(200)
            self.send_header("Content-Type", "image/webp")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "max-age=604800")
            self.end_headers()
            self.wfile.write(data)
            return
        if u.path == "/live/list":
            if not _live["items"] and not _live["checking"]:
                threading.Thread(target=live_refresh, daemon=True).start()
            return self.send_json(200, live_list(q))
        if u.path == "/frame":
            data = frame_at(q)
            if not data:
                return self.send_json(404, {"error": "no frame"})
            self.send_response(200)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "max-age=86400")
            self.end_headers()
            self.wfile.write(data)
            return
        if u.path == "/prep/add":
            try:
                return self.send_json(200, prep_add(q))
            except ValueError as e:
                return self.send_json(400, {"error": str(e)})
        if u.path == "/prep/list":
            jobs = sorted(prep_jobs(), key=lambda j: -j.get("added", 0))
            return self.send_json(200, {"jobs": jobs, "max_gb": PREP_MAX_GB})
        if u.path == "/prep/del":
            prep_delete(q.get("id", ""))
            return self.send_json(200, {"ok": True})
        if u.path.startswith("/prep/file/"):
            jid = u.path.rsplit("/", 1)[-1]
            if not jid.isalnum():
                return self.send_json(400, {"error": "bad id"})
            return self.send_file(prep_file(jid), "video/mp4")
        if u.path in ("/txu", "/infou"):
            src = q.get("u", "")
            tg = tg_internal(src)
            if tg:
                src, q["hd"] = tg, ""
            elif src.startswith("yt:"):
                src, q["hd"] = yt_resolve(src), ""
                if not src:
                    return self.send_json(502, {"error": "youtube said no"})
            elif not public_url(src):
                return self.send_json(400, {"error": "bad url"})
            if u.path == "/infou":
                try:
                    return self.send_json(200, probe_web(src, web_headers(q)))
                except Exception as e:
                    return self.send_json(500, {"error": str(e)})
            return self.transcode_input(src, web_headers(q), "web|" + src, q.get("p", "480"),
                                        float(q.get("ss", "0") or 0), int(q.get("a", "0") or 0))
        if u.path == "/probe":
            return self.send_json(200, probe_audio(q.get("magnet", "")))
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

    def send_file(self, path, ctype):
        """A file with Range support (seeking)."""
        try:
            size = os.path.getsize(path)
        except OSError:
            return self.send_json(404, {"error": "not ready"})
        start, end, partial = 0, size - 1, False
        m = __import__("re").match(r"bytes=(\d*)-(\d*)", self.headers.get("Range", ""))
        if m and (m.group(1) or m.group(2)):
            if m.group(1):
                start = int(m.group(1))
                end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
            else:
                start = max(0, size - int(m.group(2)))
            partial = True
            if start >= size:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if self.command == "HEAD":
            return
        try:
            with open(path, "rb") as f:
                f.seek(start)
                left = end - start + 1
                while left > 0:
                    chunk = f.read(min(256 * 1024, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def tg_proxy(self, u):
        """Passes /tg/… through to bath-tg (Telegram), streaming, with Range for seeking."""
        import http.client
        pu = urllib.parse.urlparse(TG_URL)
        conn = http.client.HTTPConnection(pu.hostname, pu.port, timeout=90)
        hdrs = {k: v for k, v in (("Range", self.headers.get("Range")),) if v}
        try:
            conn.request("GET", u.path[3:] + ("?" + u.query if u.query else ""), headers=hdrs)
            r = conn.getresponse()
        except OSError:
            return self.send_json(503, {"error": "telegram not installed"})
        self.send_response(r.status)
        for k in ("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Cache-Control"):
            if r.getheader(k):
                self.send_header(k, r.getheader(k))
        if not r.getheader("Content-Length"):
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        try:
            while True:
                chunk = r.read(64 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        finally:
            conn.close()

    def transcode(self, h, i, p, ss, audio=0):
        auth = ts_auth_header()
        self.transcode_input(stream_url(h, i), f"Authorization: {auth}\r\n" if auth else "", f"{h}|{i}", p, ss, audio)

    def transcode_input(self, src, headers, ident, p, ss, audio=0):
        """Shrinks [src] (a TorrServer stream or a web video) live into MPEG-TS."""
        height, crf, maxrate, abr = PROFILES.get(p, PROFILES["480"])
        cmd = [FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin"]
        if ss > 0:
            cmd += ["-ss", f"{ss:.3f}"]
        if headers:
            cmd += ["-headers", headers]
        if ".m3u8" in src.split("?")[0].lower():
            cmd += ["-allowed_extensions", "ALL", "-protocol_whitelist", "file,http,https,tcp,tls,crypto"]
        cmd += [
            "-i", src,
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
        key = f"{self.client_address[0]}|{ident}"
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
    threading.Thread(target=prep_worker, daemon=True).start()
    threading.Thread(target=live_worker, daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    srv.daemon_threads = True
    signal.signal(signal.SIGTERM, lambda *_: os._exit(0))   # shutdown() from the serving thread would deadlock
    print(f"bath-tx on :{PORT} (ffmpeg {FFMPEG}, cores {os.cpu_count()})", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
