#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
#  «توفير الباقة» لتطبيق «بث»: خدمة بتصغّر الفيديو على السيرفر قبل ما يتبعت للموبايل
#  - ffmpeg + خدمة bath-tx على البورت 8091 (نفس يوزر وباسورد TorrServer)
#  - 8091 بيتقفل بالفايرول زي 8090: مفتوح لشبكة Amnezia بس
#  - بيقيس قوة المعالج ويقولك الجودات المناسبة
#
#  التشغيل (من الماك، والملفين bath_tx.py و setup-saver.sh في Downloads):
#     scp ~/Downloads/bath_tx.py ~/Downloads/setup-saver.sh root@77.216.199.156:/root/
#     ssh -t root@77.216.199.156 'bash /root/setup-saver.sh'
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail
red()   { printf '\033[31m%s\033[0m\n' "$*"; }
green() { printf '\033[32m%s\033[0m\n' "$*"; }
step()  { printf '\n\033[33m▶ %s\033[0m\n' "$*"; }
[ "$(id -u)" = 0 ] || { red "لازم تشغّله كـ root"; exit 1; }
[ -f /root/bath_tx.py ] || { red "ملف bath_tx.py مش موجود في /root — ابعته الأول بـ scp"; exit 1; }
[ -f /opt/torrserver/accs.db ] || { red "TorrServer مش متركّب — شغّل setup-torrserver.sh الأول"; exit 1; }

step "1) تركيب ffmpeg"
apt-get update -qq
DEBIAN_FRONTEND=noninteractive apt-get install -y -qq ffmpeg python3 >/dev/null
green "$(ffmpeg -version | head -1)"

step "2) تركيب خدمة bath-tx"
install -d /opt/bath-tx
install -m 755 /root/bath_tx.py /opt/bath-tx/bath_tx.py
cat > /etc/systemd/system/bath-tx.service <<'EOF'
[Unit]
Description=bath video saver (ffmpeg transcoding from TorrServer)
After=network-online.target torrserver.service
Wants=torrserver.service

[Service]
ExecStart=/usr/bin/python3 /opt/bath-tx/bath_tx.py
Restart=always
RestartSec=3
Nice=-5

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable bath-tx >/dev/null 2>&1
systemctl restart bath-tx
sleep 2
systemctl is-active --quiet bath-tx && green "الخدمة شغالة" || { red "الخدمة مش شغالة:"; journalctl -u bath-tx -n 30 --no-pager; exit 1; }

step "3) الفايرول: 8091 زي 8090 (Amnezia بس)"
FW=/usr/local/sbin/torrserver-firewall.sh
if ! grep -q "dport 8091" "$FW"; then
  cat >> "$FW" <<'EOF'
iptables -C INPUT -p tcp --dport 8091 -j BATH_TS 2>/dev/null || iptables -I INPUT -p tcp --dport 8091 -j BATH_TS
ip6tables -C INPUT -p tcp --dport 8091 -j DROP 2>/dev/null || ip6tables -I INPUT -p tcp --dport 8091 -j DROP
EOF
fi
bash "$FW"
green "تمام"

step "4) قياس سرعة المعالج"
CORES=$(nproc)
SPEED=$(ffmpeg -hide_banner -f lavfi -i testsrc2=size=1920x1080:rate=24 -t 20 \
  -vf scale=-2:480 -c:v libx264 -preset ultrafast -crf 30 -f null - 2>&1 | grep -oE 'speed=[ ]*[0-9.]+x' | tail -1 | grep -oE '[0-9.]+')
echo "عدد الأنوية: $CORES — سرعة تصغير 1080p→480p: ${SPEED}x"
if awk "BEGIN{exit !($SPEED >= 2.0)}"; then
  green "ممتاز: 480p و 360p هيشتغلوا من غير تقطيع"
elif awk "BEGIN{exit !($SPEED >= 1.2)}"; then
  green "كويس: 480p هيشتغل، و 360p أريح"
else
  red "المعالج بطيء: استخدم 360p بس"
fi

step "5) Preload أقل عشان الفيديو يبدأ أسرع"
U=$(python3 -c "import json;print(next(iter(json.load(open('/opt/torrserver/accs.db')))))")
P=$(python3 -c "import json;print(next(iter(json.load(open('/opt/torrserver/accs.db')).values())))")
S=$(curl -fsS -u "$U:$P" -X POST http://127.0.0.1:8090/settings -d '{"action":"get"}' | python3 -c "import json,sys;d=json.load(sys.stdin);d['PreloadCache']=1;print(json.dumps(d))")
curl -fsS -o /dev/null -u "$U:$P" -X POST http://127.0.0.1:8090/settings -H 'Content-Type: application/json' -d "{\"action\":\"set\",\"sets\":$S}" && green "PreloadCache = 1٪"

step "6) اختبار"
curl -fsS http://127.0.0.1:8091/echo && echo
CODE=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:8091/info?hash=x&index=1")
[ "$CODE" = "401" ] && green "من غير باسورد → 401 (الحماية شغالة)" || red "من غير باسورد رجع $CODE"

echo
echo "──────────────── الملخص ────────────────"
echo "الخدمة   : bath-tx على البورت 8091"
echo "المعالج  : $CORES أنوية — سرعة ${SPEED}x"
echo "────────────────────────────────────────"
echo "ابعت الملخص ده لـ Claude."
