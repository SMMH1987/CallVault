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
CHAIN_WAIT=${CHAIN_WAIT:-240}   # seconds the phone waits for the hub's transcript + summary after uploading the test call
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
  PKG=ir.hamdabir.app; [ "$FLAVOR" = demo ] && PKG=ir.hamdabir.app.demo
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
  adb shell "am broadcast -n $PKG/com.baba.callvault.debug.SecretaryE2eReceiver -a com.baba.callvault.debug.SECRETARY_E2E --es url '$HUB_URL' --es key '$DEVICE_KEY' --es lines '$LINES' --es voice 1 --es chain $CHAIN_WAIT" > /dev/null
  RES=""
  for i in $(seq 1 330); do      # up to 11 minutes: real-time speech both ways + the hub's transcript/summary wait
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
    echo "❌ no result within 11 minutes (see logcat, tag SecretaryE2E)" >> "$SUMMARY"; FAILS=$((FAILS+1))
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
c = d.get("chain")
if c is not None:
    def pc(v): return "-" if v is None else f"{v:.0%}"
    def yn(v): return "✅" if v is True else ("❌" if v is False else "⏳")
    print("\n**Call chain (after the conversation)**\n\n| Link | Measured | Result |\n|---|---|---|")
    print(f"| 2 dual-track recording (L secretary, R customer) | {c.get('recording_seconds', 0):.1f} s vs expected {c.get('expected_seconds', 0):.1f} s | {yn(c.get('recording_ok'))} |")
    print(f"| 3 upload to hub with SHA-256 | `{c.get('upload', '-')}` · size on hub matches: {c.get('recording_on_hub')} | {yn(c.get('upload_ok'))} |")
    st = c.get("transcript_status") or "none"
    print(f"| 4 transcript (Avanegar, split channels) | status `{st}`, turns {c.get('turns', 0)} | {yn(True if c.get('turns') else None)} |")
    if "left_secretary_likeness" in c:
        print(f"| 5 speaker per channel | left→secretary {pc(c.get('left_secretary_likeness'))}, right→customer {pc(c.get('right_customer_likeness'))}, swapped: {c.get('labels_swapped')} | {yn(not c.get('labels_swapped') and c.get('left_secretary_likeness', 0) >= 0.6 and c.get('right_customer_likeness', 0) >= 0.6)} |")
    if "summary_source" in c:
        print(f"| 6 summary | source `{c.get('summary_source')}`, facts found {pc(c.get('summary_facts_found'))} {c.get('summary_facts')} | {yn(c.get('summary_facts_found', 0) >= 0.5)} |")
        print(f"\nSummary overview: {c.get('summary_overview') or '-'}")
    print(f"| 7 talk time on hub | {c.get('talk_seconds_on_hub', '-')} s | {yn(c.get('talk_seconds_on_hub', 0) > 0)} |")
    if "avn_model" in c or "avn_audio_seconds" in c:
        print(f"| 8 usage reported by the speech API | engine `{c.get('avn_model', '-')}` {c.get('avn_model_version', '')}, audio {c.get('avn_audio_seconds', '-')} s, billed {c.get('avn_billed_seconds', '-')} s, cost {c.get('avn_cost_credits', '-')} toman{' (test key: fixed sample text, likeness not meaningful)' if c.get('avn_sandbox') else ''} | {yn(c.get('usage_ok'))} |")
    if c.get("avn_failure_code"): print(f"\nspeech API failure: `{c['avn_failure_code']}`")
    if c.get("error"): print(f"\nchain error: `{c['error']}`")
    if c.get("recording_ok") is not True or c.get("upload_ok") is not True:
        ok = False   # links 2-3 are ours and must pass; 4-6 depend on the Avanegar key and are reported
print()
sys.exit(0 if ok else 1)
PY
  fi
  if [ "$FLAVOR" = full ]; then
    # Regression scenarios (Siax 10 Dec 2026: caught by tests, not by real calls). A56 call 10 Dec 10:18:
    # speech-to-text starved after a silent start (408), and the secretary kept talking after hang-up.
    for SC in silent_start hangup_mid; do
      adb shell "am broadcast -n $PKG/com.baba.callvault.debug.SecretaryE2eReceiver -a com.baba.callvault.debug.SECRETARY_E2E --es url '$HUB_URL' --es key '$DEVICE_KEY' --es lines 'قیمت گل رز شاخه‌ای چنده؟' --es voice 1 --es scenario $SC" > /dev/null
      R=""
      for i in $(seq 1 120); do sleep 2; R=$(adb shell run-as "$PKG" cat files/secretary-e2e.json 2>/dev/null | tr -d '\r'); [ -n "$R" ] && break; done
      echo "$R" > "$OUT/scenario-$SC.json"
      python3 - "$OUT/scenario-$SC.json" "$SC" >> "$SUMMARY" <<'PY' || FAILS=$((FAILS+1))
import json, sys
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    print(f"\n❌ scenario `{sys.argv[2]}`: no result within 4 minutes"); sys.exit(1)
ok = d.get("ok") is True
heard = "; ".join(c.get("heard", "") for c in d.get("customer_recognition", [])) or "-"
print(f"\n{'✅' if ok else '❌'} scenario `{sys.argv[2]}` · heard: {heard} · stt error: {d.get('stt_error', '-')}"
      f" · said after hang-up: {d.get('said_after_hangup', '-')} · end: {d.get('phase', '-')} / {d.get('outcome', '-')}"
      + (f" · error: `{d['error']}`" if d.get("error") else ""))
sys.exit(0 if ok else 1)
PY
    done
  fi
  adb uninstall "$PKG" > /dev/null 2>&1   # free the emulator's storage for the next edition
  echo "::endgroup::"
done

kill $LOGCAT 2>/dev/null
grep -n "SecretaryE2E" "$OUT/logcat.txt" > "$OUT/secretary-log.txt" || true
echo "::group::secretary log"; grep -E "SecretaryE2E|Soniox|secretary" "$OUT/logcat.txt" | grep -v RESULT | tail -60; echo "::endgroup::"
grep -n -A30 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -B2 -A30 "Process: ir.hamdabir.app" > "$OUT/crashes.txt" || true
if [ -s "$OUT/crashes.txt" ]; then echo "❌ crash in logcat (crashes.txt)" >> "$SUMMARY"; FAILS=$((FAILS+1)); fi
echo "" >> "$SUMMARY"; echo "**Result: $([ $FAILS = 0 ] && echo 'all passed' || echo "$FAILS failed")**" >> "$SUMMARY"
cat "$SUMMARY"
[ "$FAILS" = 0 ] && touch "$OUT/PASSED"
exit 0
