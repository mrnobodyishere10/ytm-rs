#!/usr/bin/env bash
# Emulator smoke test, run by .github/workflows/android.yml after the x86_64
# APK is built. Beyond "it launches", this proves the phone layout on a real
# (emulated) phone: the bottom navigation is the navigation, and Back closes
# what is open over the page even from an idle app. Screenshots land in
# smoke-shots/ for the workflow to upload either way.
set -u
mkdir -p smoke-shots

fail() { echo "SMOKE FAIL: $1"; exit 1; }

adb install -r android/app/build/outputs/apk/debug/app-debug.apk || fail "install"
adb shell am start -n rs.ytm.android/.MainActivity || fail "start"
sleep 25
adb shell pidof rs.ytm.android >/dev/null || fail "process died after launch"
adb exec-out screencap -p > smoke-shots/01-home.png

# The app logs its layout facts; a phone must navigate by the bottom bar.
adb logcat -d > smoke-shots/logcat.txt
grep -E "android layout:|safe-area insets" smoke-shots/logcat.txt || true
grep -q "phone_nav true" smoke-shots/logcat.txt || fail "phone_nav is not true on a phone"
grep -E "FATAL EXCEPTION" smoke-shots/logcat.txt && fail "fatal exception in logcat"

# Screen size, for tap coordinates.
read -r W H <<< "$(adb shell wm size | sed -n 's/.*: \([0-9]*\)x\([0-9]*\)/\1 \2/p')"
[ -n "${W:-}" ] || fail "could not read screen size"
echo "screen ${W}x${H}"

# Tap Search in the bottom navigation (second of five items, near the
# bottom edge but clear of the gesture bar): the palette opens over Home.
adb shell input tap $((W * 3 / 10)) $((H - H / 18))
sleep 4
adb exec-out screencap -p > smoke-shots/02-palette.png
cmp -s smoke-shots/01-home.png smoke-shots/02-palette.png \
  && fail "tapping Search in the bottom navigation changed nothing"

# Let the app go idle, then Back: it must close the palette without needing
# a touch to wake a frame first. The palette's text box raises the keyboard,
# and Android spends the first Back dismissing that, so a second Back is
# still the same assertion: Back, not a touch, closes the palette.
sleep 6
adb shell input keyevent KEYCODE_BACK
sleep 4
adb exec-out screencap -p > smoke-shots/03-after-back.png
if cmp -s smoke-shots/02-palette.png smoke-shots/03-after-back.png; then
  adb shell input keyevent KEYCODE_BACK
  sleep 4
  adb exec-out screencap -p > smoke-shots/03-after-back.png
fi
adb logcat -d | grep -E "back pressed|back handled" || true
cmp -s smoke-shots/02-palette.png smoke-shots/03-after-back.png \
  && fail "Back from idle did not close the palette"

adb shell pidof rs.ytm.android >/dev/null || fail "process died during the test"
adb logcat -d > smoke-shots/logcat.txt
grep -E "FATAL EXCEPTION" smoke-shots/logcat.txt && fail "fatal exception in logcat"
echo "SMOKE OK"
