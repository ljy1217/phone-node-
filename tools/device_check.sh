#!/bin/bash
# Runs on the GitHub emulator only.
mkdir -p /tmp/device; P=org.publicphoneverifier.android
adb logcat -c
(cd android && ./gradlew --no-daemon --console=plain -Pbench connectedBenchAndroidTest); R=$?
adb logcat -d -s POND:I | grep -o 'SHOT DEVICE.*'
(cd android && ./gradlew --no-daemon --console=plain -q -Pbench installBench)
adb logcat -c
adb shell am start -W -n $P/.StatusActivity
sleep 60
adb shell dumpsys battery | grep -E 'AC powered|level' 
adb exec-out screencap -p > /tmp/device/home.png
adb shell run-as $P true 2>/dev/null
adb logcat -d -s POND:I | grep -o 'SHOT RUN.*'
adb logcat -d -b crash > /tmp/device/crash.txt
echo "SHOT CRASH LINES $(grep -c FATAL /tmp/device/crash.txt)"
adb shell pidof $P > /dev/null && echo "SHOT APP ALIVE" || { echo "SHOT APP DEAD"; R=1; }
exit $R
