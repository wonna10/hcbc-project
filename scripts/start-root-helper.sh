#!/bin/bash
# Sets up GreyOut on a rooted emulator (or any device where `adb root` works) and starts the
# root helper that gives a true, smooth colour-to-grey fade.
#
#   ./scripts/start-root-helper.sh            # set up and start the helper
#   ./scripts/start-root-helper.sh --install  # also (re)install the debug APK first
#
# Run it again after every emulator reboot.
set -euo pipefail
PKG=com.hcbc.greyout
cd "$(dirname "$0")/.."

if [[ "${1:-}" == "--install" ]]; then
  adb install -r app/build/outputs/apk/debug/app-debug.apk
fi

echo "› Restarting adb as root…"
adb root >/dev/null
adb wait-for-device
if [[ "$(adb shell id -u | tr -d '\r')" != "0" ]]; then
  echo "✗ adb is not root. Use a 'Google APIs' emulator image (not 'Google Play')." >&2
  exit 1
fi

echo "› Granting permission and turning on the accessibility service…"
adb shell pm grant $PKG android.permission.WRITE_SECURE_SETTINGS
adb shell settings put secure enabled_accessibility_services $PKG/$PKG.GreyOutService
adb shell settings put secure accessibility_enabled 1

echo "› Starting the root helper…"
adb shell "pkill -f $PKG.RootHelper" 2>/dev/null || true
APK=$(adb shell pm path $PKG | head -1 | cut -d: -f2 | tr -d '\r')
adb shell "CLASSPATH=$APK nohup app_process /system/bin $PKG.RootHelper >/data/local/tmp/greyout-helper.log 2>&1 &"
sleep 2
adb shell cat /data/local/tmp/greyout-helper.log
echo "✓ Done. Open GreyOut: it should say 'Root helper connected'."
