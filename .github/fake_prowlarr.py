"""A stand-in for Prowlarr in the automatic tests (answers /api/v1/search like the real one)."""
import json
import urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer

SINTEL = "08ada5a7a6183aae1e09d831df6748d566095a10"


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.headers.get("X-Api-Key") != "testkey":
            self.send_response(401); self.end_headers(); return
        q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query).get("query", [""])[0]
        data = [
            {"title": "Sintel 2010 720p x264 BluRay", "size": 700_000_000, "seeders": 240, "leechers": 5,
             "indexer": "YTS", "infoHash": SINTEL, "protocol": "torrent", "publishDate": "2024-05-01T00:00:00Z"},
            {"title": "Sintel 2010 1080p HEVC x265", "size": 1_200_000_000, "seeders": 90, "indexer": "1337x",
             "infoHash": "a" * 40, "protocol": "torrent"},
            {"title": f"Sintel مدبلج عربي 720p ({q})", "size": 650_000_000, "seeders": 15, "indexer": "Arab",
             "infoHash": "b" * 40, "protocol": "torrent"},
        ]
        b = json.dumps(data).encode()
        self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)


HTTPServer(("127.0.0.1", 9696), H).serve_forever()
