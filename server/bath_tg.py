#!/usr/bin/env python3
"""
bath-tg — تليجرام لتطبيق «بث» (حساب احتياطي متسجّل على السيرفر).

بيسمع على 127.0.0.1:8092 بس (من جوّه السيرفر)، والتطبيق بيوصله من خلال bath-tx (/tg/…) بنفس الباسورد.

  GET /status                       → {"ok": true, "me": "الاسم"}  أو 503 لو مش متسجّل
  GET /search?q=a|b&dub=1           → {"hits": [...], "channels": [...]}  فيديوهات من القنوات اللي انت فيها + قنوات عامة
  GET /recent?c=ID&limit=30         → {"hits": [...]}  آخر فيديوهات قناة
  GET /chats                        → {"chats": [...]}  القنوات والجروبات اللي الحساب فيها
  GET /join?link=t.me/…             → {"ok": true, "title": …}
  GET /leave?c=ID                   → {"ok": true}
  GET /file?c=ID&m=MSG              → الفيديو نفسه (بيدعم Range، يعني تقديم وتأخير)
  GET /thumb?c=ID&m=MSG             → صورة مصغّرة
"""
import asyncio, json, os, re, sys, time
from aiohttp import web
from telethon import TelegramClient, functions, types, utils
from telethon.errors import RPCError

DIR = os.environ.get("BATH_TG_DIR", "/opt/bath-tg")
PORT = int(os.environ.get("TG_PORT", "8092"))
CHUNK = 512 * 1024          # Telegram wants offsets/limits that divide 1 MB
MIN_SIZE = 8 * 1024 * 1024  # shorter clips are noise
DUB = re.compile(r"مدبلج|دبلج|بالعربي|بالعربية|عربي|arabic|\bdub", re.I)
VIDEO_EXT = (".mp4", ".mkv", ".avi", ".m4v", ".mov", ".webm", ".ts")

client = None
_msgs = {}      # (chat, msg) -> (time, message)
_thumbs = {}    # (chat, msg) -> bytes


def load_api():
    with open(os.path.join(DIR, "api.json")) as f:
        a = json.load(f)
    return int(a["api_id"]), a["api_hash"]


def is_video(msg):
    f = msg.file
    if not f or not msg.document:
        return False
    mime = (f.mime_type or "").lower()
    name = (f.name or "").lower()
    return mime.startswith("video/") or mime == "application/x-matroska" or name.endswith(VIDEO_EXT)


def chat_title(chat):
    return utils.get_display_name(chat) if chat else ""


def hit(msg, chat=None):
    chat = chat or msg.chat
    f = msg.file
    caption = (msg.message or "").strip()
    first = next((ln.strip() for ln in caption.splitlines() if ln.strip()), "")
    title = (f.name or "").rsplit(".", 1)[0] if f.name else ""
    if not title or (first and len(first) > 3 and not title.lower().startswith(("video", "vid_"))):
        title = first or title
    ct = chat_title(chat)
    return {
        "c": str(utils.get_peer_id(msg.peer_id)),
        "m": msg.id,
        "title": (title or ct or "فيديو")[:200],
        "caption": caption[:300],
        "chat": ct,
        "user": getattr(chat, "username", None) or "",
        "size": f.size or 0,
        "dur": int(f.duration or 0),
        "h": int(f.height or 0),
        "date": int(msg.date.timestamp()) if msg.date else 0,
        "views": msg.views or 0,
        "dub": bool(DUB.search(f"{title} {caption} {ct}")),
        "thumb": bool(getattr(msg.document, "thumbs", None)),
    }


def remember(msg):
    _msgs[(str(utils.get_peer_id(msg.peer_id)), msg.id)] = (time.time(), msg)
    if len(_msgs) > 3000:
        for k in sorted(_msgs, key=lambda k: _msgs[k][0])[:1000]:
            _msgs.pop(k, None)


