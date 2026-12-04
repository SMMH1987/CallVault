#!/usr/bin/env bash
# End-to-end test of the live secretary on an Android emulator, both editions (full and demo).
# Run by .github/workflows/secretary-e2e.yml inside android-emulator-runner. Needs HUB_URL and
# DEVICE_KEY in the environment. Voice mode: a synthetic customer (Soniox TTS, another voice) is fed
# into the secretary's real ears as a fake microphone; the secretary's voice is recorded and turned
# back into text. The customer audio is made ONCE and cached in test-audio/ (GitHub cache), so later
# runs reuse it; only the secretary's own answer and its STT are spent each run.
# Writes emulator-report/ (summary.md, per-edition JSON, screenshots, logcat). Exit code 1 on failure.
set -u
OUT=emulator-report
CACHE=test-audio
mkdir -p "$OUT" "$CACHE"
SUMMARY="$OUT/summary.md"
LINES='سلام، وقت بخیر|قیمت گل رز شاخه‌ای چنده؟|ده شاخه می‌خوام برای فردا، به نام رضایی|ممنون، خداحافظ'
FAILS=0
n=0
shot() { n=$((n+1)); adb exec-out screencap -p > "$OUT/$(printf '%02d' $n)-$1.png" 2>/dev/null || true; }

{
  echo "# Live secretary, end-to-end on the emulator"
  echo ""
  echo "Hub: \`$HUB_URL\` · Android $(adb shell getprop ro.build.version.release | tr -d '\r') · customer sentences: \`$LINES\`"
  echo ""
} > "$SUMMARY"

adb logcat -c
adb logcat -v threadtime > "$OUT/logcat.txt" 2>&1 &
LOGCAT=$!

for FLAVOR in full demo; do
  APK=$(ls app/build/outputs/apk/$FLAVOR/debug/*.apk 2>/dev/null | head -1)
  PKG=com.baba.callvault; [ "$FLAVOR" = demo ] && PKG=com.baba.callvault.demo
  echo "::group::$FLAVOR"
  echo "## Edition: $FLAVOR" >> "$SUMMARY"
  if [ -z "$APK" ]; then echo "❌ no APK built" >> "$SUMMARY"; FAILS=$((FAILS+1)); echo "::endgroup::"; continue; fi
  echo "APK \`$(basename "$APK")\` ($(du -m "$APK" | cut -f1) MB)" >> "$SUMMARY"
  if ! adb install -r -g "$APK" > "$OUT/install-$FLAVOR.txt" 2>&1; then
    echo "❌ install failed: \`$(tail -1 "$OUT/install-$FLAVOR.txt" | tr -d '\r')\` (free space: $(adb shell df -h /data | tail -1 | tr -s ' ' | cut -d' ' -f4))" >> "$SUMMARY"
    cat "$OUT/install-$FLAVOR.txt"; FAILS=$((FAILS+1)); echo "::endgroup::"; continue
  fi
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1
  sleep 8; shot "$FLAVOR-launch"
  # cached customer audio in (made once, reused)
  adb shell run-as "$PKG" mkdir -p files/customer
  for f in "$CACHE"/*.pcm; do
    [ -f "$f" ] || continue
    adb exec-in run-as "$PKG" sh -c "cat > files/customer/$(basename "$f")" < "$f"
  done
  adb shell "am broadcast -n $PKG/com.baba.callvault.debug.SecretaryE2eReceiver -a com.baba.callvault.debug.SECRETARY_E2E --es url '$HUB_URL' --es key '$DEVICE_KEY' --es lines '$LINES' --es voice 1" > /dev/null
  RES=""
  for i in $(seq 1 180); do      # up to 6 minutes: real-time speech both ways
    sleep 2
    RES=$(adb shell run-as "$PKG" cat files/secretary-e2e.json 2>/dev/null | tr -d '\r')
    [ -n "$RES" ] && break
  done
  echo "$RES" > "$OUT/secretary-$FLAVOR.json"
  # customer audio back to the cache; recordings into the report
  for f in $(adb shell run-as "$PKG" ls files/customer 2>/dev/null | tr -d '\r'); do
    [ -f "$CACHE/$f" ] || adb exec-out run-as "$PKG" cat "files/customer/$f" > "$CACHE/$f"
  done
  mkdir -p "$OUT/audio-$FLAVOR"
  for f in $(adb shell run-as "$PKG" ls files/audio 2>/dev/null | tr -d '\r'); do
    adb exec-out run-as "$PKG" cat "files/audio/$f" > "$OUT/audio-$FLAVOR/$f"
  done
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 3; shot "$FLAVOR-after"
  if [ -z "$RES" ]; then
    echo "❌ no result within 6 minutes (see logcat, tag SecretaryE2E)" >> "$SUMMARY"; FAILS=$((FAILS+1))
  else
    python3 - "$OUT/secretary-$FLAVOR.json" >> "$SUMMARY" <<'PY' || FAILS=$((FAILS+1))
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
ok = d.get("ok") is True
print(("✅ passed" if ok else "❌ failed") + f" · session `{d.get('session', '-')}` · end: {d.get('phase', '-')} / {d.get('outcome', '-')}"
      + f" · speech keys from hub: {'yes' if d.get('speech_keys_from_hub') else 'no'}")
if "customer_likeness_avg" in d:
    print(f"\nVoice: customer heard correctly {d.get('customer_likeness_avg', 0):.0%} · secretary voice round trip {d.get('secretary_likeness_avg', 0):.0%}"
          + f" (pass ≥ 60%) · customer audio made now {d.get('customer_audio_made_now', 0)}, from cache {d.get('customer_audio_from_cache', 0)}")
for k in ("error", "engine_error", "stt_error"):
    if d.get(k): print(f"\n{k}: `{d[k]}`")
print(f"\nvoices: customer `{d.get('customer_voice', '-')}`, secretary `{d.get('secretary_voice', '-')}`")
print("\n| Who | Text | Action | Time |\n|---|---|---|---|")
print(f"| Secretary | {d.get('greeting') or '-'} | greeting | |")
for t in d.get("turns", []):
    print(f"| Customer | {t['customer']} | | |")
    print(f"| Secretary | {t['agent']} | {t['action']}{' (order)' if t.get('order_complete') else ''} | {t['ms']} ms |")
print()
sys.exit(0 if ok else 1)
PY
  fi
  adb uninstall "$PKG" > /dev/null 2>&1   # free the emulator's storage for the next edition
  echo "::endgroup::"
done

kill $LOGCAT 2>/dev/null
grep -n "SecretaryE2E" "$OUT/logcat.txt" > "$OUT/secretary-log.txt" || true
echo "::group::secretary log"; grep -E "SecretaryE2E|Soniox|secretary" "$OUT/logcat.txt" | grep -v RESULT | tail -60; echo "::endgroup::"
grep -n -A30 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -B2 -A30 "Process: com.baba.callvault" > "$OUT/crashes.txt" || true
if [ -s "$OUT/crashes.txt" ]; then echo "❌ crash in logcat (crashes.txt)" >> "$SUMMARY"; FAILS=$((FAILS+1)); fi
echo "" >> "$SUMMARY"; echo "**Result: $([ $FAILS = 0 ] && echo 'all passed' || echo "$FAILS failed")**" >> "$SUMMARY"
cat "$SUMMARY"
[ "$FAILS" = 0 ] && touch "$OUT/PASSED"
exit 0
