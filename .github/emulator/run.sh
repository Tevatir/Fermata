#!/usr/bin/env bash
# Emulator senaryosu. Hatalar testi durdurmaz; her adimin sonucu log.txt'ye yazilir.
APK="$1"
PKG="$2"
UI="python3 .github/emulator/ui.py"
mkdir -p test-sonuclari
exec > >(tee test-sonuclari/log.txt) 2>&1

echo "== Dil: Turkce"
adb shell cmd locale set-system-locales tr-TR || adb shell "settings put system system_locales tr-TR"
sleep 3

echo "== Kurulum: $APK ($PKG)"
adb install -r -g "$APK" || { echo "KURULUM BASARISIZ"; exit 0; }
adb logcat -c

echo "== Uygulamayi ac"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1
sleep 12
$UI shot 01-acilis

echo "== Izin sihirbazi: her adimin goruntusunu al, 'Simdi degil' ile gec"
for i in 1 2 3 4 5 6; do
  $UI wait "Adım" "Step" || break
  $UI shot "02-izin-adim-$i"
  $UI tap "Şimdi değil" "Not now" || break
done
sleep 2
$UI shot 03-ana-ekran

echo "== TV bolumu"
$UI tap "TV" || { adb shell input keyevent KEYCODE_MENU; sleep 2; $UI shot 03b-menu; $UI tap "TV"; }
sleep 10
$UI shot 04-tv-kaynaklar

echo "== Turk TV Kanallari"
if $UI tap "Türk TV"; then
  sleep 8
  $UI shot 05-tv-gruplar
  $UI tap "News" "Haber" && sleep 5 && $UI shot 06-tv-haber
  $UI tap "TRT Haber" "CNN" "NTV" && sleep 15 && $UI shot 07-tv-oynatma
  adb shell input keyevent KEYCODE_BACK; sleep 2
  adb shell input keyevent KEYCODE_BACK; sleep 2
  adb shell input keyevent KEYCODE_BACK; sleep 2
fi

echo "== Turk Radyolari"
$UI tap "TV"; sleep 5
if $UI tap "Türk Radyo"; then
  sleep 8
  $UI shot 08-radyo-gruplar
  $UI tap "En Çok" && sleep 5 && $UI shot 09-radyo-populer
  $UI tap "Kral" "Power" "FM" && sleep 10 && $UI shot 10-radyo-oynatma
fi

echo "== Uygulama hala calisiyor mu?"
if adb shell pidof "$PKG" >/dev/null; then echo "UYGULAMA CALISIYOR"; else echo "UYGULAMA KAPANMIS"; fi

adb logcat -d -b crash > test-sonuclari/cokme.txt
adb logcat -d --pid="$(adb shell pidof "$PKG" | tr -d '\r')" > test-sonuclari/uygulama-log.txt 2>/dev/null \
  || adb logcat -d > test-sonuclari/uygulama-log.txt
adb logcat -d '*:E' > test-sonuclari/hatalar.txt
echo "== Bitti"
exit 0