async def get_msg(c, m):
    key = (str(c), int(m))
    got = _msgs.get(key)
    if got and time.time() - got[0] < 3600:
        return got[1]
    msg = await client.get_messages(int(c), ids=int(m))
    if not msg or not msg.document:
        raise web.HTTPNotFound(text="no such video")
    remember(msg)
    return msg


async def videos_in(entity, q=None, limit=40):
    """Videos (and mkv/mp4 sent as files) in one chat, or in every chat you're in when entity is None."""
    out = []
    for flt in (types.InputMessagesFilterVideo(), types.InputMessagesFilterDocument()):
        try:
            async for msg in client.iter_messages(entity, search=q or None, filter=flt, limit=limit):
                if is_video(msg) and (msg.file.size or 0) >= MIN_SIZE:
                    remember(msg)
                    out.append(msg)
        except RPCError as e:
            print("search:", type(e).__name__, e, file=sys.stderr)
    return out


async def do_search(queries, dub):
    queries = [q.strip() for q in queries if q.strip()]
    if dub:
        queries = [x for q in queries for x in (f"{q} مدبلج", q)]
    queries = list(dict.fromkeys(queries))[:6]
    msgs, channels, seen_ch = [], [], set()

    async def one(q):
        msgs.extend(await videos_in(None, q))                     # everything you joined
        try:                                                      # public channels by name
            res = await client(functions.contacts.SearchRequest(q=q, limit=8))
        except RPCError:
            return
        chans = [c for c in res.chats if isinstance(c, types.Channel)]
        for ch in chans:
            cid = str(utils.get_peer_id(ch))
            if cid in seen_ch:
                continue
            seen_ch.add(cid)
            channels.append({"c": cid, "title": ch.title, "user": ch.username or "",
                             "members": getattr(ch, "participants_count", 0) or 0,
                             "joined": not ch.left, "dub": bool(DUB.search(ch.title or ""))})
        for ch in [c for c in chans if c.left][:4]:               # look inside the ones you're not in
            msgs.extend(await videos_in(ch, q, limit=20))

    try:
        await asyncio.wait_for(asyncio.gather(*(one(q) for q in queries), return_exceptions=True), 25)
    except asyncio.TimeoutError:
        pass
    seen, hits = set(), []
    for msg in msgs:
        h = hit(msg)
        k = (h["c"], h["m"])
        if k in seen:
            continue
        seen.add(k)
        hits.append(h)
    hits.sort(key=lambda h: (not h["dub"] if dub else 0, -h["views"], -h["size"]))
    channels.sort(key=lambda c: (not c["dub"], -c["members"]))
    return {"hits": hits[:120], "channels": channels[:15]}


# ───────────────────────── HTTP ─────────────────────────
def j(obj, status=200):
    return web.json_response(obj, status=status, dumps=lambda o: json.dumps(o, ensure_ascii=False))


@web.middleware
async def guard(req, handler):
    if req.path != "/status" and not await client.is_user_authorized():
        return j({"error": "telegram not logged in"}, 503)
    try:
        return await handler(req)
    except web.HTTPException:
        raise
    except (ValueError, KeyError) as e:
        return j({"error": f"bad request: {e}"}, 400)
    except RPCError as e:
        return j({"error": f"{type(e).__name__}: {e}"}, 502)


async def status(req):
    if not client.is_connected():
        await client.connect()
    if not await client.is_user_authorized():
        return j({"ok": False, "error": "not logged in"}, 503)
    me = await client.get_me()
    return j({"ok": True, "me": utils.get_display_name(me)})


async def search(req):
    qs = (req.query.get("q") or "").split("|")
    return j(await do_search(qs, req.query.get("dub") == "1"))


LINK = re.compile(r"(?:https?://)?(?:t\.me|telegram\.me)/(?:c/)?([\w+-]+)(?:/(\d+))?", re.I)


async def entity_of(req):
    u = (req.query.get("u") or "").strip()
    try:
        return await client.get_entity(int(req.query["c"]))
    except (ValueError, KeyError):
        if not u:
            raise
        return await client.get_entity(u)


