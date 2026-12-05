#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
#  تركيب TorrServer على سيرفر Contabo لتطبيق «بث»
#  - خدمة systemd بتقوم لوحدها بعد الريستارت
#  - بورت 8090 + يوزر وباسورد (الباسورد بتكتبه انت وقت التشغيل)
#  - البورت مفتوح لشبكة Amnezia الداخلية بس، ومقفول على الإنترنت العام
#  - كاش في الرام (مفيش تخزين على الهارد) + مسح تلقائي للتورنتات القديمة
#
#  التشغيل (من الماك):
#     scp setup-torrserver.sh root@77.216.199.156:/root/
#     ssh root@77.216.199.156 'bash /root/setup-torrserver.sh'
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail

TS_DIR=/opt/torrserver
TS_PORT=8090
TS_USER_NAME="${TS_USER_NAME:-ali}"

red()   { printf '\033[31m%s\033[0m\n' "$*"; }
green() { printf '\033[32m%s\033[0m\n' "$*"; }
step()  { printf '\n\033[33m▶ %s\033[0m\n' "$*"; }

[ "$(id -u)" = 0 ] || { red "لازم تشغّله كـ root"; exit 1; }

# ── 1) أدوات لازمة ────────────────────────────────────────────────────────────
step "1) تركيب curl و jq"
apt-get update -qq
DEBIAN_FRONTEND=noninteractive apt-get install -y -qq curl jq iptables >/dev/null
green "تمام"

# ── 2) اكتشاف شبكة Amnezia الداخلية ───────────────────────────────────────────
step "2) بدوّر على شبكة Amnezia (Docker)"
SUBNETS=()
if command -v docker >/dev/null 2>&1; then
  for c in $(docker ps --format '{{.Names}}' | grep -i amnezia || true); do
    echo "   كونتينر: $c"
    # شبكات Docker اللي الكونتينر عليها
    for net in $(docker inspect "$c" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}} {{end}}'); do
      if [ "$net" = "host" ]; then echo "   (شغال على شبكة host)"; continue; fi
      sn=$(docker network inspect "$net" --format '{{range .IPAM.Config}}{{.Subnet}} {{end}}' 2>/dev/null || true)
      for s in $sn; do case "$s" in *:*) ;; *) echo "   شبكة Docker: $net → $s"; SUBNETS+=("$s");; esac; done
    done
    # عناوين عملاء الـ VPN جوه الكونتينر (لو الكونتينر شغال على host أو من غير NAT)
    addr=$(docker exec "$c" sh -c 'grep -hiE "^\s*Address" /opt/amnezia/*/*.conf 2>/dev/null' 2>/dev/null | head -1 | sed 's/.*=\s*//; s/,.*//' || true)
    if [ -n "$addr" ]; then
      base=$(echo "$addr" | cut -d/ -f1 | awk -F. '{print $1"."$2"."$3".0"}')
      echo "   شبكة عملاء الـ VPN: $base/24"
      SUBNETS+=("$base/24")
    fi
  done
fi
# إزالة التكرار
mapfile -t SUBNETS < <(printf '%s\n' "${SUBNETS[@]:-}" | grep -v '^$' | sort -u)

