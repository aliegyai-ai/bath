"""
mitmproxy addon for «بث»: the in-app browser goes through this proxy (inside the VPN), and it
shrinks what comes back so the phone's data plan lasts:

  • images (jpeg/png/webp) → smaller WebP (max 1280 px wide, quality 45)
  • text (html/css/js/json) that the site sent uncompressed → gzip

Counts what came in vs what went out in stats.json (bath-tx shows it to the app).
"""
import io
import json
import os
import threading
import time

from mitmproxy import http

try:
    from PIL import Image
except ImportError:  # still useful for gzip without Pillow
    Image = None

STATS = os.environ.get("BATH_SHRINK_STATS", "/opt/bath-proxy/stats.json")
MAX_W = int(os.environ.get("BATH_SHRINK_MAXW", "1280"))
QUALITY = int(os.environ.get("BATH_SHRINK_Q", "45"))
IMG_TYPES = ("image/jpeg", "image/jpg", "image/png", "image/webp")
TEXT_TYPES = ("text/", "application/javascript", "application/json", "application/x-javascript", "image/svg+xml")

_lock = threading.Lock()
_stats = {"day": time.strftime("%Y-%m-%d"), "in": 0, "out": 0, "images": 0, "total_in": 0, "total_out": 0}
try:
    with open(STATS) as f:
        _stats.update(json.load(f))
except Exception:
    pass
_last_save = 0.0


def _count(before: int, after: int, image: bool = False):
    global _last_save
    with _lock:
        today = time.strftime("%Y-%m-%d")
        if _stats.get("day") != today:
            _stats.update(day=today, **{"in": 0, "out": 0, "images": 0})
        _stats["in"] += before
        _stats["out"] += after
        _stats["total_in"] += before
        _stats["total_out"] += after
        if image:
            _stats["images"] += 1
        if time.time() - _last_save > 5:
            _last_save = time.time()
            try:
                tmp = STATS + ".tmp"
                with open(tmp, "w") as f:
                    json.dump(_stats, f)
                os.replace(tmp, STATS)
            except Exception:
                pass


def _shrink_image(data: bytes):
    if Image is None or len(data) < 8_000:
        return None
    try:
        im = Image.open(io.BytesIO(data))
        if getattr(im, "is_animated", False):
            return None                      # animated: leave it
        im.load()
        if im.width > MAX_W:
            h = max(1, round(im.height * MAX_W / im.width))
            im = im.resize((MAX_W, h), Image.BILINEAR)
        has_alpha = im.mode in ("RGBA", "LA") or (im.mode == "P" and "transparency" in im.info)
        im = im.convert("RGBA" if has_alpha else "RGB")
        out = io.BytesIO()
        im.save(out, "WEBP", quality=QUALITY, method=4)
        b = out.getvalue()
        return b if len(b) < len(data) * 0.9 else None
    except Exception:
        return None


class Shrink:
    def response(self, flow: http.HTTPFlow):
        r = flow.response
        if r is None or r.status_code != 200:
            return
        ctype = (r.headers.get("content-type") or "").lower().split(";")[0].strip()
        raw = r.raw_content or b""
        if not raw:
            return

        if ctype in IMG_TYPES:
            data = r.content or b""
            small = _shrink_image(data)
            if small:
                r.headers.pop("content-encoding", None)
                r.content = small
                r.headers["content-type"] = "image/webp"
                r.headers["x-bath-shrink"] = f"{len(data)}->{len(small)}"
                _count(len(raw), len(small), image=True)
            else:
                _count(len(raw), len(raw))
            return

        if ctype.startswith(TEXT_TYPES) and "content-encoding" not in r.headers and len(raw) > 1_400:
            accept = (flow.request.headers.get("accept-encoding") or "").lower()
            if "gzip" in accept:
                r.encode("gzip")
                _count(len(raw), len(r.raw_content or b""))
                return

        _count(len(raw), len(raw))


addons = [Shrink()]
