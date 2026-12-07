#!/usr/bin/env bash
# اختبار عزل الموسيقى على السيرفر: 3 نماذج على دقيقة فيها كلام وموسيقى (من فيلم Sintel المفتوح).
# مش بيغيّر أي خدمة. بيركّب أدوات في /opt/bath-vocals (حوالي 1 جيجا) والنتايج في /root/vocal-test
# المسح بعدين: rm -rf /opt/bath-vocals /root/vocal-test
set -e
DIR=/opt/bath-vocals
OUT=/root/vocal-test
step(){ printf '\n\033[1m▶ %s\033[0m\n' "$*"; }

step "1) تركيب أدوات الفصل (أول مرة بس — 3 لـ 5 دقايق)"
apt-get install -y -qq python3-venv ffmpeg >/dev/null
[ -x $DIR/venv/bin/python ] || python3 -m venv $DIR/venv
P=$DIR/venv/bin/pip
$P install -q --upgrade pip
$P install -q torch torchvision --index-url https://download.pytorch.org/whl/cpu
$P install -q "audio-separator[cpu]" audioread
$DIR/venv/bin/audio-separator --version | tail -1

step "2) مقطع التجربة (دقيقة فيها كلام وموسيقى)"
mkdir -p $OUT/models
cd $OUT
[ -s clip.wav ] || ffmpeg -nostdin -loglevel error -y -ss 200 -t 60 -i "https://archive.org/download/Sintel/sintel-2048-stereo_512kb.mp4" -vn -ac 2 -ar 44100 clip.wav
ffmpeg -nostdin -loglevel error -y -i clip.wav -t 5 warm.wav
ffmpeg -nostdin -loglevel error -y -i clip.wav -b:a 128k original.mp3

step "3) الاختبار (كل نموذج على الدقيقة كاملة)"
RES=""
for m in Kim_Vocal_2.onnx UVR-MDX-NET-Voc_FT.onnx htdemucs.yaml; do
  # تسخين: بينزّل النموذج أول مرة، فمش بنحسبه
  nice -n 10 $DIR/venv/bin/audio-separator warm.wav -m $m --single_stem Vocals --output_format MP3 \
    --output_dir $OUT/warm --model_file_dir $OUT/models >/dev/null 2>&1 || true
  s=$(date +%s.%N)
  if nice -n 10 $DIR/venv/bin/audio-separator clip.wav -m $m --single_stem Vocals --output_format MP3 \
       --output_dir $OUT --model_file_dir $OUT/models > $OUT/log_$m.txt 2>&1; then
    e=$(date +%s.%N)
    t=$(python3 -c "print(round($e-$s,1))")
    x=$(python3 -c "print(round(60/($e-$s),2))")
    RES="$RES\n$m | ${t} ثانية للدقيقة | ${x}x"
  else
    RES="$RES\n$m | فشل (شوف $OUT/log_$m.txt)"
  fi
  echo "خلص: $m"
done
rm -rf $OUT/warm warm.wav

echo
echo "──────────────────────── النتيجة ────────────────────────"
echo -e "النموذج | الوقت | السرعة (أكبر من 1x = بيلاحق الفيديو)$RES"
echo "المعالج: $(nproc) أنوية — الحمل: $(cut -d' ' -f1-3 /proc/loadavg)"
echo
echo "الملفات للسماع (الأصلي + الكلام بس من كل نموذج):"
ls -1 $OUT/*.mp3
echo "──────────────────────────────────────────────────────────"
echo "عشان تسمعهم على الموبايل (من Termux):"
echo "  scp 'root@77.216.199.156:/root/vocal-test/*.mp3' ~/storage/downloads/"
