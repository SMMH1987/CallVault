#!/usr/bin/env bash
# Watched folders of past recordings, on one emulator with a fake hub (scripts/fake-watched-hub.py).
# Fake files only (generated tones), named like Samsung's call recorder:
#   A  "Call recording 09121234567_241205_143012.m4a"  -> sent once, with its number and time
#   A' same bytes, renamed                              -> NOT sent (same content)
#   B  "Call recording Ali Rezaei_241206_101500.m4a"    -> sent (name in place of a number)
#   C  content the company already has (other phone)    -> NOT sent
#   D  modified just now (maybe still recording)        -> NOT sent until it settles
#   notes.txt                                           -> ignored
# A second scan sends nothing new. Writes emulator-report/summary.md. Exit 1 on failure.
# The upload name is ASCII-only (spaces become "_"), so the checks below look for "_" forms.
set -u
OUT=emulator-report; mkdir -p "$OUT"; S="$OUT/summary.md"; FAILS=0
PKG=com.baba.callvault; DIR=files/WatchedE2E; TMP=/data/local/tmp/watched
# shell may not write /sdcard/Android/data/<pkg> (Permission denied on API 30 and 34): push to
# /data/local/tmp, then copy into the app's internal files with run-as (debug build).
put() { adb push "$1" "$TMP/x" > /dev/null && adb shell chmod 644 "$TMP/x" && adb shell "run-as $PKG cp $TMP/x \"$DIR/$2\""; }
ok() { echo "✅ $1" >> "$S"; }
bad() { echo "❌ $1" >> "$S"; FAILS=$((FAILS+1)); }
state() { curl -fsS http://127.0.0.1:8766/_state; }
count() { state | python3 -c "import json,sys; print(len(json.load(sys.stdin)['$1']))"; }
echo "# Watched folders (past recordings)" > "$S"; echo "" >> "$S"

W=$(mktemp -d)
for f in A:440 B:550 C:660 D:770; do
  ffmpeg -nostdin -loglevel error -f lavfi -i "sine=f=${f#*:}:d=3" -c:a aac "$W/${f%%:*}.m4a"
done
SHA_C=$(sha256sum "$W/C.m4a" | cut -d' ' -f1)
python3 scripts/fake-watched-hub.py 8766 "$SHA_C" & HUB=$!
sleep 1
adb logcat -c; adb logcat -v threadtime > "$OUT/logcat.txt" 2>&1 & LC=$!

APK=$(ls app/build/outputs/apk/full/debug/*.apk | head -1)
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1 && ok "app installed" || bad "install failed: $(tail -1 "$OUT/install.txt")"
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 6
R=$(adb shell "am broadcast -n $PKG/com.baba.callvault.debug.WatchedE2eReceiver -a com.baba.callvault.debug.WATCHED_E2E --es url http://10.0.2.2:8766 --es key hdv_e2e_test --es dir WatchedE2E" | tr -d '\r')
echo "broadcast: \`$(echo "$R" | tail -1)\`" >> "$S"

adb shell mkdir -p $TMP; adb shell chmod 777 $TMP; adb shell run-as $PKG mkdir -p "$DIR"
put "$W/A.m4a" "Call recording 09121234567_241205_143012.m4a"
put "$W/A.m4a" "renamed copy_241205_143012.m4a"
put "$W/B.m4a" "Call recording Ali Rezaei_241206_101500.m4a"
put "$W/C.m4a" "Call recording 09350000000_241207_090000.m4a"
put "$W/D.m4a" "Call recording 09120000000_241208_120000.m4a"
echo "not audio" > "$W/notes.txt"; put "$W/notes.txt" "notes.txt"
# old files: as they would be in a real recorder folder; D keeps "now" (may still be recording)
for n in "Call recording 09121234567_241205_143012.m4a" "renamed copy_241205_143012.m4a" \
         "Call recording Ali Rezaei_241206_101500.m4a" "Call recording 09350000000_241207_090000.m4a" notes.txt; do
  adb shell "run-as $PKG touch -m -d '2024-12-07 10:00:00' \"$DIR/$n\""
done
adb shell run-as $PKG ls -l "$DIR" > "$OUT/folder.txt" 2>&1

scan() { adb shell "am broadcast -n $PKG/com.baba.callvault.debug.WatchedE2eReceiver -a com.baba.callvault.debug.WATCHED_E2E --es action scan" > /dev/null; }
scan
for i in $(seq 1 60); do [ "$(count uploads)" -ge 2 ] && break; sleep 3; done
sleep 10; state > "$OUT/hub-state-1.json"; ST=$(cat "$OUT/hub-state-1.json")

[ "$(count uploads)" = 2 ] && ok "first scan sent exactly 2 files (A and B)" || bad "first scan sent $(count uploads) files, expected 2"
echo "$ST" | grep -q "09121234567_241205_143012" && ok "A was sent" || bad "A was not sent"
echo "$ST" | grep -q "Ali_Rezaei_241206" && ok "B (contact name in the file name) was sent" || bad "B was not sent"
echo "$ST" | grep -q "renamed_copy" && bad "the renamed copy of A was sent" || ok "renamed copy of A was NOT sent (same content)"
echo "$ST" | grep -q "09350000000" && bad "C (already in the company) was sent" || ok "C, already sent by another phone, was NOT sent"
echo "$ST" | grep -q "09120000000" && bad "D (just modified) was sent while it may still be recording" || ok "D (modified just now) waited"
echo "$ST" | grep -q "notes.txt" && bad "a non-audio file was sent" || ok "notes.txt ignored"
echo "$ST" | python3 -c '
import json,sys
s=json.load(sys.stdin)
up=[u for u in s["uploads"] if "09121234567" in (u["filename"] or "")]
calls={c["id"]:c for c in s["calls"].values()}
c=calls.get(up[0]["call"]) if up else None
ok = c and c["phone"]=="09121234567" and c["started_at"].startswith("2024-12-05T14:30:12") and up[0]["source"]=="import"
print(json.dumps(c)); sys.exit(0 if ok else 1)' > "$OUT/call-A.json" \
  && ok "A's call has number 09121234567, time 2024-12-05 14:30:12 (from the file name) and source=import" \
  || bad "A's call details wrong: $(cat "$OUT/call-A.json")"
[ "$(state | python3 -c 'import json,sys; print(json.load(sys.stdin)["known_asks"])')" -ge 1 ] \
  && ok "the phone asked the hub which contents it already has before uploading" || bad "the phone never asked /v1/recordings/known"

# second scan: nothing new may be sent
KA=$(state | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["known_asked"]))')
scan; sleep 25
[ "$(count uploads)" = 2 ] && ok "second scan sent nothing new" || bad "second scan sent $(count uploads) files in all"
KB=$(state | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["known_asked"]))')
[ "$KB" = "$KA" ] && ok "second scan re-hashed nothing (ledger)" || echo "ℹ️ second scan asked about $((KB-KA)) hashes" >> "$S"

# D settles: now it is sent
adb shell "run-as $PKG touch -m -d '2024-12-08 12:30:00' \"$DIR/Call recording 09120000000_241208_120000.m4a\""
scan
for i in $(seq 1 30); do [ "$(count uploads)" -ge 3 ] && break; sleep 3; done
[ "$(count uploads)" = 3 ] && ok "D was sent once it had settled" || bad "after settling, uploads = $(count uploads), expected 3"
state > "$OUT/hub-state-2.json"

{
  echo "<details><summary>diagnostics</summary>"; echo '```'
  cat "$OUT/folder.txt"; echo "== hub state"; cat "$OUT/hub-state-2.json"
  echo "== app lines"; grep -iE "CV:Watched|WatchedFolder|HubUpload|HubCallLog|WM-" "$OUT/logcat.txt" | tail -40
  echo "== jobs"; adb shell dumpsys jobscheduler 2>/dev/null | grep -iE "callvault" | head -15
  echo "== folder as the app sees it"; cat "$OUT/folder.txt"
  echo '```'; echo "</details>"
} >> "$S"
adb exec-out screencap -p > "$OUT/screen.png" 2>/dev/null
kill $HUB $LC 2>/dev/null
echo "" >> "$S"; echo "Failures: $FAILS" >> "$S"; cat "$S"; cat "$S" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
[ $FAILS -eq 0 ]