async def recent(req):
    """Latest videos of a channel. Many channels post links (to files in other channels), not the files
    themselves — those links come back too, so the app can follow them."""
    entity = await entity_of(req)
    limit = min(int(req.query.get("limit", "40")), 100)
    hits, links, seen_links, scanned, media = [], [], set(), 0, 0
    async for msg in client.iter_messages(entity, limit=400):
        scanned += 1
        if msg.media:
            media += 1
        if msg.document and is_video(msg) and (msg.file.size or 0) >= 1024 * 1024:
            remember(msg)
            hits.append(hit(msg, entity))
            if len(hits) >= limit:
                break
        text = msg.message or ""
        urls = [text]
        for e in msg.entities or []:
            if getattr(e, "url", None):
                urls.append(e.url)
        for b in (getattr(msg.reply_markup, "rows", None) or []):
            for btn in b.buttons:
                if getattr(btn, "url", None):
                    urls.append(btn.url)
        for t in urls:
            for m in LINK.finditer(t):
                key = m.group(0).lower()
                if key in seen_links or m.group(1).lower() in ("joinchat", "share", "addstickers", "proxy"):
                    continue
                seen_links.add(key)
                if len(links) < 40:
                    links.append({"link": m.group(0), "user": m.group(1), "msg": int(m.group(2) or 0),
                                  "text": next((ln.strip() for ln in text.splitlines() if ln.strip()), "")[:120]})
    return j({"title": chat_title(entity), "hits": hits, "links": links, "scanned": scanned, "media": media})


INVITE = re.compile(r"(?:t\.me|telegram\.me)/(?:joinchat/|\+)([\w-]+)", re.I)
AUTO = os.path.join(DIR, "auto.json")   # private one-film channels joined just to watch → cleaned up later


def auto_list():
    try:
        with open(AUTO) as f:
            return json.load(f)
    except Exception:
        return {}


def auto_save(d):
    with open(AUTO, "w") as f:
        json.dump(d, f)


def channel_json(ent):
    return {"c": str(utils.get_peer_id(ent)), "title": chat_title(ent), "user": getattr(ent, "username", None) or "",
            "members": getattr(ent, "participants_count", 0) or 0, "joined": True,
            "dub": bool(DUB.search(chat_title(ent))), "auto": str(utils.get_peer_id(ent)) in auto_list()}


async def open_invite(code):
    """A private channel's invite: peek in if allowed, otherwise join it (remembered as «auto»).
    Returns the chat, or a dict with "pending" when the owner has to approve."""
    info = await client(functions.messages.CheckChatInviteRequest(code))
    if isinstance(info, (types.ChatInviteAlready, types.ChatInvitePeek)):
        return info.chat
    try:
        r = await client(functions.messages.ImportChatInviteRequest(code))
    except RPCError as e:
        name = type(e).__name__
        if name == "InviteRequestSentError":
            return {"pending": True, "title": getattr(info, "title", "")}
        if name == "UserAlreadyParticipantError":
            return (await client(functions.messages.CheckChatInviteRequest(code))).chat
        raise
    ch = r.chats[0]
    d = auto_list()
    d[str(utils.get_peer_id(ch))] = int(time.time())
    auto_save(d)
    return ch


async def from_link(req):
    """t.me/<channel>/<msg> → that video (to play it), or the channel itself.
    Private invites (t.me/+…): enter the channel; if it holds a single film, that film."""
    inv = INVITE.search(req.query.get("link", ""))
    if inv:
        ch = await open_invite(inv.group(1))
        if isinstance(ch, dict):
            return j(ch)
        vids = await videos_in(ch, None, 10)
        if len(vids) == 1:
            return j({"hit": hit(vids[0], ch)})
        return j({"channel": channel_json(ch)})
    m = LINK.search(req.query.get("link", ""))
    if not m:
        return j({"error": "مش رابط تليجرام"}, 400)
    name, mid = m.group(1), int(m.group(2) or 0)
    ent = await client.get_entity(int("-100" + name) if name.isdigit() else name)
    if mid:
        msg = await client.get_messages(ent, ids=mid)
        if msg and msg.document and is_video(msg):
            remember(msg)
            return j({"hit": hit(msg, ent)})
    c = channel_json(ent)
    c["joined"] = not getattr(ent, "left", True)
    return j({"channel": c})


