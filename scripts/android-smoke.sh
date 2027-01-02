#!/usr/bin/env bash
# Emulator smoke test, run by .github/workflows/android.yml after the x86_64
# APK is built. Beyond "it launches", this proves the phone layout on a real
# (emulated) phone: the bottom navigation is the navigation, and Back closes
# what is open over the page even from an idle app. Screenshots land in
# smoke-shots/ for the workflow to upload either way.
set -u
mkdir -p smoke-shots

fail() {
  echo "SMOKE FAIL: $1"
  # The same evidence as a workflow annotation: job logs need auth to read
  # back, annotations do not, so a failure stays diagnosable from outside.
  EVIDENCE=""
  if [ -f smoke-shots/logcat.txt ]; then
    EVIDENCE=$(grep -E "android layout:|safe-area insets|bottom nav item|browse catalog|playback:|yt-dlp fallback|video decoder:|palette opened|palette closed|a11y action|back pressed|back handled|keyboard dismissed|ime visible|surrendering|FATAL|Start proc [0-9]+:rs.ytm|rs.ytm.android.*died|Process rs.ytm" \
      smoke-shots/logcat.txt | tail -20 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}')
  fi
  echo "::error title=SMOKE FAIL::$1%0A${TAP_INFO:-}%0A${A11Y_INFO:-}%0A$EVIDENCE"
  exit 1
}

# On failure, print the evidence that is actually in the buffer: the lines
# about this app first, then the raw tail, so a death with no app lines at
# all is distinguishable from a crash the filter happened to miss.
dump_logcat() {
  echo "--- logcat (ytm-rs|AndroidRuntime|FATAL) ---"
  grep -E "ytm-rs|AndroidRuntime|FATAL" smoke-shots/logcat.txt | tail -50
  grep -qE "ytm-rs|AndroidRuntime|FATAL" smoke-shots/logcat.txt \
    || echo "(no matching lines)"
  echo "--- logcat (last 100 lines) ---"
  tail -100 smoke-shots/logcat.txt
}

adb install -r android/app/build/outputs/apk/debug/app-debug.apk || fail "install"
adb logcat -c || true
adb shell am start -n rs.ytm.android/.MainActivity || fail "start"

# Wait for the app to log its layout facts before judging them. A cold
# emulator start can take well past a fixed sleep, and an absent layout line
# only proves the app had not drawn yet, not that phone_nav is false. Poll
# logcat until both the layout and the safe-area insets lines appear.
WAITED=0
SEEN_PID=""
RELAUNCHED=""
while :; do
  adb logcat -d > smoke-shots/logcat.txt
  if grep -q "android layout:" smoke-shots/logcat.txt \
     && grep -q "safe-area insets" smoke-shots/logcat.txt; then
    break
  fi
  # `am start` returns before the process is necessarily registered, so an
  # empty pidof right after launch proves nothing yet. Only call it dead
  # when a pid was seen and then vanished, or when none ever appeared
  # within the grace period.
  PID=$(adb shell pidof rs.ytm.android 2>/dev/null | tr -d '\r' | awk '{print $1}')
  if [ -n "$PID" ]; then
    SEEN_PID="$PID"
  elif [ -n "$SEEN_PID" ]; then
    dump_logcat
    fail "process died after launch (pid $SEEN_PID vanished)"
  elif [ "$WAITED" -ge 30 ]; then
    dump_logcat
    fail "process never appeared within 30s of launch"
  fi
  # A cold emulator sometimes leaves the first process alive but never
  # drawing (seen in runs #84/#95/#105: pid present, zero app log lines).
  # Relaunch once, from that evidence; the layout assertion below is the
  # same and still has to pass on the relaunched process.
  if [ "$WAITED" -ge 90 ] && [ -z "$RELAUNCHED" ]; then
    RELAUNCHED=1
    echo "no layout after ${WAITED}s (pid ${SEEN_PID:-none}); relaunching once"
    adb shell dumpsys window windows 2>/dev/null | grep -m1 "mCurrentFocus" || true
    adb shell am force-stop rs.ytm.android || true
    sleep 3
    adb logcat -c || true
    adb shell am start -n rs.ytm.android/.MainActivity || fail "relaunch start"
    SEEN_PID=""
    WAITED=0
    continue
  fi
  if [ "$WAITED" -ge 180 ]; then
    echo "layout log lines after ${WAITED}s:"
    grep -E "android layout:|safe-area insets" smoke-shots/logcat.txt || echo "(none)"
    adb exec-out screencap -p > smoke-shots/00-no-layout.png || true
    dump_logcat
    fail "app did not log its layout within 180s (pid seen: ${SEEN_PID:-none})"
  fi
  sleep 5
  WAITED=$((WAITED + 5))
