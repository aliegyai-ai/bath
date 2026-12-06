#!/usr/bin/env bash
# «توفير في المتصفح» لتطبيق «بث»: بروكسي على البورت 8093 بيصغّر الصور ويضغط الصفحات.
#  - مفتوح لشبكة الـ VPN بس (زي 8090 و8091)
#  - مواقع البنوك والحسابات بتعدّي من غير ما تتلمس
#  - بيحدّث خدمة bath-tx (عشان التطبيق ياخد الشهادة والأرقام)
# الرجوع: bash /opt/bath-proxy/uninstall.sh
set -e
REPO_RAW="https://raw.githubusercontent.com/aliegyai-ai/bath/main/server"
DIR=/opt/bath-proxy
PORT=8093
green(){ printf '\033[32m%s\033[0m\n' "$*"; }
step(){ printf '\n\033[1m▶ %s\033[0m\n' "$*"; }

step "1) تركيب mitmproxy وPillow"
apt-get install -y -qq python3-venv >/dev/null
id bathproxy >/dev/null 2>&1 || useradd -r -s /usr/sbin/nologin -d $DIR bathproxy
mkdir -p $DIR/conf
[ -x $DIR/venv/bin/mitmdump ] || python3 -m venv $DIR/venv
$DIR/venv/bin/pip install -q --upgrade pip
$DIR/venv/bin/pip install -q mitmproxy pillow
$DIR/venv/bin/mitmdump --version | head -1

step "2) ملفات الخدمة"
curl -fsSL "$REPO_RAW/bath_shrink.py" -o $DIR/bath_shrink.py
# بنوك ودفع وحسابات وإيميل: بتعدّي زي ما هي (مش بنفك تشفيرها)
IGNORE='^(.+\.)?(google\.com|googleapis\.com|gstatic\.com|youtube\.com|googlevideo\.com|gmail\.com|live\.com|outlook\.com|office\.com|microsoftonline\.com|apple\.com|icloud\.com|facebook\.com|fbcdn\.net|instagram\.com|whatsapp\.(com|net)|paypal\.com|stripe\.com|visa\.com|mastercard\.com|fawry\.com|instapay\.eg|nbe\.com\.eg|banquemisr\.com|cibeg\.com|qnbalahli\.com|aaib\.com|alexbank\.com|banque-misr\.com|vodafone\.com\.eg|orange\.eg|etisalat\.eg|we\.com\.eg|github\.com|claude\.ai|anthropic\.com|[^.]*bank[^.]*\.[a-z.]+)(:\d+)?$'
cat > /etc/systemd/system/bath-proxy.service <<UNIT
[Unit]
Description=bath browser saver (shrinks images, compresses pages)
After=network-online.target
[Service]
User=bathproxy
Environment=BATH_SHRINK_STATS=$DIR/stats.json
ExecStart=$DIR/venv/bin/mitmdump -q --listen-port $PORT --set confdir=$DIR/conf -s $DIR/bath_shrink.py
Restart=always
Nice=5
[Install]
WantedBy=multi-user.target
UNIT
cat > $DIR/conf/config.yaml <<CFG
block_global: false
stream_large_bodies: 3m
connection_strategy: lazy
ignore_hosts:
  - '$IGNORE'
CFG
chown -R bathproxy:bathproxy $DIR

step "3) الفايرول: $PORT لشبكة الـ VPN بس"
FW=/usr/local/sbin/torrserver-firewall.sh
if ! grep -q "dport $PORT" "$FW"; then
  cat >> "$FW" <<EOF
iptables -C INPUT -p tcp --dport $PORT -j BATH_TS 2>/dev/null || iptables -I INPUT -p tcp --dport $PORT -j BATH_TS
ip6tables -C INPUT -p tcp --dport $PORT -j DROP 2>/dev/null || ip6tables -I INPUT -p tcp --dport $PORT -j DROP
EOF
fi
iptables -C INPUT -p tcp --dport $PORT -j BATH_TS 2>/dev/null || iptables -I INPUT -p tcp --dport $PORT -j BATH_TS
ip6tables -C INPUT -p tcp --dport $PORT -j DROP 2>/dev/null || ip6tables -I INPUT -p tcp --dport $PORT -j DROP
iptables -C BATH_TS -i lo -j ACCEPT 2>/dev/null || iptables -I BATH_TS 1 -i lo -j ACCEPT
green "اتقفل من برّه الـ VPN"

step "4) تحديث bath-tx (الشهادة والأرقام)"
curl -fsSL "$REPO_RAW/bath_tx.py" -o /tmp/bath_tx.py
python3 -m py_compile /tmp/bath_tx.py
cp /opt/bath-tx/bath_tx.py /opt/bath-tx/bath_tx.py.bak-before-saver
install -m 755 /tmp/bath_tx.py /opt/bath-tx/bath_tx.py
systemctl restart bath-tx

step "5) التشغيل"
systemctl daemon-reload
systemctl enable --now bath-proxy >/dev/null 2>&1
systemctl restart bath-proxy
for i in $(seq 20); do [ -f $DIR/conf/mitmproxy-ca-cert.pem ] && break; sleep 1; done
sleep 2
systemctl is-active bath-proxy && green "bath-proxy شغال"
chmod 644 $DIR/conf/mitmproxy-ca-cert.pem

cat > $DIR/uninstall.sh <<'EOF'
systemctl disable --now bath-proxy; rm -f /etc/systemd/system/bath-proxy.service; systemctl daemon-reload
iptables -D INPUT -p tcp --dport 8093 -j BATH_TS 2>/dev/null; ip6tables -D INPUT -p tcp --dport 8093 -j DROP 2>/dev/null
sed -i '/dport 8093/d' /usr/local/sbin/torrserver-firewall.sh
[ -f /opt/bath-tx/bath_tx.py.bak-before-saver ] && cp /opt/bath-tx/bath_tx.py.bak-before-saver /opt/bath-tx/bath_tx.py && systemctl restart bath-tx
echo "اتشال توفير المتصفح"
EOF

step "6) تجربة"
R=$(curl -s --noproxy '' -x http://127.0.0.1:$PORT -o /dev/null -D - "http://upload.wikimedia.org/wikipedia/commons/thumb/a/a7/Camponotus_flavomarginatus_ant.jpg/1280px-Camponotus_flavomarginatus_ant.jpg" | grep -i x-bath-shrink || true)
echo "صورة تجريبية: ${R:-(مفيش تصغير — ابعت الناتج لـ Claude)}"
[ -s $DIR/conf/mitmproxy-ca-cert.pem ] && echo "شهادة التطبيق: موجودة ✓" || echo "شهادة التطبيق: مش موجودة ✗"

echo
echo "────────────────────────── الملخص ──────────────────────────"
echo "الخدمة   : bath-proxy على البورت $PORT (من جوّه الـ VPN بس)"
echo "الرجوع   : bash $DIR/uninstall.sh"
echo "في التطبيق: الإعدادات ← السيرفر ← «توفير في المتصفح» (شغال افتراضي)"
echo "────────────────────────────────────────────────────────────"
