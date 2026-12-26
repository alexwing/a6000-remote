#!/usr/bin/env bash
# Instala el APK en la camara por ADB y reabre la app.
# Si la app se cierra y queda delante el lanzador de Sony, este llama a finishAndroid: la camara sale de Android,
# rechaza abrir apps y pierde el Wi-Fi. Por eso se deja Tweak delante mientras se instala.
# Uso: ./instalar.sh [ip]
export MSYS_NO_PATHCONV=1
IP=${1:-192.168.1.172}; S="adb -s $IP:5555"
APK="$(cygpath -m "$(cd "$(dirname "$0")" && pwd)")/app/build/outputs/apk/debug/app-debug.apk"
PUENTE=com.github.ma1co.openmemories.tweak
apo_off() { timeout 8 $S shell am broadcast -a com.android.server.DAConnectionManagerService.apo --es apo_info APO/NO >/dev/null; }

[ -f "$APK" ] || { echo "No existe el APK: $APK"; exit 1; }
timeout 10 adb connect "$IP:5555"
timeout 8 $S shell am start -n $PUENTE/.MainActivity >/dev/null
sleep 2
timeout 8 $S shell dumpsys activity activities | grep -a mResumedActivity | grep -q $PUENTE \
  || { echo "Tweak no ha quedado delante: no instalo, para no cerrar la camara"; exit 1; }
apo_off
timeout 40 $S install -r "$APK" 2>&1 | grep -q Success || { echo "Fallo la instalacion"; exit 1; }
echo "Instalado"
timeout 8 $S shell am start -n com.example.a6000remote/.MainActivity
for i in 1 2 3 4 5 6 7 8; do
  [ "$(curl -s -m 2 -o /dev/null -w '%{http_code}' "http://$IP:8080/api/status")" = 200 ] && { echo "App abierta: http://$IP:8080"; exit 0; }
  sleep 1
done
echo "La app no responde: abrela en la camara"; exit 1
