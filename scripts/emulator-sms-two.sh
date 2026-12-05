#!/usr/bin/env bash
# SMS between two Android emulators, with a fake hub (scripts/fake-sms-hub.py). Test numbers only.
#   1. Phone A (emulator-5554, the app) leases a message from the hub and sends it with its SIM to
#      phone B (emulator-5556; an emulator is reached by its console port "5556" as the number): a real SMS over the emulators' radio link.
#   2. B's inbox must show it; the hub must get A's delivery status. A control SMS from B's own
#      console first proves B's inbox works, so a miss points at the radio link between A and B.
#   3. Incoming to A (emulator console "sms send"): a customer's mobile on the work SIM (slot 0) must
#      reach the hub with sim_slot 0; a private number and an operator name must NOT leave A.
# Writes emulator-report/summary.md. Exit 1 on failure.
set -u
OUT=emulator-report; mkdir -p "$OUT"; S="$OUT/summary.md"; FAILS=0
A=emulator-5554; B=emulator-5556; PKG=com.baba.callvault
ok() { echo "✅ $1" >> "$S"; }
skip() { echo "⏭️ SKIP $1" >> "$S"; }
bad() { echo "❌ $1" >> "$S"; FAILS=$((FAILS+1)); }
state() { curl -fsS http://127.0.0.1:8765/_state; }
echo "# SMS between two emulators" > "$S"; echo "" >> "$S"

python3 scripts/fake-sms-hub.py 8765 5556 & HUB=$!
adb -s $A logcat -c; adb -s $A logcat -v threadtime > "$OUT/logcat-A.txt" 2>&1 & LA=$!

# second emulator on port 5556 (the same AVD; both run with -read-only)
"$ANDROID_HOME/emulator/emulator" -avd test -port 5556 -read-only -no-window -gpu swiftshader_indirect -noaudio \
  -no-boot-anim -no-snapshot -camera-back none > "$OUT/emulator-B.txt" 2>&1 &
adb -s $B wait-for-device
for i in $(seq 1 120); do [ "$(adb -s $B shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 3; done
[ "$(adb -s $B shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && ok "phone B booted" || bad "phone B did not boot"

APK=$(ls app/build/outputs/apk/full/debug/*.apk | head -1)
adb -s $A install -r -g "$APK" > "$OUT/install.txt" 2>&1 && ok "app installed on A" || bad "install failed: $(tail -1 "$OUT/install.txt")"
adb -s $A shell monkey -p $PKG -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 6
R=$(adb -s $A shell "am broadcast -n $PKG/com.baba.callvault.debug.SmsE2eReceiver -a com.baba.callvault.debug.SMS_E2E --es url http://10.0.2.2:8765 --es key hdv_e2e_test" | tr -d '\r')
echo "broadcast: \`$(echo "$R" | tail -1)\`" >> "$S"

# 0. control: B's own inbox pipeline, fed from B's emulator console (no radio link involved)
adb -s $B logcat -c; adb -s $B logcat -b all -v threadtime > "$OUT/logcat-B.txt" 2>&1 & LB=$!
adb -s $B emu sms send 5554 "console control to B" > /dev/null
CTL=""
for i in $(seq 1 20); do
  CTL=$(adb -s $B shell content query --uri content://sms/inbox --projection address:body 2>&1 | tr -d '\r' | grep "console control")
  [ -n "$CTL" ] && break; sleep 3
done
[ -n "$CTL" ] && ok "control: B's inbox stores a console SMS (\`$CTL\`)" || bad "control: B's inbox did not store even a console SMS"

# 1-2. A -> B, two addressing forms: e2e-1 to "5556" (console port), e2e-2 to "15555215556"
# Android 12+ images use the "modem simulator" radio, which does not route an SMS to another emulator
# instance (checked 5 Dec 2026: API 30 delivers, API 34 never does and even fakes a "delivered"
# report). So the A->B delivery check runs on API 30; on newer images it is SKIP, not a pass.
SDK=$(adb -s $A shell getprop ro.build.version.sdk | tr -d '\r')
for i in $(seq 1 80); do
  st=$(state); echo "$st" | grep -q '"e2e-2"' && break; sleep 3
done
echo "$st" > "$OUT/hub-state-1.json"
for n in 1 2; do
  echo "$st" | grep -q "\"e2e-$n\"" && ok "A handed message $n to its SIM (status reported to the hub)" || bad "no status for message $n from A"
done
sleep 15
INBOX=$(adb -s $B shell content query --uri content://sms/inbox --projection address:body 2>&1 | tr -d '\r')
for n in 1 2; do
  if echo "$INBOX" | grep -q "two-emulator test $n"; then ok "B received message $n: \`$(echo "$INBOX" | grep "test $n" | head -1)\`"
  elif [ "${SDK:-0}" -ge 31 ]; then skip "B delivery of message $n: API $SDK modem simulator does not route between emulators (covered by the API 30 job)"
  else bad "B shows no message $n from A"; fi
done

# deep diagnostics, always (also to the job log, because the report artifact may be unreachable)
{
  echo "<details><summary>diagnostics</summary>"; echo '```'
  echo "== hub state"; echo "$st"
  echo "== adb devices"; adb devices
  echo "== B inbox (all rows)"; echo "$INBOX"
  echo "== B all SMS boxes"; adb -s $B shell content query --uri content://sms --projection type:address:body 2>&1 | head -10
  echo "== A radio: send path"; adb -s $A logcat -d -b radio 2>/dev/null | grep -iE "SEND_SMS|sendSms|SMS_ACKNOWLEDGE|STATUS_REPORT|NEW_SMS" | tail -20
  echo "== A own inbox (loopback check)"; adb -s $A shell content query --uri content://sms/inbox --projection address:body 2>&1 | head -5
  echo "== A main: app SMS lines"; adb -s $A logcat -d 2>/dev/null | grep -iE "SmsGateway|SmsResult|HubWorkers" | head -20
  echo "== B radio+main: SMS lines"; grep -iE "NEW_SMS|InboundSms|SmsDispatch|processMessage|sms" "$OUT/logcat-B.txt" | grep -v PrefCtrl | head -40
  echo "== emulator B stdout (tail)"; tail -25 "$OUT/emulator-B.txt"
  echo "== modem/telephony props"; for d in $A $B; do echo "$d: $(adb -s $d shell getprop gsm.sim.operator.numeric | tr -d '\r') line1=$(adb -s $d shell service call iphonesubinfo 15 2>/dev/null | tr -d '\r' | head -3 | tr '\n' ' ')"; done
  echo '```'; echo "</details>"
} >> "$S"

# 3. incoming to A from a customer, a private number and an operator
adb -s $A emu sms send 09121111111 "salam rose darid" > /dev/null
adb -s $A emu sms send 09129998888 "private family text" > /dev/null
adb -s $A emu sms send 7777 "operator ad" > /dev/null
for i in $(seq 1 40); do st=$(state); echo "$st" | grep -q "salam rose" && break; sleep 3; done
sleep 10; st=$(state); echo "$st" > "$OUT/hub-state-2.json"
echo "$st" | grep -q "salam rose" && ok "customer SMS on the work SIM reached the hub" || bad "customer SMS did not reach the hub"
echo "$st" | python3 -c 'import json,sys; m=[x for x in json.load(sys.stdin)["inbound"] if "salam" in x["body"]]; sys.exit(0 if m and m[0].get("sim_slot")==0 else 1)' \
  && ok "it carried sim_slot 0" || bad "sim_slot missing or wrong"
echo "$st" | grep -q "private family" && bad "a PRIVATE number's SMS left the phone" || ok "private number's SMS stayed on the phone"
echo "$st" | grep -q "operator ad" && bad "an operator SMS left the phone" || ok "operator SMS stayed on the phone"

adb -s $A exec-out screencap -p > "$OUT/A.png" 2>/dev/null; adb -s $B exec-out screencap -p > "$OUT/B.png" 2>/dev/null
kill $HUB $LA $LB 2>/dev/null; adb -s $B emu kill > /dev/null 2>&1
echo "" >> "$S"; echo "Failures: $FAILS" >> "$S"; cat "$S"; cat "$S" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
[ $FAILS -eq 0 ]
