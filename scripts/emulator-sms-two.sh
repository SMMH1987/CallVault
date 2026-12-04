#!/usr/bin/env bash
# SMS between two Android emulators, with a fake hub (scripts/fake-sms-hub.py). Test numbers only.
#   1. Phone A (emulator-5554, the app) leases a message from the hub and sends it with its SIM to
#      phone B (emulator-5556; an emulator is reached by its console port "5556" as the number): a real SMS over the emulators' radio link.
#   2. B's inbox must show it; the hub must get A's delivery status.
#   3. Incoming to A (emulator console "sms send"): a customer's mobile on the work SIM (slot 0) must
#      reach the hub with sim_slot 0; a private number and an operator name must NOT leave A.
# Writes emulator-report/summary.md. Exit 1 on failure.
set -u
OUT=emulator-report; mkdir -p "$OUT"; S="$OUT/summary.md"; FAILS=0
A=emulator-5554; B=emulator-5556; PKG=com.baba.callvault
ok() { echo "✅ $1" >> "$S"; }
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

# 1-2. A -> B
for i in $(seq 1 60); do
  st=$(state); echo "$st" | grep -q '"e2e-1"' && break; sleep 3
done
echo "$st" > "$OUT/hub-state-1.json"
echo "$st" | grep -q '"status": "queued"\|"status": "sent"\|"status": "delivered"' && ok "A handed the hub's message to its SIM (status reported to the hub)" || bad "no status from A: $st"
# B's proof of receipt: the SMS provider (if the shell may read it) or the radio log of a new SMS
GOT=""; RADIO=""
for i in $(seq 1 30); do
  GOT=$(adb -s $B shell content query --uri content://sms/inbox --projection address:body 2>&1 | tr -d '\r' | grep "two-emulator test 1")
  RADIO=$(adb -s $B logcat -d -b radio 2>/dev/null | grep -iE "NEW_SMS|UNSOL_RESPONSE_NEW_SMS|processMessagePart|SMS received" | tail -3)
  [ -n "$GOT$RADIO" ] && break; sleep 3
done
if [ -n "$GOT" ]; then ok "B received the SMS from A (inbox): \`$GOT\`"
elif [ -n "$RADIO" ]; then ok "B's radio received an SMS from A: \`$(echo "$RADIO" | tail -1 | cut -c1-160)\`"
else
  bad "B shows no SMS from A"
  echo "<details><summary>diagnostics</summary>" >> "$S"; echo '```' >> "$S"
  echo "hub state: $st" >> "$S"
  adb -s $B shell content query --uri content://sms/inbox --projection address:body 2>&1 | head -5 >> "$S"
  adb -s $A logcat -d 2>/dev/null | grep -iE "SmsGateway|SmsResult|sms" | tail -15 >> "$S"
  adb -s $A logcat -d -b radio 2>/dev/null | grep -iE "SEND_SMS|sendSms|SMS" | tail -8 >> "$S"
  echo '```' >> "$S"; echo "</details>" >> "$S"
fi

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
kill $HUB $LA 2>/dev/null; adb -s $B emu kill > /dev/null 2>&1
echo "" >> "$S"; echo "Failures: $FAILS" >> "$S"; cat "$S"; cat "$S" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
[ $FAILS -eq 0 ]