done
echo "layout logged after ~${WAITED}s"
adb shell pidof rs.ytm.android >/dev/null || fail "process died after launch"
adb exec-out screencap -p > smoke-shots/01-home.png

# The app logs its layout facts; a phone must navigate by the bottom bar.
grep -E "android layout:|safe-area insets" smoke-shots/logcat.txt || true
grep -q "phone_nav true" smoke-shots/logcat.txt || fail "phone_nav is not true on a phone"
grep -q "a11y font_scale=" smoke-shots/logcat.txt || fail "accessibility settings were not read"
grep -q "a11y tree enabled" smoke-shots/logcat.txt || fail "accessibility tree was not enabled"
grep -q "audio quality: wifi=" smoke-shots/logcat.txt || fail "audio quality settings were not read"
grep -q "video decoder:" smoke-shots/logcat.txt || fail "the video decoder was not probed"
grep -q "yt-dlp fallback: native extractor ready" smoke-shots/logcat.txt || fail "the native yt-dlp fallback self-test did not pass"
grep -E "FATAL EXCEPTION" smoke-shots/logcat.txt && fail "fatal exception in logcat"

# TalkBack's view of the app, through the same accessibility node tree a
# screen reader walks: the bottom navigation must be there as labelled,
# clickable nodes, not one blank canvas. uiautomator reads that tree
# without a screen reader running; the first dump is what asks the app
# for its tree, so a dump that comes back without the labels is retried
# while the tree is built, bounded like every other wait here. A dump
# can also come back "null root node" while the window has no
# accessibility focus yet, so the app's window focus is waited for
# first, and if the tree still does not show, TalkBack itself (present
# on the emulator image) is switched on for a second round of dumps
# and off again before any tap: a real screen reader connected is the
# state this proof is about anyway.
FOCUS_WAITED=0
while :; do
  FOCUS=$(adb shell dumpsys window windows 2>/dev/null | grep -m1 "mCurrentFocus" || true)
  case "$FOCUS" in *rs.ytm.android*) break ;; esac
  [ "$FOCUS_WAITED" -ge 30 ] && break
  sleep 3
  FOCUS_WAITED=$((FOCUS_WAITED + 3))
