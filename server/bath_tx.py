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
    """{"duration": seconds, "vcodec": "h264"/"hevc"/…} — HEVC is too heavy for this server to shrink live."""
    key = (h, int(i))
    if key in _info_cache:
        return _info_cache[key]
    auth = ts_auth_header()
    cmd = [FFPROBE, "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", "-select_streams", "v:0"]
    if auth:
        cmd += ["-headers", f"Authorization: {auth}\r\n"]
    cmd += [stream_url(h, i)]
    out = json.loads(subprocess.run(cmd, capture_output=True, timeout=90).stdout or b"{}")
    dur = float(out.get("format", {}).get("duration") or 0)
    streams = out.get("streams") or [{}]
    info = {"duration": dur, "vcodec": streams[0].get("codec_name", ""), "height": streams[0].get("height", 0)}
    if dur > 0:
        _info_cache[key] = info
    return info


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
            return self.transcode(h, i, q.get("p", "480"), float(q.get("ss", "0") or 0))
        self.send_json(404, {"error": "not found"})

    def transcode(self, h, i, p, ss):
        height, crf, maxrate, abr = PROFILES.get(p, PROFILES["480"])
        auth = ts_auth_header()
        cmd = [FFMPEG, "-hide_banner", "-loglevel", "error", "-nostdin"]
        if ss > 0:
            cmd += ["-ss", f"{ss:.3f}"]
        if auth:
            cmd += ["-headers", f"Authorization: {auth}\r\n"]
        cmd += [
            "-i", stream_url(h, i),
            "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn",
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
