#!/usr/bin/env bash
# Emulator senaryosu. Hatalar testi durdurmaz; her adimin sonucu log.txt'ye yazilir.
APK="$1"
PKG="$2"
UI="python3 .github/emulator/ui.py"
mkdir -p test-sonuclari
exec > >(tee test-sonuclari/log.txt) 2>&1

wait_boot() {
  for _ in $(seq 1 60); do
    [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1" ] && return 0
    sleep 3
  done
}

echo "== Dil: Turkce"
adb root >/dev/null 2>&1; sleep 3; adb wait-for-device
adb shell "setprop persist.sys.locale tr-TR; setprop ctl.restart zygote"
sleep 10; adb wait-for-device; wait_boot
echo "Dil: $(adb shell getprop persist.sys.locale)"
echo "== Emulatorun sakinlesmesini bekle"
sleep 45
$UI dismiss

echo "== Kurulum: $APK ($PKG)"
ls -l "$APK"
unzip -l "$APK" | awk '$1>1000000 {print $1, $4}'
echo "== Yukseltme testi: once yayindaki surum"
if curl -fsSL -o /tmp/eski.apk "https://github.com/$GITHUB_REPOSITORY/releases/download/son/tevatir.apk" \
    && adb install -r -g /tmp/eski.apk; then
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1
  sleep 12
  for i in $(seq 1 12); do
    $UI tap "Şimdi değil" "Not now" || break
    sleep 2
  done
  $UI shot 00-eski-surum
  adb shell am force-stop "$PKG"
  echo "Eski surum kuruldu, ustune yenisi kuruluyor"
else
  echo "ESKI SURUM KURULAMADI"
fi
adb install -r -g "$APK" || { echo "KURULUM BASARISIZ"; exit 0; }
adb logcat -c

echo "== Uygulamayi ac"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1
sleep 12
$UI shot 01-acilis

echo "== Izin sihirbazi: her adimin goruntusunu al, 'Simdi degil' ile gec"
for i in $(seq 1 12); do
  $UI tap "Şimdi değil" "Not now" || break
  sleep 2
done
sleep 2
$UI shot 03-ana-ekran

echo "== Ayar menuleri"
for m in "Araç ekranı" "Sesli kontrol" "Diğer"; do
  if $UI tap "$m"; then
    sleep 4
    $UI shot "04-menu-$(echo "$m" | cut -c1-3)"
    adb shell input keyevent KEYCODE_BACK; sleep 3
  fi
done

echo "== Hata kaydi penceresi"
if $UI tap "Araç ekranı"; then
  sleep 3
  if $UI tap "Hata kaydı"; then sleep 3; $UI shot 05-hata-kaydi; adb shell input keyevent KEYCODE_BACK; sleep 2; fi
fi

echo "== Uygulama hala calisiyor mu?"
if adb shell pidof "$PKG" >/dev/null; then echo "UYGULAMA CALISIYOR"; else echo "UYGULAMA KAPANMIS"; fi

adb logcat -d -b crash > test-sonuclari/cokme.txt
adb logcat -d --pid="$(adb shell pidof "$PKG" | tr -d '\r')" > test-sonuclari/uygulama-log.txt 2>/dev/null \
  || adb logcat -d > test-sonuclari/uygulama-log.txt
adb logcat -d '*:E' > test-sonuclari/hatalar.txt
echo "== Bitti"
exit 0
