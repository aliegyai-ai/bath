#!/usr/bin/env python3
"""يدوّر على قنوات تليجرام فيها محتوى مدبلج، يعرضها عليك، وينضم للي تختاره (على حساب «بث» الاحتياطي)."""
import json, sys, time, urllib.parse, urllib.request

API = "http://127.0.0.1:8092"
QUERIES = ["كرتون مدبلج", "افلام كرتون مدبلجة", "سبيستون", "ديزني مدبلج", "انمي مدبلج",
           "افلام مدبلجة", "مسلسلات كرتون", "افلام انيميشن", "Arabic dubbed", "كرتون زمان"]


def get(path, timeout=60):
    with urllib.request.urlopen(API + path, timeout=timeout) as r:
        return json.load(r)


print("بدوّر على القنوات… (دقيقة تقريباً)")
found = {}
for q in QUERIES:
    try:
        d = get("/search?" + urllib.parse.urlencode({"q": q}))
    except Exception as e:
        print("  ✗", q, e)
        continue
    for c in d.get("channels", []):
        x = found.setdefault(c["c"], dict(c, videos=0))
    for h in d.get("hits", []):
        if h["c"] in found:
            found[h["c"]]["videos"] += 1
    print(f"  ✓ {q}")

cands = [c for c in found.values() if not c.get("joined")]
cands.sort(key=lambda c: (-c["videos"], not c["dub"], -c["members"]))
cands = cands[:25]
if not cands:
    sys.exit("ملقيتش قنوات جديدة")

print("\nالقنوات اللي لقيتها (فيديوهات لقيتها في البحث • أعضاء):")
for i, c in enumerate(cands, 1):
    print(f"{i:>2}) {'🎙️' if c['dub'] else '  '} {c['title'][:45]}  • {c['videos']} فيديو • {c['members']} عضو")

ans = input("\nاكتب أرقام القنوات اللي عاوزها مفصولة بمسافة (مثلاً: 1 3 5)، أو «كله»، أو Enter للخروج: ").strip()
if not ans:
    sys.exit("ولا حاجة اتضافت")
pick = cands if ans in ("كله", "all") else [cands[int(n) - 1] for n in ans.replace(",", " ").split() if n.isdigit() and 0 < int(n) <= len(cands)]
for c in pick:
    try:
        r = get("/join?" + urllib.parse.urlencode({"link": c["user"] or c["c"]}))
        print("✓", r.get("title") or c["title"])
    except Exception as e:
        print("✗", c["title"], e)
    time.sleep(4)   # براحة عشان تليجرام ميضايقش
print("\nتم — القنوات دي هتطلع في البحث وفي «قنواتي في تليجرام»")
