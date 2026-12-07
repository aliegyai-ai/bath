#!/usr/bin/env python3
"""تسجيل دخول حساب تليجرام الاحتياطي على السيرفر (مرة واحدة)."""
import getpass, json, os, sys
from telethon.sync import TelegramClient

DIR = os.environ.get("BATH_TG_DIR", "/opt/bath-tg")
api_file = os.path.join(DIR, "api.json")

if not os.path.exists(api_file):
    print("\nمحتاج api_id و api_hash من https://my.telegram.org (ادخل بالحساب الاحتياطي ← API development tools)\n")
    api_id = input("api_id (أرقام): ").strip()
    api_hash = getpass.getpass("api_hash (مش هيظهر وانت بتكتب): ").strip()
    if not api_id.isdigit() or len(api_hash) < 20:
        sys.exit("القيم دي شكلها غلط — جرّب تاني")
    old = os.umask(0o077)
    with open(api_file, "w") as f:
        json.dump({"api_id": int(api_id), "api_hash": api_hash}, f)
    os.umask(old)

with open(api_file) as f:
    a = json.load(f)

def phone():
    """+20… أو 01… (رقم مصري) — الاتنين ماشيين."""
    p = "".join(ch for ch in input("رقم الحساب الاحتياطي (مثلاً 010… أو +2010…): ") if ch.isdigit() or ch == "+")
    p = p.translate(str.maketrans("٠١٢٣٤٥٦٧٨٩", "0123456789"))
    if p.startswith("00"):
        p = "+" + p[2:]
    elif p.startswith("0"):
        p = "+20" + p[1:]
    elif not p.startswith("+"):
        p = "+" + p
    print("الرقم:", p[:4] + "…" + p[-3:])
    return p


client = TelegramClient(os.path.join(DIR, "bath"), a["api_id"], a["api_hash"], device_model="bath server", app_version="bath")
client.start(
    phone=phone,
    code_callback=lambda: input("الكود اللي وصلك في تليجرام: ").strip(),
    password=lambda: getpass.getpass("باسورد التحقق بخطوتين (مش هيظهر): "),
)
me = client.get_me()
print(f"\n✓ اتسجّل: {me.first_name or ''} — تليجرام جاهز لـ «بث»")
client.disconnect()
