#!/bin/sh
# Install the debug plugin APK on every attached device and accept ATAK's
# "Load plugin" prompt, which appears after each install while ATAK is running.
set -e
cd "$(dirname "$0")/.."
APK=$(ls -t app/build/outputs/apk/civ/debug/*.apk | head -1)
tap_ok() {
    for _ in 1 2 3 4 5 6 7 8 9 10; do
        adb -s "$1" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
        XML=$(adb -s "$1" shell cat /sdcard/ui.xml 2>/dev/null || true)
        case "$XML" in
            *"Load plugin"*)
                XY=$(printf '%s' "$XML" | python3 -c '
import re, sys
m = re.search(r"text=\"OK\"[^>]*?bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", sys.stdin.read())
if m:
    a, b, c, d = map(int, m.groups()); print((a + c) // 2, (b + d) // 2)')
                [ -n "$XY" ] && adb -s "$1" shell input tap $XY && echo "$1: accepted load prompt" && return 0
                ;;
        esac
        sleep 2
    done
    echo "$1: no load prompt seen (ATAK not running?)"
}
for D in $(adb devices | awk 'NR>1 && $2=="device"{print $1}'); do
    adb -s "$D" install -r "$APK" | tail -1
    tap_ok "$D"
done
