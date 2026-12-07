#!/usr/bin/env bash
# مصادر تورنت أكتر بكتير لـ «بث»:
#  1) كل مواقع التورنت العامة اللي Prowlarr بيعرفها (بيسيب الشغال بس)
#  2) bitmagnet: محرك تورنت خاص بيك — بيلمّ التورنتات من شبكة DHT طول الوقت ويخزّنها على السيرفر
# التشغيل من Termux:
#   ssh root@77.216.199.156 'curl -fsSL https://raw.githubusercontent.com/aliegyai-ai/bath/main/server/setup-more-sources.sh -o /tmp/m.sh && bash /tmp/m.sh'
# الرجوع عن bitmagnet: docker rm -f bath-bitmagnet bath-bitmagnet-db && rm -rf /opt/bitmagnet
set -e
REPO_RAW="https://raw.githubusercontent.com/aliegyai-ai/bath/main/server"
DIR=/opt/bitmagnet
step(){ printf '\n\033[1m▶ %s\033[0m\n' "$*"; }
green(){ printf '\033[32m%s\033[0m\n' "$*"; }

KEY=$(cat /opt/bath-search/apikey 2>/dev/null || true)
[ -n "$KEY" ] || { echo "البحث (Prowlarr) مش متركّب — شغّل setup-search.sh الأول"; exit 1; }
docker network inspect bathsearch >/dev/null 2>&1 || docker network create bathsearch >/dev/null

step "1) bitmagnet — محرك التورنت بتاعك (أول مرة بتنزل الصور — دقيقتين)"
mkdir -p $DIR/pg
[ -f $DIR/dbpass ] || { head -c 18 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' > $DIR/dbpass; chmod 600 $DIR/dbpass; }
PASS=$(cat $DIR/dbpass)
if ! docker ps -a --format '{{.Names}}' | grep -qx bath-bitmagnet-db; then
  docker run -d --name bath-bitmagnet-db --network bathsearch --restart unless-stopped \
    -e POSTGRES_PASSWORD="$PASS" -e POSTGRES_DB=bitmagnet -e PGDATA=/var/lib/postgresql/data/pgdata \
    -v $DIR/pg:/var/lib/postgresql/data --shm-size=512m \
    postgres:16-alpine >/dev/null
fi
docker start bath-bitmagnet-db >/dev/null
for i in $(seq 60); do docker exec bath-bitmagnet-db pg_isready -U postgres >/dev/null 2>&1 && break; sleep 2; done
if ! docker ps -a --format '{{.Names}}' | grep -qx bath-bitmagnet; then
  docker run -d --name bath-bitmagnet --network bathsearch --restart unless-stopped \
    -p 127.0.0.1:3333:3333 -p 3334:3334/tcp -p 3334:3334/udp \
    -e POSTGRES_HOST=bath-bitmagnet-db -e POSTGRES_PASSWORD="$PASS" \
    ghcr.io/bitmagnet-io/bitmagnet:latest \
    worker run --keys=http_server --keys=queue_server --keys=dht_crawler >/dev/null
fi
docker start bath-bitmagnet >/dev/null
# any HTTP answer means it's up (its home page may redirect)
for i in $(seq 90); do c=$(curl -s -o /dev/null -m 3 -w "%{http_code}" "http://127.0.0.1:3333/torznab/api?t=caps"); [ "$c" != "000" ] && break; sleep 2; done
if [ "$c" != "000" ]; then green "bitmagnet شغال — بيبدأ يلمّ التورنتات"
elif docker ps --format '{{.Names}}' | grep -qx bath-bitmagnet; then green "bitmagnet شغال (لسه بيقوم) — كمّلت"
else echo "bitmagnet مقمش:"; docker logs --tail 30 bath-bitmagnet; exit 1; fi

step "2) كل مواقع التورنت العامة + ربط bitmagnet بالبحث (من 10 لـ 30 دقيقة — سيبه يخلص)"
curl -fsSL "$REPO_RAW/search_setup.py" -o /opt/bath-search/search_setup.py
python3 /opt/bath-search/search_setup.py "$KEY" --all --bitmagnet

step "3) تحديث bath-tx (بحث أسرع مع مواقع كتير)"
curl -fsSL "$REPO_RAW/bath_tx.py" -o /tmp/bath_tx.py
python3 -m py_compile /tmp/bath_tx.py
install -m 755 /tmp/bath_tx.py /opt/bath-tx/bath_tx.py
systemctl restart bath-tx
sleep 2; systemctl is-active bath-tx

step "4) الحالة"
N=$(curl -s -H "X-Api-Key: $KEY" http://127.0.0.1:9696/api/v1/indexer | python3 -c "import json,sys;print(len([i for i in json.load(sys.stdin) if i.get('enable')]))")
green "مواقع البحث الشغالة: $N"
df -h / | tail -1
echo
echo "bitmagnet بيكبر مع الوقت: بعد يوم فيه آلاف التورنتات، وبعد أسبوعين ملايين."
echo "تشوف عدده:  ssh root@77.216.199.156 'docker exec bath-bitmagnet-db psql -U postgres -d bitmagnet -tc \"select count(*) from torrents\"'"
