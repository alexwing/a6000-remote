#!/usr/bin/env bash
# Installs the APK on the camera over ADB and reopens the app.
# If the app closes and Sony's launcher comes to the front, it calls finishAndroid: the camera leaves Android,
# refuses to open apps and drops the Wi-Fi. That is why Tweak is kept in front while installing.
# Usage: ./install.sh <camera ip> [apk]   (or set A6000_IP; without an apk it installs the one you built)
export MSYS_NO_PATHCONV=1
IP=${1:-$A6000_IP}; [ -n "$IP" ] || { echo "Usage: ./install.sh <camera ip> [apk]"; exit 1; }
S="adb -s $IP:5555"
APK="$(cygpath -m "$(cd "$(dirname "$0")" && pwd)")/app/build/outputs/apk/debug/app-debug.apk"
BRIDGE=com.github.ma1co.openmemories.tweak
apo_off() { timeout 8 $S shell am broadcast -a com.android.server.DAConnectionManagerService.apo --es apo_info APO/NO >/dev/null; }

[ -z "$2" ] || APK=$(cygpath -m "$2")
[ -f "$APK" ] || { echo "APK not found: $APK"; exit 1; }
timeout 10 adb connect "$IP:5555"
timeout 8 $S shell am start -n $BRIDGE/.MainActivity >/dev/null
sleep 2
timeout 8 $S shell dumpsys activity activities | grep -a mResumedActivity | grep -q $BRIDGE \
  || { echo "Tweak did not come to the front: not installing, so the camera is not closed"; exit 1; }
apo_off
timeout 40 $S install -r "$APK" 2>&1 | grep -q Success || { echo "Installation failed"; exit 1; }
echo "Installed"
timeout 8 $S shell am start -n com.example.a6000remote/.MainActivity
for i in 1 2 3 4 5 6 7 8; do
  [ "$(curl -s -m 2 -o /dev/null -w '%{http_code}' "http://$IP:8080/api/status")" = 200 ] && { echo "App open: http://$IP:8080"; exit 0; }
  sleep 1
done
echo "The app does not answer: open it on the camera"; exit 1