# ───────────────────────── «جديد في قنواتك» ─────────────────────────
SEEN = os.path.join(DIR, "seen.json")    # channel → last message id looked at
NEW = os.path.join(DIR, "new.json")      # new videos found (newest last)


def jload(path, default):
    try:
        with open(path) as f:
            return json.load(f)
    except Exception:
        return default


def jsave(path, obj):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, ensure_ascii=False)
    os.replace(tmp, path)


async def poll_new():
    """Looks at every channel you're in (not the one-film ones) for videos posted since last time."""
    seen, new, auto = jload(SEEN, {}), jload(NEW, []), auto_list()
    found = 0
    async for d in client.iter_dialogs(limit=400):
        if not d.is_channel or str(d.id) in auto:
            continue
        cid, top = str(d.id), (d.message.id if d.message else 0)
        last = seen.get(cid)
        if last is None or top <= last:
            seen[cid] = max(top, last or 0)        # just joined → start from now
            continue
        try:
            async for msg in client.iter_messages(d.entity, min_id=last, limit=40):
                if msg.document and is_video(msg) and (msg.file.size or 0) >= MIN_SIZE:
                    remember(msg)
                    h = hit(msg, d.entity)
                    h["at"] = int(time.time())
                    new.append(h)
                    found += 1
        except RPCError as e:
            print("poll:", d.name, type(e).__name__, file=sys.stderr)
        seen[cid] = top
        await asyncio.sleep(0.5)
    jsave(SEEN, seen)
    jsave(NEW, new[-400:])
    return found


async def poller():
    while True:
        try:
            if await client.is_user_authorized():
                n = await poll_new()
                if n:
                    print(f"new videos: {n}", flush=True)
        except Exception as e:
            print("poller:", e, file=sys.stderr)
        await asyncio.sleep(600)


async def new_videos(req):
    since = int(req.query.get("since", "0") or 0)
    return j({"hits": [h for h in reversed(jload(NEW, [])) if h.get("at", 0) > since][:100], "now": int(time.time())})


async def cleanup(req):
    """Leaves every private film channel that was joined just to watch."""
    d = auto_list()
    left = 0
    for cid in list(d):
        try:
            await client.delete_dialog(await client.get_entity(int(cid)))
            left += 1
        except Exception as e:
            print("cleanup:", cid, e, file=sys.stderr)
        d.pop(cid, None)
        await asyncio.sleep(1)
    auto_save(d)
    return j({"ok": True, "left": left})


async def chats(req):
    out, auto = [], auto_list()
    async for d in client.iter_dialogs(limit=300):
        if d.is_channel or d.is_group:
            out.append({"c": str(d.id), "title": d.name, "user": getattr(d.entity, "username", None) or "",
                        "dub": bool(DUB.search(d.name or "")), "auto": str(d.id) in auto})
    return j({"chats": out})


async def join(req):
    link = (req.query.get("link") or "").strip()
    m = re.search(r"(?:t\.me/|telegram\.me/)(?:joinchat/|\+)([\w-]+)", link)
    if m:
        try:
            r = await client(functions.messages.ImportChatInviteRequest(m.group(1)))
            ch = r.chats[0]
        except RPCError as e:
            if type(e).__name__ == "InviteRequestSentError":
                return j({"ok": True, "title": "طلب الانضمام اتبعت — استنى موافقة صاحب القناة", "c": ""})
            if type(e).__name__ != "UserAlreadyParticipantError":
                raise
            info = await client(functions.messages.CheckChatInviteRequest(m.group(1)))
            ch = getattr(info, "chat", None)
        return j({"ok": True, "title": chat_title(ch), "c": str(utils.get_peer_id(ch)) if ch else ""})
    name = re.sub(r"^(https?://)?(t\.me/|telegram\.me/)?@?", "", link).split("/")[0].split("?")[0]
    if not re.fullmatch(r"[A-Za-z][\w]{3,}", name):
        return j({"error": "الرابط مش رابط قناة"}, 400)
    ent = await client.get_entity(name)
    await client(functions.channels.JoinChannelRequest(ent))
    return j({"ok": True, "title": chat_title(ent), "c": str(utils.get_peer_id(ent))})