if [ ${#SUBNETS[@]} -eq 0 ]; then
  red "ملقتش شبكة Amnezia. اكتب الشبكة يدوي (مثلاً 172.29.172.0/24) أو سيبها فاضية عشان توقف:"
  read -r manual
  [ -n "$manual" ] || { red "اتوقف — مفيش حاجة اتغيّرت."; exit 1; }
  SUBNETS=("$manual")
fi
echo
echo "البورت $TS_PORT هيتفتح للشبكات دي بس:"
printf '   • %s\n' "${SUBNETS[@]}"
read -r -p "صح؟ (y/N) " ok
[ "$ok" = "y" ] || [ "$ok" = "Y" ] || { red "اتوقف — مفيش حاجة اتغيّرت."; exit 1; }

# ── 3) الباسورد ───────────────────────────────────────────────────────────────
step "3) باسورد TorrServer لليوزر «$TS_USER_NAME»"
while true; do
  read -r -s -p "الباسورد: " P1; echo
  read -r -s -p "اكتبه تاني: " P2; echo
  [ -n "$P1" ] && [ "$P1" = "$P2" ] && break
  red "مش متطابقين أو فاضي، جرّب تاني."
done

# ── 4) تركيب TorrServer (السكريبت الرسمي) ─────────────────────────────────────
step "4) تركيب TorrServer"
curl -fsSL https://raw.githubusercontent.com/YouROK/TorrServer/master/installTorrServerLinux.sh -o /tmp/installTorrServerLinux.sh
bash /tmp/installTorrServerLinux.sh --install --silent
OWNER=$(stat -c '%U' "$TS_DIR" 2>/dev/null || echo torrserver)

# ── 5) الدخول بيوزر وباسورد ───────────────────────────────────────────────────
step "5) تفعيل اليوزر والباسورد"
jq -n --arg u "$TS_USER_NAME" --arg p "$P1" '{($u): $p}' > "$TS_DIR/accs.db"
chown "$OWNER": "$TS_DIR/accs.db"; chmod 600 "$TS_DIR/accs.db"
echo "DAEMON_OPTIONS=\"--port $TS_PORT --path $TS_DIR --httpauth\"" > "$TS_DIR/torrserver.config"
systemctl daemon-reload
systemctl enable torrserver >/dev/null 2>&1
systemctl restart torrserver
sleep 3
systemctl is-active --quiet torrserver && green "الخدمة شغالة" || { red "الخدمة مش شغالة:"; journalctl -u torrserver -n 30 --no-pager; exit 1; }

# ── 6) الفايرول: 8090 لشبكة Amnezia بس ────────────────────────────────────────
step "6) الفايرول"
cat > /usr/local/sbin/torrserver-firewall.sh <<EOF
#!/usr/bin/env bash
# بيفتح $TS_PORT لشبكة Amnezia بس، ويقفله على أي حد تاني (IPv4 و IPv6)
iptables -N BATH_TS 2>/dev/null || iptables -F BATH_TS
$(for s in "${SUBNETS[@]}"; do echo "iptables -A BATH_TS -s $s -j ACCEPT"; done)
iptables -A BATH_TS -s 127.0.0.0/8 -j ACCEPT
iptables -A BATH_TS -j DROP
iptables -C INPUT -p tcp --dport $TS_PORT -j BATH_TS 2>/dev/null || iptables -I INPUT -p tcp --dport $TS_PORT -j BATH_TS
ip6tables -C INPUT -p tcp --dport $TS_PORT -j DROP 2>/dev/null || ip6tables -I INPUT -p tcp --dport $TS_PORT -j DROP
EOF
chmod 755 /usr/local/sbin/torrserver-firewall.sh
cat > /etc/systemd/system/torrserver-firewall.service <<'EOF'
[Unit]
Description=Firewall rules for TorrServer (bath app)
After=network-online.target docker.service
Before=torrserver.service

[Service]
Type=oneshot
ExecStart=/usr/local/sbin/torrserver-firewall.sh
RemainAfterExit=yes

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable --now torrserver-firewall.service >/dev/null 2>&1
green "الفايرول اتطبّق ($TS_PORT مفتوح لـ ${SUBNETS[*]} بس)"

# ── 7) الإعدادات: كاش في الرام + Preload ──────────────────────────────────────
step "7) إعدادات الكاش"
RAM_MB=$(free -m | awk '/Mem:/{print $2}')
CACHE_MB=1536; [ "$RAM_MB" -lt 4000 ] && CACHE_MB=1024
API="http://127.0.0.1:$TS_PORT"
CUR=$(curl -fsS -u "$TS_USER_NAME:$P1" -X POST "$API/settings" -H 'Content-Type: application/json' -d '{"action":"get"}')
NEW=$(echo "$CUR" | jq --argjson c $((CACHE_MB*1024*1024)) '
  .CacheSize=$c | .PreloadCache=1 | .ReaderReadAHead=95 |
  .UseDisk=false | .RemoveCacheOnDrop=true | .TorrentDisconnectTimeout=60 | .ConnectionsLimit=50')
curl -fsS -u "$TS_USER_NAME:$P1" -X POST "$API/settings" -H 'Content-Type: application/json' \
  -d "$(jq -n --argjson s "$NEW" '{action:"set", sets:$s}')" >/dev/null
green "كاش ${CACHE_MB} ميجا في الرام (الرام الكلية ${RAM_MB} ميجا) — مفيش تخزين على الهارد"

# ── 8) مسح التورنتات القديمة كل يوم ───────────────────────────────────────────
step "8) مسح تلقائي للتورنتات اللي عدّى عليها 3 أيام"
install -m 700 /dev/null /usr/local/sbin/torrserver-cleanup.sh
cat > /usr/local/sbin/torrserver-cleanup.sh <<EOF
#!/usr/bin/env bash
API="$API"; AUTH="$TS_USER_NAME:\$(jq -r '.["$TS_USER_NAME"]' $TS_DIR/accs.db)"
NOW=\$(date +%s)
curl -fsS -u "\$AUTH" -X POST "\$API/torrents" -H 'Content-Type: application/json' -d '{"action":"list"}' |
  jq -r --argjson now "\$NOW" '.[] | select((.timestamp // 0) < (\$now - 259200)) | .hash' |
  while read -r h; do
    curl -fsS -u "\$AUTH" -X POST "\$API/torrents" -H 'Content-Type: application/json' -d "{\"action\":\"rem\",\"hash\":\"\$h\"}" >/dev/null && echo "اتمسح \$h"
  done
EOF
cat > /etc/systemd/system/torrserver-cleanup.service <<'EOF'
[Unit]
Description=Remove old torrents from TorrServer
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/torrserver-cleanup.sh
EOF
cat > /etc/systemd/system/torrserver-cleanup.timer <<'EOF'
[Unit]
Description=Daily TorrServer cleanup
[Timer]
OnCalendar=daily
Persistent=true
[Install]
WantedBy=timers.target
EOF
systemctl daemon-reload
systemctl enable --now torrserver-cleanup.timer >/dev/null 2>&1
green "تمام"

# ── 9) اختبار ─────────────────────────────────────────────────────────────────
step "9) اختبار"
ECHO=$(curl -fsS "$API/echo" || true)
[ -n "$ECHO" ] && green "/echo → $ECHO" || red "/echo مردّش"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/torrents" -d '{"action":"list"}')
[ "$CODE" = "401" ] && green "من غير باسورد → 401 (الحماية شغالة)" || red "من غير باسورد رجع $CODE"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u "$TS_USER_NAME:$P1" -X POST "$API/torrents" -H 'Content-Type: application/json' -d '{"action":"list"}')
[ "$CODE" = "200" ] && green "بالباسورد → 200" || red "بالباسورد رجع $CODE"

echo
echo "──────────────── الملخص ────────────────"
echo "العنوان جوه الـ VPN : http://77.216.199.156:$TS_PORT"
echo "اليوزر             : $TS_USER_NAME"
echo "مسموح من          : ${SUBNETS[*]}"
echo "الكاش              : ${CACHE_MB} ميجا رام"
echo "الخدمات            : torrserver, torrserver-firewall, torrserver-cleanup.timer"
echo "────────────────────────────────────────"
echo "ابعت الملخص ده لـ Claude (من غير الباسورد)."
