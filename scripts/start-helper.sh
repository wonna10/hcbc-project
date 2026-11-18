#!/bin/bash
# Sets up GreyOut on a phone or emulator over adb and starts the helper that gives a true,
# smooth colour-to-grey fade.
#
#   ./scripts/start-helper.sh            # set up and start the helper
#   ./scripts/start-helper.sh --install  # also (re)install the debug APK first
#
# Root is NOT required. On a normal phone the helper runs with plain adb shell rights; on an
# emulator with a "Google APIs" image it runs as root. Run it again after every reboot.
# If several devices are connected, pick one with: ANDROID_SERIAL=<serial> ./scripts/start-helper.sh
set -euo pipefail
PKG=com.hcbc.greyout
SERVICE=$PKG/$PKG.GreyOutService
cd "$(dirname "$0")/.."

if [[ "${1:-}" == "--install" ]]; then
  adb install -r app/build/outputs/apk/debug/app-debug.apk
fi

# Only emulators get adb root; on a phone "adb root" just fails, which is fine.
if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == "1" || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == "1" ]]; then
  echo "› Emulator: restarting adb as root…"
  adb root >/dev/null || true
  adb wait-for-device
fi
if [[ "$(adb shell id -u | tr -d '\r')" == "0" ]]; then
  echo "› Running as root."
else
  echo "› Running with plain shell rights (no root)."
fi

echo "› Granting permission and turning on the accessibility service…"
adb shell pm grant $PKG android.permission.WRITE_SECURE_SETTINGS
# Add our service to the list without removing accessibility services already in use.
CURRENT=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
if [[ "$CURRENT" != *"$PKG/"* ]]; then
  if [[ -z "$CURRENT" || "$CURRENT" == "null" ]]; then
    adb shell settings put secure enabled_accessibility_services "$SERVICE"
  else
    adb shell settings put secure enabled_accessibility_services "$CURRENT:$SERVICE"
  fi
fi
adb shell settings put secure accessibility_enabled 1

echo "› Starting the helper…"
adb shell "pkill -f '$PKG.[R]ootHelper'" 2>/dev/null || true
APK=$(adb shell pm path $PKG | head -1 | cut -d: -f2 | tr -d '\r')
adb shell "CLASSPATH=$APK nohup app_process /system/bin $PKG.RootHelper >/data/local/tmp/greyout-helper.log 2>&1 &"
sleep 3
adb shell cat /data/local/tmp/greyout-helper.log
echo "✓ Done. Open GreyOut: it should say 'Helper connected'."
