#!/usr/bin/env bash
# Emulator smoke test for the Hamdabir/CallVault fork. Run by .github/workflows/emulator-smoke.yml
# inside android-emulator-runner, with one emulator attached. Writes everything to emulator-report/.
set -u
PKG=com.baba.callvault
OUT=emulator-report
mkdir -p "$OUT"
APK=$(ls app/build/outputs/apk/full/debug/*.apk | head -1)
SUMMARY="$OUT/summary.md"
FAILS=0
n=0

step() { echo "::group::$1"; echo "$(date -u +%T) $1" >> "$OUT/steps.txt"; }
endstep() { echo "::endgroup::"; }
shot() { n=$((n+1)); adb exec-out screencap -p > "$OUT/$(printf '%02d' $n)-$1.png" 2>/dev/null || true; }
check() {  # check "<name>" <0|1>
  if [ "$2" = 0 ]; then echo "| $1 | ✅ |" >> "$SUMMARY"; else echo "| $1 | ❌ |" >> "$SUMMARY"; FAILS=$((FAILS+1)); fi
}
alive() { adb shell pidof "$PKG" >/dev/null 2>&1; }

echo "# Emulator smoke test" > "$SUMMARY"
echo "" >> "$SUMMARY"
echo "APK: \`$(basename "$APK")\` · Android $(adb shell getprop ro.build.version.release | tr -d '\r') (API $(adb shell getprop ro.build.version.sdk | tr -d '\r'))" >> "$SUMMARY"
echo "" >> "$SUMMARY"
echo "| Check | Result |" >> "$SUMMARY"
echo "|---|---|" >> "$SUMMARY"

adb logcat -c
adb logcat -v threadtime > "$OUT/logcat.txt" 2>&1 &
LOGCAT=$!
adb shell screenrecord --bit-rate 2000000 --time-limit 175 /sdcard/run.mp4 &
REC=$!

step "Install"
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1; check "Install the APK" $?
endstep

step "Launch"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1
sleep 10; shot launch
alive; check "App is running after launch" $?
endstep

step "Runtime permissions"
for p in READ_PHONE_STATE READ_CALL_LOG READ_CONTACTS POST_NOTIFICATIONS SEND_SMS RECEIVE_SMS; do
  adb shell pm grant "$PKG" "android.permission.$p" >> "$OUT/permissions.txt" 2>&1 || true
done
adb shell dumpsys package "$PKG" | grep -E "versionCode|versionName|granted=true" > "$OUT/package.txt" 2>&1
grep -q "android.permission.SEND_SMS: granted=true" "$OUT/package.txt"; check "SMS permissions declared and grantable" $?
endstep

step "Incoming call (fake GSM)"
adb emu gsm call 09121234567 > /dev/null; sleep 6; shot ringing
adb emu gsm accept 09121234567 > /dev/null; sleep 10; shot in-call
adb emu gsm cancel 09121234567 > /dev/null; sleep 6; shot after-call
alive; check "App survives an incoming call" $?
adb shell content query --uri content://call_log/calls --projection number:type:duration > "$OUT/call-log.txt" 2>&1
grep -q 9121234567 "$OUT/call-log.txt"; check "Call reached the call log (what the hub sync reads)" $?
endstep

step "Incoming bank SMS (fake)"
adb emu sms send 3000123 "Variz 1250000 Rial - Bank test" > /dev/null; sleep 6; shot sms
alive; check "App survives an incoming SMS" $?
endstep

step "Reopen app"
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1
sleep 6; shot reopen
alive; check "App is running at the end" $?
endstep

kill $REC 2>/dev/null; sleep 3
adb pull /sdcard/run.mp4 "$OUT/screen.mp4" > /dev/null 2>&1 || true
kill $LOGCAT 2>/dev/null
adb shell dumpsys jobscheduler 2>/dev/null | grep -i -A2 "$PKG" > "$OUT/scheduled-jobs.txt" || true

# Crashes and freezes of our process anywhere in the run.
grep -n -A30 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -B2 -A30 "Process: $PKG" > "$OUT/crashes.txt" || true
grep -n "ANR in $PKG" "$OUT/logcat.txt" > "$OUT/anr.txt" || true
[ ! -s "$OUT/crashes.txt" ]; check "No crash (FATAL EXCEPTION) in logcat" $?
[ ! -s "$OUT/anr.txt" ]; check "No freeze (ANR) in logcat" $?
grep -E "CV:(SmsGateway|HubCallLog|HubUpload|RemoteConfig)" "$OUT/logcat.txt" > "$OUT/app-log.txt" || true

echo "" >> "$SUMMARY"
echo "Failed checks: $FAILS. Screenshots, screen video, full logcat and crash traces are in the emulator-report artifact." >> "$SUMMARY"
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && cat "$SUMMARY" >> "$GITHUB_STEP_SUMMARY"
cat "$SUMMARY"
[ "$FAILS" = 0 ]
