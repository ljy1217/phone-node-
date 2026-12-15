#!/bin/bash
# Runs on the GitHub emulator only.
mkdir -p /tmp/device; P=org.publicphoneverifier.android
adb logcat -c
(cd android && ./gradlew --no-daemon --console=plain -Pbench connectedBenchAndroidTest); R=$?
adb logcat -d -s POND:I | grep -o 'SHOT DEVICE.*'
(cd android && ./gradlew --no-daemon --console=plain -q -Pbench installBench)
adb shell svc wifi enable; for i in $(seq 1 30); do adb shell dumpsys connectivity | grep -q "WIFI.*CONNECTED" && break; sleep 2; done
adb logcat -c
adb shell am start -W -n $P/.StatusActivity
sleep 60
adb shell dumpsys battery | grep -E 'AC powered|level' 
adb exec-out screencap -p > /tmp/device/home.png
adb logcat -d -s POND:I | grep -o 'SHOT RUN.*'
adb logcat -d -b crash > /tmp/device/crash.txt
echo "SHOT CRASH LINES $(grep -c FATAL /tmp/device/crash.txt)"
adb shell pidof $P > /dev/null && echo "SHOT APP ALIVE" || { echo "SHOT APP DEAD"; R=1; }
exit $R
