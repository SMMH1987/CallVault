#!/usr/bin/env bash
# End-to-end test of the live secretary on an Android emulator, both editions (full and demo).
# Run by .github/workflows/secretary-e2e.yml inside android-emulator-runner. Needs HUB_URL and
# DEVICE_KEY in the environment. The customer's sentences are sent as text (an emulator has no
# microphone); the app's real conversation loop talks to the real hub and its language model.
# Writes emulator-report/ (summary.md, per-edition JSON, screenshots, logcat). Exit code 1 on failure.
set -u
OUT=emulator-report
mkdir -p "$OUT"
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
  adb install -r -g "$APK" > "$OUT/install-$FLAVOR.txt" 2>&1 || { echo "❌ install failed" >> "$SUMMARY"; FAILS=$((FAILS+1)); echo "::endgroup::"; continue; }
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1
  sleep 8; shot "$FLAVOR-launch"
  adb shell "am broadcast -n $PKG/com.baba.callvault.debug.SecretaryE2eReceiver -a com.baba.callvault.debug.SECRETARY_E2E --es url '$HUB_URL' --es key '$DEVICE_KEY' --es lines '$LINES'" > /dev/null
  RES=""
  for i in $(seq 1 60); do       # up to 2 minutes for greeting + 4 answers
    sleep 2
    RES=$(adb shell run-as "$PKG" cat files/secretary-e2e.json 2>/dev/null | tr -d '\r')
    [ -n "$RES" ] && break
  done
  echo "$RES" > "$OUT/secretary-$FLAVOR.json"
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 3; shot "$FLAVOR-after"
  if [ -z "$RES" ]; then
    echo "❌ no result within 2 minutes (see logcat, tag SecretaryE2E)" >> "$SUMMARY"; FAILS=$((FAILS+1))
  else
    python3 - "$OUT/secretary-$FLAVOR.json" >> "$SUMMARY" <<'PY' || FAILS=$((FAILS+1))
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
ok = d.get("ok") is True
print(("✅ passed" if ok else "❌ failed") + f" · session `{d.get('session', '-')}` · end: {d.get('phase', '-')} / {d.get('outcome', '-')}"
      + f" · speech keys from hub: {'yes' if d.get('speech_keys_from_hub') else 'no'}")
if d.get("error"): print(f"\nError: `{d['error']}`")
print("\n| Who | Text | Action | Time |\n|---|---|---|---|")
print(f"| Secretary | {d.get('greeting') or '-'} | greeting | |")
for t in d.get("turns", []):
    print(f"| Customer | {t['customer']} | | |")
    print(f"| Secretary | {t['agent']} | {t['action']}{' (order)' if t.get('order_complete') else ''} | {t['ms']} ms |")
print()
sys.exit(0 if ok else 1)
PY
  fi
  echo "::endgroup::"
done

kill $LOGCAT 2>/dev/null
grep -n "SecretaryE2E" "$OUT/logcat.txt" > "$OUT/secretary-log.txt" || true
grep -n -A30 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -B2 -A30 "Process: com.baba.callvault" > "$OUT/crashes.txt" || true
if [ -s "$OUT/crashes.txt" ]; then echo "❌ crash in logcat (crashes.txt)" >> "$SUMMARY"; FAILS=$((FAILS+1)); fi
echo "" >> "$SUMMARY"; echo "**Result: $([ $FAILS = 0 ] && echo 'all passed' || echo "$FAILS failed")**" >> "$SUMMARY"
cat "$SUMMARY"
[ "$FAILS" = 0 ] && touch "$OUT/PASSED"
exit 0