async def leave(req):
    ent = await client.get_entity(int(req.query["c"]))
    await client.delete_dialog(ent)
    return j({"ok": True})


def parse_range(h, size):
    m = re.match(r"bytes=(\d*)-(\d*)", h or "")
    if not m or (not m.group(1) and not m.group(2)):
        return None
    if not m.group(1):                       # last N bytes
        n = int(m.group(2))
        return max(0, size - n), size - 1
    start = int(m.group(1))
    end = int(m.group(2)) if m.group(2) else size - 1
    return start, min(end, size - 1)


async def file(req):
    msg = await get_msg(req.query["c"], req.query["m"])
    doc = msg.document
    size = doc.size
    rng = parse_range(req.headers.get("Range"), size)
    if rng and rng[0] >= size:
        return web.Response(status=416, headers={"Content-Range": f"bytes */{size}"})
    start, end = rng or (0, size - 1)
    headers = {
        "Content-Type": doc.mime_type or "video/mp4",
        "Accept-Ranges": "bytes",
        "Content-Length": str(end - start + 1),
        "Cache-Control": "no-store",
    }
    if rng:
        headers["Content-Range"] = f"bytes {start}-{end}/{size}"
    resp = web.StreamResponse(status=206 if rng else 200, headers=headers)
    await resp.prepare(req)
    if req.method == "HEAD":
        return resp
    off = start - start % CHUNK
    skip = start - off
    left = end - start + 1
    try:
        async for chunk in client.iter_download(doc, offset=off, request_size=CHUNK, file_size=size):
            if skip:
                chunk, skip = chunk[skip:], 0
            if len(chunk) > left:
                chunk = chunk[:left]
            await resp.write(chunk)
            left -= len(chunk)
            if left <= 0:
                break
    except (ConnectionResetError, asyncio.CancelledError):
        pass
    except RPCError as e:
        print("download:", type(e).__name__, e, file=sys.stderr)
        _msgs.pop((req.query["c"], int(req.query["m"])), None)   # e.g. expired file reference → fetch again next time
    return resp


async def thumb(req):
    key = (req.query["c"], int(req.query["m"]))
    if key not in _thumbs:
        msg = await get_msg(*key)
        data = await client.download_media(msg, bytes, thumb=-1)
        if not data:
            raise web.HTTPNotFound()
        _thumbs[key] = data
        if len(_thumbs) > 400:
            _thumbs.pop(next(iter(_thumbs)))
    return web.Response(body=_thumbs[key], content_type="image/jpeg",
                        headers={"Cache-Control": "max-age=86400"})


async def main():
    global client
    api_id, api_hash = load_api()
    client = TelegramClient(os.path.join(DIR, "bath"), api_id, api_hash,
                            flood_sleep_threshold=20, device_model="bath server", app_version="bath")
    await client.connect()
    print("telegram:", "logged in" if await client.is_user_authorized() else "NOT logged in (run tg_login.py)", flush=True)
    app = web.Application(middlewares=[guard])
    app.add_routes([
        web.get("/status", status), web.get("/search", search), web.get("/recent", recent), web.get("/link", from_link), web.get("/cleanup", cleanup), web.get("/new", new_videos),
        web.get("/chats", chats), web.get("/join", join), web.get("/leave", leave),
        web.get("/file", file), web.get("/thumb", thumb),
    ])
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", PORT).start()
    print(f"bath-tg on 127.0.0.1:{PORT}", flush=True)
    asyncio.create_task(poller())
    await asyncio.Event().wait()


if __name__ == "__main__":
    asyncio.run(main())
