#!/bin/bash
# Runs inside the emulator step: install, push the models, run every device test, pull what they made.
mkdir -p out
adb shell mkdir -p /data/local/tmp/models
adb push models/. /data/local/tmp/models/ > /dev/null
adb shell chmod -R a+rX /data/local/tmp/models
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
adb shell am instrument -w -r com.oscarvelz.candor.test/androidx.test.runner.AndroidJUnitRunner | tee out/instrument.txt | grep -E "INSTRUMENTATION_STATUS: test=|STATUS_CODE: -|OK \(|Tests run|Error|Exception" || true
adb pull /sdcard/Android/data/com.oscarvelz.candor/files/shots out/ || true
adb logcat -d -v time | grep -E "CANDOR|AndroidRuntime|FATAL|OutOfMemory|lowmemory" > out/logcat.txt || true
grep -qE "^OK \(" out/instrument.txt
