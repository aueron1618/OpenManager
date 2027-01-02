#!/usr/bin/env bash
# An APK of abi-variants.yml starts and works: folders, a ZIP, the editor, the terminal, settings.
#   bash tools/abi-variants-e2e.sh <apk> <abi>
# Screenshots and the log go to out/. It fails (exit 1) if any check does.
set -u
APK=$1; ABI=$2; PKG=com.y.om; J=me.zhanghai.android.files; MAIN=$PKG/$J.filelist.FileListActivity
mkdir -p out; FAILED=0
pass() { echo "PASS  $*"; }; fail() { echo "FAIL  $*"; FAILED=1; }
shot() { timeout 30 adb exec-out screencap -p > "out/$1.png"; }
texts() {
    timeout 60 adb shell "rm -f /data/local/tmp/ui.xml; for i in 1 2 3; do uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; [ -s /data/local/tmp/ui.xml ] && break; done; cat /data/local/tmp/ui.xml" 2>/dev/null |
        grep -oE ' (text|content-desc)="[^"]*"' | cut -d'"' -f2 | grep . | tr '\n' '|'
}
# has <what it says> <text> <name of the picture>
has() {
    local t
    for _ in 1 2 3 4 5 6; do t=$(texts); case "$t" in *"$2"*) pass "$1"; shot "$3"; return 0 ;; esac; sleep 3; done
    shot "$3"; fail "$1: «$2» is not in: $(echo "$t" | cut -c1-400)"; return 1
}
view() { adb shell am force-stop $PKG; sleep 1; timeout 90 adb shell am start -W -n $MAIN -a android.intent.action.VIEW --es $PKG.extra.PATH_URI "'file:///sdcard/om_abi$1'" >/dev/null 2>&1; sleep 6; }
adb root >/dev/null; adb wait-for-device; sleep 3; adb shell setenforce 0
echo "Android $(adb shell getprop ro.build.version.release | tr -d '\r') · $(adb shell getprop ro.product.cpu.abilist | tr -d '\r')"
adb shell settings put global hide_error_dialogs 1
adb install -r -g "$APK" > out/install.txt 2>&1 && pass "it is installed" || { cat out/install.txt; fail "it is not installed"; exit 1; }
GOT=$(adb shell dumpsys package $PKG | grep -m1 primaryCpuAbi | cut -d= -f2 | tr -d '\r ')
[ "$GOT" = "$ABI" ] && pass "it runs as $ABI" || fail "it runs as $GOT"
adb shell appops set $PKG MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1; adb shell appops set --uid $PKG MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
mkdir -p z && echo hola > z/dentro.txt && (cd z && zip -q ../a.zip dentro.txt); echo "texto de prueba" > nota.txt
adb shell mkdir -p /sdcard/om_abi; adb push a.zip /sdcard/om_abi/ >/dev/null; adb push nota.txt /sdcard/om_abi/ >/dev/null
adb logcat -c
timeout 120 adb shell am start -W -n $MAIN | grep -E "Status|TotalTime"; sleep 10; shot 1-start
adb shell pidof $PKG >/dev/null 2>&1 || adb shell ps | grep -q "$PKG" && pass "it is open" || fail "it is not open"
view ""; has "a folder is listed" nota.txt 2-folder
P=$(adb shell cat /data/local/tmp/ui.xml | grep -oE ' text="a.zip"[^>]*bounds="[^"]*"' | head -1 | grep -oE '\[[0-9]+,[0-9]+\]' | tr -d '[]' | tr '\n' ',' | awk -F, '{print int(($1+$3)/2), int(($2+$4)/2)}')
adb shell input tap $P; sleep 5; has "a ZIP is opened" dentro.txt 3-zip
adb shell am force-stop $PKG
adb shell am start -W -n $PKG/$J.viewer.text.TextEditorActivity -a android.intent.action.VIEW -d file:///sdcard/om_abi/nota.txt -t text/plain >/dev/null 2>&1; sleep 6; has "the editor opens a text" nota 4-editor
adb shell am force-stop $PKG
case "$ABI $(adb shell getprop ro.product.cpu.abi | tr -d '\r')" in armeabi-v7a\ x86*)
    # What runs ARM code there asks for the new process with CLONE_SETTLS and no address, and Linux
    # answers EFAULT: no terminal can be opened, in any app.
    echo "NOTE  the terminal needs a processor that is really ARM" ;;
*)
    adb shell am start -W -n $PKG/$J.terminal.TerminalActivity >/dev/null 2>&1; sleep 10; adb shell input text 'echo%som$((40+2))\>/sdcard/om_abi/t.txt'; adb shell input keyevent 66; sleep 4; shot 5-terminal
    [ "$(adb shell cat /sdcard/om_abi/t.txt | tr -d '\r\n')" = om42 ] && pass "the terminal runs commands" || fail "the terminal does not run commands"
esac
for a in settings.SettingsActivity appmanager.firewall.FirewallActivity appmanager.running.RunningAppsActivity; do
    adb shell am force-stop $PKG; adb shell am start -W -n $PKG/$J.$a > out/$a.txt 2>&1; sleep 7; shot "6-$a"
    grep -q "Status: ok" out/$a.txt && pass "$a opens" || fail "$a: $(tr '\n' ' ' < out/$a.txt | cut -c1-200)"
done
# The programs of the APK, on their own.
DIR=$(adb shell dumpsys package $PKG | grep -m1 nativeLibraryDir | cut -d= -f2 | tr -d '\r'); [ -n "$DIR" ] || DIR=$(adb shell dumpsys package $PKG | grep -m1 legacyNativeLibraryDir | cut -d= -f2 | tr -d '\r')/$ABI
adb shell "ls /data/app/*$PKG*/lib/*/ /data/app/*/*$PKG*/lib/*/" 2>/dev/null | tr -d '\r' | grep '\.so' | sort -u | tr '\n' ' '; echo
adb logcat -d > out/log.txt
# OpenManager shows its errors itself, and writes them here.
adb pull /sdcard/OM2/logs out/ >/dev/null 2>&1; adb shell "ls /sdcard/Android/data/$PKG/files/logs" 2>/dev/null
if ls out/logs/crash* >/dev/null 2>&1; then fail "an error of the app"; cat out/logs/crash* | head -80; fi
if grep -qE "Process: $PKG|UnsatisfiedLinkError|>>> $PKG" out/log.txt; then fail "a crash"; grep -E -A14 "FATAL EXCEPTION|UnsatisfiedLinkError|>>> $PKG" out/log.txt | head -60; else pass "no crashes"; fi
[ $FAILED = 0 ] && echo "ALL PASSED" || { echo "SOME FAILED"; exit 1; }
