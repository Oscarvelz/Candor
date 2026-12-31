#!/bin/bash
# Runs inside the emulator step: install, push the models, run every device test, pull what they made.
mkdir -p out
adb shell mkdir -p /data/local/tmp/models
adb push models/. /data/local/tmp/models/ > /dev/null
adb shell chmod -R a+rX /data/local/tmp/models
# The version people have today goes in first, so the new one has to install over it.
if [ -f old.apk ]; then adb install old.apk > out/update.txt 2>&1; adb shell dumpsys package com.oscarvelz.candor | grep -E "firstInstallTime|versionName" >> out/update.txt; fi
adb install -r -g app/build/outputs/apk/debug/app-debug.apk | tee -a out/update.txt
adb shell dumpsys package com.oscarvelz.candor | grep -E "firstInstallTime|lastUpdateTime|versionName" >> out/update.txt
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# The emulator's own launcher sometimes stops answering; its dialog would cover the app and catch the touches.
adb shell settings put global hide_error_dialogs 1
adb shell pm disable-user --user 0 com.google.android.apps.nexuslauncher || true
adb shell am force-stop com.google.android.apps.nexuslauncher || true
adb logcat -c
adb shell am instrument -w -r com.oscarvelz.candor.test/androidx.test.runner.AndroidJUnitRunner | tee out/instrument.txt | grep -E "INSTRUMENTATION_STATUS: test=|STATUS_CODE: -|OK \(|Tests run|Error|Exception" || true
adb pull /sdcard/Android/data/com.oscarvelz.candor/files/shots out/ || true
adb logcat -d -v time | grep -E "CANDOR|AndroidRuntime|FATAL|OutOfMemory|lowmemory" > out/logcat.txt || true
grep -qE "^OK \(" out/instrument.txt