done
echo "window focus after ~${FOCUS_WAITED}s: ${FOCUS:-unknown}"
ANR_SEEN=0
a11y_dump_round() {
  for try in 1 2 3 4 5 6 7 8 9 10; do
    DUMP_OUT=$(adb shell uiautomator dump /sdcard/a11y-dump.xml 2>&1) || true
    # Run #120: every dump said "null root node" although run #107's
    # dump held the full labelled tree -- the window had lost
    # accessibility focus. Bring the app to the front again and give
    # the window time to take focus before the next dump.
    case "$DUMP_OUT" in
      *"null root node"*)
        adb shell am start -n rs.ytm.android/.MainActivity >/dev/null 2>&1 || true
        sleep 5
        continue
        ;;
    esac
    echo "a11y dump $try said: $DUMP_OUT"
    adb shell cat /sdcard/a11y-dump.xml > smoke-shots/a11y.xml 2>/dev/null || true
    # Switching TalkBack on can raise its own notification-permission
    # dialog over the app (run #106: the dump held only that dialog).
    # Dismiss it by tapping its "Don't allow" button, located from the
    # dump's own bounds, then dump again on the next try.
    # Run #122: the dump held Android's "Aeri isn't responding" ANR
    # dialog instead of the app (slow emulator, TalkBack round). Tap
    # "Wait" from the dump's own bounds and dump again; the labelled
    # navigation assertion below is unchanged.
    if grep -q "isn.t responding" smoke-shots/a11y.xml; then
      echo "dismissing the ANR dialog with Wait"
      TAP=$(python3 - <<'PYEOF3'
import re
xml = open("smoke-shots/a11y.xml", encoding="utf-8", errors="replace").read()
for node in re.findall(r"<node[^>]*>", xml):
    if 'text="Wait"' in node:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
PYEOF3
)
      [ -n "$TAP" ] && adb shell input tap $TAP || true
      ANR_SEEN=$((ANR_SEEN + 1))
      # Runs #128/#129: the dialog was still the whole dump after the
      # Wait tap and both dump rounds, although the app had logged its
      # layout and pushed its browse catalog seconds after launch -- the
      # emulator's ANR watchdog, not a blocked start. Wait longer and
      # bring the app forward; on a second sighting, relaunch it once
      # (as the layout wait already does) and keep dumping. The
      # labelled-navigation assertion below is unchanged either way.
      sleep 8
      if [ "$ANR_SEEN" -ge 2 ]; then
        echo "ANR dialog again; relaunching the app once"
        adb shell am force-stop rs.ytm.android || true
        sleep 3
        ANR_SEEN=0
      fi
      adb shell am start -n rs.ytm.android/.MainActivity >/dev/null 2>&1 || true
      sleep 5
      continue
    fi
    if grep -q "send you notifications" smoke-shots/a11y.xml; then
      echo "dismissing the TalkBack notification-permission dialog"
      TAP=$(python3 - <<'PYEOF'
import re
xml = open("smoke-shots/a11y.xml", encoding="utf-8", errors="replace").read()
for node in re.findall(r"<node[^>]*>", xml):
    if "allow" in node.lower() and "send you" not in node.lower():
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            # The last matching button is "Don't allow" (Allow comes first);
            # keep scanning so the final value wins.
            print((x1 + x2) // 2, (y1 + y2) // 2)
PYEOF
)
      TAP=$(echo "$TAP" | tail -1)
      [ -n "$TAP" ] && adb shell input tap $TAP || true
      sleep 3
      continue
    fi
    # Run #107: the dump held all five nav labels as Button nodes, but
    # AccessKit virtual views report clickable="false" in uiautomator
    # dumps, so the old clickable grep failed a working tree. Count a
    # nav label as actionable when its node is a Button/ToggleButton
    # class or clickable -- the same evidence TalkBack acts on.
    NAV_LABELS=$(python3 - <<'PYEOF2'
import re
xml = open("smoke-shots/a11y.xml", encoding="utf-8", errors="replace").read()
nav = {"Home","Beranda","Search","Cari","Library","Koleksi","Downloads","Unduhan","Settings","Pengaturan"}
found = set()
for node in re.findall(r"<node[^>]*>", xml):
    m = re.search(r'content-desc="([^"]*)"', node)
    if m and m.group(1) in nav and ('clickable="true"' in node or 'class="android.widget.Button"' in node or 'class="android.widget.ToggleButton"' in node):
        found.add(m.group(1))
print(len(found))
PYEOF2
)
    if [ "$NAV_LABELS" -ge 4 ]; then
      A11Y_OK=1
      return 0
    fi
    echo "a11y dump $try: $NAV_LABELS bottom-nav labels so far"
    sleep 4
  done
  return 1
}
A11Y_OK=""
a11y_dump_round || true
if [ -z "$A11Y_OK" ]; then
  echo "no tree without a screen reader; switching TalkBack on and dumping again"
  # Pre-grant its notification permission so no dialog covers the app.
  adb shell pm grant com.google.android.marvin.talkback \
    android.permission.POST_NOTIFICATIONS 2>/dev/null || true
  adb shell settings put secure enabled_accessibility_services \
    com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService || true
  adb shell settings put secure accessibility_enabled 1 || true
  sleep 8
  # TalkBack's first-run UI can take the foreground; bring the app back.
  adb shell am start -n rs.ytm.android/.MainActivity >/dev/null 2>&1 || true
  sleep 4
  adb exec-out screencap -p > smoke-shots/01b-talkback.png || true
  a11y_dump_round || true
  adb shell settings put secure enabled_accessibility_services "" || true
  adb shell settings put secure accessibility_enabled 0 || true
  sleep 3
