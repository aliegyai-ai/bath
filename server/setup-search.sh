#!/usr/bin/env bash
# «بحث في كل حاجة» لتطبيق «بث»: Prowlarr (بيدوّر في مواقع التورنت العامة كلها) + FlareSolverr (Cloudflare)
#  - الاتنين مقفولين على السيرفر نفسه (127.0.0.1) — التطبيق بيكلّمهم من خلال bath-tx بس
#  - بيحدّث bath-tx (البحث + اختيار الصوت العربي في وضع التوفير)
# الرجوع: bash /opt/bath-search/uninstall.sh
set -e
REPO_RAW="https://raw.githubusercontent.com/aliegyai-ai/bath/main/server"
DIR=/opt/bath-search
step(){ printf '\n\033[1m▶ %s\033[0m\n' "$*"; }
green(){ printf '\033[32m%s\033[0m\n' "$*"; }

mkdir -p $DIR/prowlarr
step "1) تشغيل Prowlarr وFlareSolverr (أول مرة بتنزل الصور — دقيقتين)"
docker network inspect bathsearch >/dev/null 2>&1 || docker network create bathsearch >/dev/null
if ! docker ps -a --format '{{.Names}}' | grep -qx bath-flaresolverr; then
  docker run -d --name bath-flaresolverr --network bathsearch --restart unless-stopped \
    -e LOG_LEVEL=warn -e TZ=Africa/Cairo ghcr.io/flaresolverr/flaresolverr:latest >/dev/null
fi
if ! docker ps -a --format '{{.Names}}' | grep -qx bath-prowlarr; then
  chown -R 1000:1000 $DIR/prowlarr
  docker run -d --name bath-prowlarr --network bathsearch --restart unless-stopped \
    -p 127.0.0.1:9696:9696 -e PUID=1000 -e PGID=1000 -e TZ=Africa/Cairo \
    -v $DIR/prowlarr:/config lscr.io/linuxserver/prowlarr:latest >/dev/null
fi
docker start bath-flaresolverr bath-prowlarr >/dev/null
for i in $(seq 90); do grep -q "<ApiKey>" $DIR/prowlarr/config.xml 2>/dev/null && break; sleep 2; done
KEY=$(sed -n 's:.*<ApiKey>\(.*\)</ApiKey>.*:\1:p' $DIR/prowlarr/config.xml)
[ -n "$KEY" ] || { echo "Prowlarr مقمش — ابعت الناتج لـ Claude"; docker logs --tail 20 bath-prowlarr; exit 1; }
echo "$KEY" > $DIR/apikey; chmod 600 $DIR/apikey
green "شغالين (على السيرفر نفسه بس)"

step "2) إضافة مواقع التورنت العامة وتجربتها (5 لـ 15 دقيقة)"
curl -fsSL "$REPO_RAW/search_setup.py" -o $DIR/search_setup.py
python3 $DIR/search_setup.py "$KEY"

step "3) تحديث bath-tx (البحث + الصوت العربي)"
curl -fsSL "$REPO_RAW/bath_tx.py" -o /tmp/bath_tx.py
python3 -m py_compile /tmp/bath_tx.py
cp /opt/bath-tx/bath_tx.py /opt/bath-tx/bath_tx.py.bak-before-search
install -m 755 /tmp/bath_tx.py /opt/bath-tx/bath_tx.py
systemctl restart bath-tx
sleep 2; systemctl is-active bath-tx

step "4) تجربة بحث"
A=/opt/torrserver/accs.db
U=$(python3 -c "import json;print(next(iter(json.load(open('$A')))))")
P=$(python3 -c "import json;print(next(iter(json.load(open('$A')).values())))")
curl -s -m 90 -u "$U:$P" "http://127.0.0.1:8091/search?q=big%20buck%20bunny" | python3 -c "
import json,sys
d=json.load(sys.stdin); r=d.get('results',[])
print('نتايج:', len(r), '— مواقع ردّت بأخطاء:', d.get('errors'))
for x in r[:5]: print(' •', x['seeders'], 'مصدر |', x['site'], '|', x['title'][:60])"

cat > $DIR/uninstall.sh <<'EOF'
docker rm -f bath-prowlarr bath-flaresolverr; docker network rm bathsearch
[ -f /opt/bath-tx/bath_tx.py.bak-before-search ] && cp /opt/bath-tx/bath_tx.py.bak-before-search /opt/bath-tx/bath_tx.py && systemctl restart bath-tx
rm -rf /opt/bath-search
echo "اتشال البحث"
EOF

echo
echo "────────────────────────── الملخص ──────────────────────────"
echo "البحث    : Prowlarr + FlareSolverr (على السيرفر نفسه بس)"
echo "الرجوع   : bash $DIR/uninstall.sh"
echo "في التطبيق: البحث بقى في كل المواقع العامة (لما السيرفر شغال)"
echo "────────────────────────────────────────────────────────────"
