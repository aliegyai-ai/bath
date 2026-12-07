"""
Sets up Prowlarr for «بث»: FlareSolverr (for Cloudflare sites) + public torrent sites, keeping only
the ones that answer. Run by setup-search.sh; safe to run again (adds what's missing).

Usage: python3 search_setup.py <api-key> [--all] [--bitmagnet]
  --all        every public torrent site Prowlarr knows (kept only if it answers)
  --bitmagnet  add your own DHT index (bitmagnet) as a site
"""
import concurrent.futures
import json
import sys
import time
import urllib.error
import urllib.request

API = "http://127.0.0.1:9696/api/v1"
KEY = sys.argv[1]
ALL = "--all" in sys.argv
BITMAGNET = "--bitmagnet" in sys.argv

# Well-known public sites (matched against Prowlarr's definition names). Arabic sites are added too.
WANTED = [
    "1337x", "thepiratebay", "yts", "eztv", "limetorrents", "nyaasi", "knaben", "bitsearch",
    "torrentdownloads", "torlock", "kickasstorrents", "magnetdownload", "therarbg", "uindex",
    "torrentgalaxy", "internetarchive", "solidtorrents", "glodls", "torrentdownload",
    "badasstorrents", "btdig", "torrentproject", "zooqle", "torrentfunk", "idope", "rutor",
    "anidex", "tokyotosho", "showrss", "ext", "torrent9", "cpasbien", "isohunt",
]


def call(method, path, body=None, timeout=90):
    req = urllib.request.Request(API + path, method=method, headers={"X-Api-Key": KEY, "Content-Type": "application/json"},
                                 data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"null")
        except Exception:
            return e.code, None
    except Exception:            # timeout / connection: treat as "didn't work" and go on
        return 0, None


def wait_ready():
    for _ in range(90):
        try:
            st, _ = call("GET", "/system/status", timeout=5)
            if st == 200:
                return True
        except Exception:
            pass
        time.sleep(2)
    return False


def main():
    if not wait_ready():
        print("Prowlarr مش بيرد"); sys.exit(1)

    # Tag + FlareSolverr proxy
    _, tags = call("GET", "/tag")
    tag = next((t for t in tags or [] if t["label"] == "flaresolverr"), None)
    if not tag:
        _, tag = call("POST", "/tag", {"label": "flaresolverr"})
    _, proxies = call("GET", "/indexerProxy")
    if not any(p.get("implementation") == "FlareSolverr" for p in proxies or []):
        _, schemas = call("GET", "/indexerProxy/schema")
        fs = next(s for s in schemas if s.get("implementation") == "FlareSolverr")
        fs["name"] = "FlareSolverr"
        fs["tags"] = [tag["id"]]
        for f in fs["fields"]:
            if f["name"] == "host":
                f["value"] = "http://bath-flaresolverr:8191/"
            if f["name"] == "requestTimeout":
                f["value"] = 60
        st, _ = call("POST", "/indexerProxy?forceSave=true", fs)
        print("FlareSolverr:", "✓" if st in (200, 201) else f"✗ ({st})")

    _, existing = call("GET", "/indexer")
    have = {i.get("definitionName", "").lower() for i in existing or []}
    _, schemas = call("GET", "/indexer/schema")
    chosen = []
    for s in schemas or []:
        if s.get("privacy") != "public" or s.get("protocol") != "torrent":
            continue
        dn = (s.get("definitionName") or "").lower()
        lang = (s.get("language") or "").lower()
        if dn in have:
            continue
        if ALL or any(w == dn or dn.startswith(w) for w in WANTED) or lang.startswith("ar"):
            chosen.append(s)
    print(f"هجرّب {len(chosen)} موقع جديد…", flush=True)

    ok, bad = [], []

    def add(s):
        s.update(enable=True, appProfileId=1, priority=25, tags=[])
        name = s.get("name") or s.get("definitionName")
        st, _ = call("POST", "/indexer", s, timeout=60)
        if st not in (200, 201):
            s["tags"] = [tag["id"]]          # maybe behind Cloudflare
            st, _ = call("POST", "/indexer", s, timeout=100)
        (ok if st in (200, 201) else bad).append(name)
        print(("✓ " if st in (200, 201) else "✗ ") + name, flush=True)

    with concurrent.futures.ThreadPoolExecutor(6) as pool:
        list(pool.map(add, chosen))

    if BITMAGNET and "bitmagnet" not in {(i.get("name") or "").lower() for i in existing or []}:
        g = next((s for s in schemas or [] if (s.get("definitionName") or "").lower() in ("torznab", "generic-torznab")
                  or s.get("implementation") == "Torznab"), None)
        if g:
            g.update(name="bitmagnet", enable=True, appProfileId=1, priority=1, tags=[])
            for f in g.get("fields", []):
                if f["name"] == "baseUrl":
                    f["value"] = "http://bath-bitmagnet:3333/torznab"
                if f["name"] == "apiPath":
                    f["value"] = "/api"
            st, body = call("POST", "/indexer?forceSave=true", g, timeout=60)
            print("bitmagnet (محركك):", "✓" if st in (200, 201) else f"✗ ({st}) {str(body)[:200]}", flush=True)

    _, now = call("GET", "/indexer")
    print(f"\nمواقع شغالة دلوقتي: {len(now or [])}")
    print("ما اشتغلش (اتساب):", ", ".join(bad) if bad else "مفيش")


if __name__ == "__main__":
    main()
