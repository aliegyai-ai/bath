#!/usr/bin/env bash
# تليجرام لتطبيق «بث»: حساب احتياطي متسجّل على السيرفر، والتطبيق بيدوّر ويشغّل منه.
#  - خدمة bath-tg على 127.0.0.1:8092 (من جوّه السيرفر بس) — التطبيق بيكلّمها من خلال bath-tx بالباسورد
#  - بيحدّث bath-tx
#  - أول مرة بيسألك: api_id و api_hash (من my.telegram.org) ورقم الحساب والكود
# التشغيل من Termux (لازم -t عشان يسألك):
#   ssh -t root@77.216.199.156 'curl -fsSL https://raw.githubusercontent.com/aliegyai-ai/bath/main/server/setup-telegram.sh -o /tmp/tg.sh && bash /tmp/tg.sh'
# الرجوع: systemctl disable --now bath-tg && rm -rf /opt/bath-tg /etc/systemd/system/bath-tg.service
set -e
REPO_RAW="https://raw.githubusercontent.com/aliegyai-ai/bath/main/server"
DIR=/opt/bath-tg
green(){ printf '\033[32m%s\033[0m\n' "$*"; }
red(){ printf '\033[31m%s\033[0m\n' "$*"; }
step(){ printf '\n\033[1m▶ %s\033[0m\n' "$*"; }

step "1) تركيب Telethon"
apt-get install -y -qq python3-venv >/dev/null
id bathtg >/dev/null 2>&1 || useradd -r -s /usr/sbin/nologin -d $DIR bathtg
mkdir -p $DIR
[ -x $DIR/venv/bin/python ] || python3 -m venv $DIR/venv
$DIR/venv/bin/pip install -q --upgrade pip
$DIR/venv/bin/pip install -q --upgrade telethon cryptg aiohttp
$DIR/venv/bin/python -c "import telethon; print('Telethon', telethon.__version__)"

step "2) ملفات الخدمة"
curl -fsSL "$REPO_RAW/bath_tg.py" -o $DIR/bath_tg.py
curl -fsSL "$REPO_RAW/tg_login.py" -o $DIR/tg_login.py
$DIR/venv/bin/python -m py_compile $DIR/bath_tg.py $DIR/tg_login.py
cat > /etc/systemd/system/bath-tg.service <<UNIT
[Unit]
Description=bath telegram (search and stream videos from Telegram)
After=network-online.target
[Service]
User=bathtg
WorkingDirectory=$DIR
Environment=BATH_TG_DIR=$DIR
ExecStart=$DIR/venv/bin/python $DIR/bath_tg.py
Restart=always
RestartSec=5
[Install]
WantedBy=multi-user.target
UNIT
chown -R bathtg:bathtg $DIR
chmod 700 $DIR

step "3) تسجيل دخول الحساب الاحتياطي"
systemctl stop bath-tg 2>/dev/null || true
if [ -f $DIR/bath.session ] && runuser -u bathtg -- $DIR/venv/bin/python - <<'PY'
import json, os, sys
from telethon.sync import TelegramClient
a = json.load(open("/opt/bath-tg/api.json"))
c = TelegramClient("/opt/bath-tg/bath", a["api_id"], a["api_hash"]); c.connect()
ok = c.is_user_authorized(); c.disconnect(); sys.exit(0 if ok else 1)
PY
then
  green "متسجّل من قبل — مش محتاج كود"
else
  runuser -u bathtg -- env BATH_TG_DIR=$DIR $DIR/venv/bin/python $DIR/tg_login.py </dev/tty
fi

step "4) تشغيل الخدمة"
systemctl daemon-reload
systemctl enable bath-tg >/dev/null 2>&1
systemctl restart bath-tg
sleep 4
systemctl is-active --quiet bath-tg && green "bath-tg شغالة" || { red "bath-tg مش شغالة:"; journalctl -u bath-tg -n 30 --no-pager; exit 1; }

step "5) تحديث bath-tx (يوصّل التطبيق بتليجرام)"
curl -fsSL "$REPO_RAW/bath_tx.py" -o /tmp/bath_tx.py
python3 -m py_compile /tmp/bath_tx.py
install -m 755 /tmp/bath_tx.py /opt/bath-tx/bath_tx.py
systemctl restart bath-tx
sleep 2

step "6) تجربة"
curl -s -m 10 http://127.0.0.1:8092/status; echo
N=$(curl -s -m 40 "http://127.0.0.1:8092/search?q=%D9%85%D8%AF%D8%A8%D9%84%D8%AC" | python3 -c "import json,sys;d=json.load(sys.stdin);print(len(d.get('hits',[])),'فيديو و',len(d.get('channels',[])),'قناة')" 2>/dev/null || echo "?")
echo "بحث «مدبلج»: $N"
green "تم ✓ — افتح «بث» ودوّر على أي حاجة، هتلاقي قسم «✈️ من تليجرام»"