fi
if [ -z "$A11Y_OK" ]; then
  # What the dump actually held, so the failure says whether the tree was
  # empty, unlabelled, or never dumped at all.
  A11Y_INFO="a11y dump said: ${DUMP_OUT:-} focus=${FOCUS:-unknown} talkback=$(adb shell pm list packages 2>/dev/null | grep -i talkback | tr '\n' ' ')"
  A11Y_INFO="$A11Y_INFO bytes=$(wc -c < smoke-shots/a11y.xml) nodes=$(grep -c '<node' smoke-shots/a11y.xml || true)"
  A11Y_INFO="$A11Y_INFO descs=$(grep -oE 'content-desc="[^"]+"' smoke-shots/a11y.xml | head -8 | tr '\n' ' ')"
  A11Y_INFO="$A11Y_INFO texts=$(grep -oE ' text="[^"]+"' smoke-shots/a11y.xml | head -8 | tr '\n' ' ')"
  A11Y_INFO="$A11Y_INFO classes=$(grep -oE 'class="[^"]+"' smoke-shots/a11y.xml | sort | uniq -c | sort -rn | head -6 | tr '\n' ' ')"
  echo "$A11Y_INFO"
  adb shell dumpsys accessibility 2>/dev/null | grep -iE "ytm|service|window" | head -20 || true
  fail "accessibility tree has no labelled bottom navigation (TalkBack would find a blank canvas)"
fi
echo "a11y tree: bottom navigation labelled and clickable"
grep -oE 'content-desc="[^"]*"' smoke-shots/a11y.xml | sort | uniq -c | sort -rn | head -15 || true

# App Shortcuts and the home-screen widget must be registered with the
# system, not just present in the APK: ask the shortcut and appwidget
# services what they hold for this package.
adb shell dumpsys shortcut > smoke-shots/shortcuts.txt 2>/dev/null || true
grep -q "rs.ytm.android" smoke-shots/shortcuts.txt \
  || fail "no app shortcuts registered for rs.ytm.android"
for id in resume search liked downloads; do
  grep -q "$id" smoke-shots/shortcuts.txt \
    || fail "app shortcut $id is not registered"
done
echo "app shortcuts registered: resume search liked downloads"
adb shell dumpsys appwidget > smoke-shots/appwidget.txt 2>/dev/null || true
grep -q "PlaybackWidget" smoke-shots/appwidget.txt \
  || fail "home-screen widget provider is not registered"
echo "home-screen widget provider registered"

# Android Auto must find a MediaBrowserService to bind, declared with the
# automotive capability, and Rust must actually have pushed it a browse
# catalog (recent/liked/downloads) for the car to list. The package
# manager's own record is the evidence, not the manifest in the repo.
adb shell dumpsys package rs.ytm.android > smoke-shots/package.txt 2>/dev/null || true
grep -q "android.media.browse.MediaBrowserService" smoke-shots/package.txt \
  || fail "no MediaBrowserService declared for Android Auto"
grep -q "PlaybackService" smoke-shots/package.txt \
  || fail "PlaybackService is not the declared media browser service"
# The discovery query Android Auto itself makes: our service must answer
# it. (dumpsys package does not print the application meta-data carrying
# the automotive declaration; the lint-checked manifest carries that.)
adb shell cmd package query-services --components \
  -a android.media.browse.MediaBrowserService > smoke-shots/browser-services.txt 2>/dev/null || true
grep -q "rs.ytm.android" smoke-shots/browser-services.txt \
  || fail "MediaBrowserService does not answer the Android Auto discovery query"
echo "android auto media browser service registered"
adb logcat -d > smoke-shots/logcat.txt
grep -q "browse catalog stored:" smoke-shots/logcat.txt \
  || fail "Rust never pushed a browse catalog for Android Auto"
grep "browse catalog" smoke-shots/logcat.txt | tail -2 || true
# The yt-dlp fallback on Android is the native extractor (no helper binary
# can execute there): at startup it runs its pickers over a shaped answer
# and logs the result, so the fallback path is exercised in the emulator
# without a signed-in account or YouTube traffic.
grep -q "yt-dlp fallback: native extractor ready" smoke-shots/logcat.txt \
  || fail "the native yt-dlp fallback did not pass its startup self-test"
grep "yt-dlp fallback" smoke-shots/logcat.txt | tail -2 || true


# Screen size, for tap coordinates.
read -r W H <<< "$(adb shell wm size | sed -n 's/.*: \([0-9]*\)x\([0-9]*\)/\1 \2/p')"
[ -n "${W:-}" ] || fail "could not read screen size"
echo "screen ${W}x${H}"

# Tap Search in the bottom navigation (second of five items): the palette
# opens over Home. The tap point is derived from the layout the app logged,
# not from the raw screen: the canvas ends above the bottom safe-area inset,
# whose height varies with the navigation mode (gesture bar vs buttons), and
# the 64 pt navigation bar sits at the canvas's bottom edge. A fixed offset
# from the screen bottom lands under the canvas when the inset is tall.
INSET_B=$(grep "safe-area insets" smoke-shots/logcat.txt | tail -1 \
  | sed -n 's/.* b=\([0-9]*\).*/\1/p')
PPP=$(grep "android layout:" smoke-shots/logcat.txt | tail -1 \
  | sed -n 's/.*ppp \([0-9.]*\).*/\1/p')
[ -n "${INSET_B:-}" ] && [ -n "${PPP:-}" ] \
  || fail "could not read insets/ppp from the layout log"
TAP_Y=$(awk -v h="$H" -v b="$INSET_B" -v p="$PPP" \
  'BEGIN { printf "%d", h - b - 32 * p }')
echo "tap Search at $((W * 3 / 10)),$TAP_Y (inset_b=$INSET_B ppp=$PPP)"
TAP_INFO="screen ${W}x${H} tap $((W * 3 / 10)),$TAP_Y inset_b=$INSET_B ppp=$PPP"
adb shell input swipe $((W * 3 / 10)) "$TAP_Y" $((W * 3 / 10)) "$TAP_Y" 60
TAPS=1
# Prove the palette itself opened, from the app's own log, before judging
# Back against it: a changed screenshot alone could be the navigation pill
# travelling, and then "Back did not close the palette" would blame Back
# for a palette that was never there.
WAITED=0
while :; do
  sleep 2
  WAITED=$((WAITED + 2))
  adb logcat -d > smoke-shots/logcat.txt
  grep -q "palette opened" smoke-shots/logcat.txt && break
  # A first tap can be spent focusing the window before the navigation's
  # interact rects exist; a user taps again. Bounded, same tap point, and
  # the palette still has to open and then close by Back below.
  if [ "$WAITED" -ge 6 ] && [ "$TAPS" -lt 3 ]; then
    TAPS=$((TAPS + 1))
    echo "palette not open yet; tapping Search again ($TAPS)"
    adb shell input swipe $((W * 3 / 10)) "$TAP_Y" $((W * 3 / 10)) "$TAP_Y" 60
    WAITED=0
  fi
  if [ "$WAITED" -ge 20 ]; then
    adb exec-out screencap -p > smoke-shots/02-palette.png
    dump_logcat
    fail "tapping Search in the bottom navigation did not open the palette"
  fi
done
echo "palette opened after ~${WAITED}s"
sleep 2
adb exec-out screencap -p > smoke-shots/02-palette.png
cmp -s smoke-shots/01-home.png smoke-shots/02-palette.png \
  && fail "tapping Search in the bottom navigation changed nothing"

# Let the app go idle, then Back: it must close the palette without needing
# a touch to wake a frame first. The palette's text box raises the keyboard,
# and Android spends the first Back dismissing that, so Back is pressed
# again while the log shows the keyboard took it and no Back has reached
# the app yet. The assertion is the log's own evidence, not a screenshot
# guess: a Back handled with the palette open, and the palette gone after.
sleep 6
BACKS=0
WAITED=0
while :; do
  adb shell input keyevent KEYCODE_BACK
  BACKS=$((BACKS + 1))
  sleep 4
  adb logcat -d > smoke-shots/logcat.txt
  if grep -q "back handled, palette open: true" smoke-shots/logcat.txt; then
    break
  fi
  # No Back reached the app: either the keyboard spent it (then the next
  # Back is the app's) or delivery is slow. Bounded, and every press is
  # still only Back — no touch wakes the app for it.
  if [ "$BACKS" -ge 4 ]; then
    adb exec-out screencap -p > smoke-shots/03-after-back.png
    grep -E "back pressed|back handled|keyboard dismissed|ime visible|surrendering" smoke-shots/logcat.txt || true
    dump_logcat
    fail "Back from idle did not close the palette (no back handled with palette open after $BACKS presses)"
  fi
done
echo "palette closed by Back after $BACKS press(es)"
grep -q "palette closed" smoke-shots/logcat.txt \
  || fail "Back was handled with the palette open but the palette did not close"
adb exec-out screencap -p > smoke-shots/03-after-back.png
grep -E "back pressed|back handled|keyboard dismissed|ime visible|surrendering" smoke-shots/logcat.txt || true
cmp -s smoke-shots/02-palette.png smoke-shots/03-after-back.png \
  && fail "Back from idle did not close the palette"

# A song actually plays: seed two downloaded songs (generated tones, no
# account, no network), open Library > Downloads through the App Shortcut
# deep link, tap the first, and require the app's own log to show it
# started, finished, and the queue advanced to the second. This is the
# playback pipeline end to end -- decode, output clock, finish, advance --
# not a screenshot of a play button. Newest first is the Downloads order,
# so the first song's file is touched after the second's.
python3 - <<'PYEOF4'
import json, math, struct, wave
def tone(path, seconds, hz):
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(22050)
        frames = b"".join(struct.pack("<h", int(6000 * math.sin(2 * math.pi * hz * i / 22050)))
                           for i in range(22050 * seconds))
        w.writeframes(frames)
tone("smoke-shots/smoke-two.wav", 60, 330)
tone("smoke-shots/smoke-one.wav", 4, 440)
music = "/storage/emulated/0/Android/data/rs.ytm.android/files/Music/Aeri"
def entry(name, title, seconds):
    return {"path": f"{music}/{name}", "duration_ms": seconds * 1000, "loudness_db": None,
            "track": {"id": name[:-4], "title": title,
                      "artists": [{"name": "Smoke Test", "id": None}], "album": None,
                      "duration": seconds, "thumbs": [], "track_nr": None, "plays": None}}
index = {"smoke-one": entry("smoke-one.wav", "Smoke Song One", 4),
         "smoke-two": entry("smoke-two.wav", "Smoke Song Two", 60)}
open("smoke-shots/downloads.json", "w").write(json.dumps(index))
PYEOF4
adb shell mkdir -p /storage/emulated/0/Android/data/rs.ytm.android/files/Music/Aeri || fail "seed downloads folder"
adb push smoke-shots/smoke-two.wav /storage/emulated/0/Android/data/rs.ytm.android/files/Music/Aeri/ >/dev/null || fail "seed second song"
sleep 2
adb push smoke-shots/smoke-one.wav /storage/emulated/0/Android/data/rs.ytm.android/files/Music/Aeri/ >/dev/null || fail "seed first song"
# Pin the order by mtime, not push timing: Downloads is newest first, and
# run #186's queue index showed the first song was not first in the queue.
adb shell touch -t 202601010000 /storage/emulated/0/Android/data/rs.ytm.android/files/Music/Aeri/smoke-two.wav || fail "date second song"
adb shell touch -t 202601020000 /storage/emulated/0/Android/data/rs.ytm.android/files/Music/Aeri/smoke-one.wav || fail "date first song"
adb shell am force-stop rs.ytm.android || true
sleep 2
adb shell run-as rs.ytm.android mkdir -p files/data || fail "run-as data dir (debug build must be debuggable)"
# Streamed in: the app uid cannot read a file adb pushed to /sdcard
# (run #143), and run-as owns the data dir it writes.
adb exec-in run-as rs.ytm.android sh -c 'cat > files/data/downloads.json' \
  < smoke-shots/downloads.json || fail "seed downloads.json into the data dir"
adb logcat -c || true
# The relaunch can raise the notification-permission dialog over the app
# (run #146's dump was exactly that dialog); grant it beforehand, as a
# listener who already allowed notifications would have it.
adb shell pm grant rs.ytm.android android.permission.POST_NOTIFICATIONS || true
adb shell am start -n rs.ytm.android/.MainActivity || fail "relaunch for the playback test"
WAITED=0
while :; do
  sleep 3
  WAITED=$((WAITED + 3))
  adb logcat -d > smoke-shots/logcat.txt
  grep -q "android layout:" smoke-shots/logcat.txt && break
  [ "$WAITED" -ge 90 ] && { dump_logcat; fail "app did not relaunch for the playback test"; }
done
# Downloads in the bottom navigation, tapped from the accessibility
# dump's own bounds for that node (the tree TalkBack walks), not a fixed
# fraction of the screen: run #145's dump proved a fixed tap can land
# with the search palette open instead of the Downloads page. If the
# palette is up, Back closes it first, as a listener would. Then tap the
# first song's row, also located from the dump, retrying while the page
# settles. The song still has to be listed and play through below.
TAP=""
for try in 1 2 3 4 5 6 7 8 9 10 11 12; do
  adb shell uiautomator dump /sdcard/a11y-dump.xml >/dev/null 2>&1 || true
  adb shell cat /sdcard/a11y-dump.xml > smoke-shots/downloads.xml 2>/dev/null || true
  ACTION=$(W="$W" PPP="$PPP" python3 - <<'PYEOF5'
import os, re
xml = open("smoke-shots/downloads.xml", encoding="utf-8", errors="replace").read()
nodes = re.findall(r"<node[^>]*>", xml)
# Virtual-view bounds can come back in egui points, not screen pixels
# (run #147: the Downloads tap opened the Search palette, the point
# where a points-space x lands on the pixel screen). If the widest
# bound is far narrower than the screen, scale by pixels-per-point.
width = int(os.environ.get("W") or 0)
ppp = float(os.environ.get("PPP") or 1)
widest = max((int(m.group(1)) for m in re.finditer(r'bounds="\[\d+,\d+\]\[(\d+),\d+\]"', xml)), default=0)
scale = ppp if width and widest and widest < width * 0.6 else 1.0
def centre(node):
    m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
    if not m: return None
    x1, y1, x2, y2 = map(int, m.groups())
    return f"{round((x1 + x2) / 2 * scale)} {round((y1 + y2) / 2 * scale)}"
for node in nodes:
    if "Smoke Song One" in node and centre(node):
        print("song", centre(node)); raise SystemExit
# The palette's nodes stay in the accessibility tree even while it is
# closed (runs #145-#149: its Search box was in every dump, and treating
# that as "palette open" meant Downloads was never tapped). Only the
# song row or the Downloads item decide the next tap.
for node in nodes:
    if 'text="Don' in node and "allow" in node and centre(node):
        print("dismiss", centre(node)); raise SystemExit
for node in nodes:
    if 'content-desc="Downloads"' in node and centre(node):
        print("downloads", centre(node)); raise SystemExit
print("wait")
PYEOF5
)
  echo "downloads dump $try: action=$ACTION screen=${W}x${H} tap_y=$TAP_Y"
  LAST_ACTION=$ACTION
  case "$ACTION" in
    song*) TAP=${ACTION#song }; break ;;
    back\ *) echo "downloads dump $try: search palette open, tapping its Back"
          adb shell input swipe ${ACTION#back } ${ACTION#back } 60 ;;
    back) echo "downloads dump $try: search palette open, pressing Back"
          adb shell input keyevent 4 ;;
    dismiss*) echo "downloads dump $try: permission dialog up, tapping Don't allow"
          adb shell input swipe ${ACTION#dismiss } ${ACTION#dismiss } 60 ;;
    downloads*) echo "downloads dump $try: tapping Downloads at ${ACTION#downloads }"
          adb shell input swipe ${ACTION#downloads } ${ACTION#downloads } 60 ;;
    *) echo "downloads dump $try: first song not listed yet" ;;
  esac
  sleep 4
done
if [ -z "$TAP" ]; then
  adb exec-out screencap -p > smoke-shots/04-downloads.png || true
  adb logcat -d > smoke-shots/logcat.txt || true
  TAP_INFO="last action=${LAST_ACTION:-none} screen=${W}x${H} tap_y=$TAP_Y downloads dump descs=$(grep -oE 'content-desc="[^"]+"' smoke-shots/downloads.xml | head -12 | tr '\n' ' ') texts=$(grep -oE ' text="[^"]+"' smoke-shots/downloads.xml | head -12 | tr '\n' ' ')"
  echo "$TAP_INFO"
  dump_logcat
  fail "seeded download is not listed in Library > Downloads"
fi
echo "tapping Smoke Song One at $TAP"
adb shell input swipe $TAP $TAP 60
WAITED=0
while :; do
  sleep 3
  WAITED=$((WAITED + 3))
  adb logcat -d > smoke-shots/logcat.txt
  # The hand-off may be a plain finish or a gapless/crossfade advance,
  # depending on settings; either proves the first song played through
  # and the queue moved on, and the second song sounding is its own line.
  if grep -q "playback: started smoke-one" smoke-shots/logcat.txt \
     && grep -qE "playback: song finished|playback: gapless advance" smoke-shots/logcat.txt \
     && grep -qE "playback: started smoke-two|playback: gapless advance" smoke-shots/logcat.txt; then
    break
  fi
  if [ "$WAITED" -ge 75 ]; then
    adb exec-out screencap -p > smoke-shots/04-playback.png || true
    grep -E "playback:|bottom nav item" smoke-shots/logcat.txt || true
    dump_logcat
    fail "a downloaded song did not play through and advance the queue"
  fi
done
echo "playback: first song played, finished, queue advanced to the second"
grep -E "playback:" smoke-shots/logcat.txt | tail -5 || true
adb exec-out screencap -p > smoke-shots/04-playback.png || true

adb shell pidof rs.ytm.android >/dev/null || fail "process died during the test"
adb logcat -d > smoke-shots/logcat.txt
grep -E "FATAL EXCEPTION" smoke-shots/logcat.txt && fail "fatal exception in logcat"
# PiP params are built on playback-state pushes: aspect follows video vs
# cover and the floating window carries transport actions.
grep -q "pip: params" smoke-shots/logcat.txt || fail "picture-in-picture params were never built"
echo "SMOKE OK"
