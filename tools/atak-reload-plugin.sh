#!/usr/bin/env bash
# Reinstall-reload cycle for the plugin on a dev-host ATAK, driven over adb.
#
# ATAK clears a plugin's "loaded" flag on every reinstall, so each new APK needs
# the same six-step dance through the UI. Doing it with fixed screen coordinates
# drifts the moment a tool grid scrolls differently, and a stray tap lands in
# Settings -- so every tap here is resolved from the view hierarchy by TEXT.
#
#   atak-reload-plugin.sh <adb-serial> [apk]
#
# With an apk it installs first. Without, it just reloads what is installed.

set -u
SERIAL="${1:?usage: $0 <adb-serial> [apk]}"
APK="${2-}"
PKG=com.atakmap.app.civ
A=(adb -s "$SERIAL")

ui() {  # ui <text> -> "x y" centre of the element, empty if absent
    "${A[@]}" shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
    "${A[@]}" shell cat /sdcard/u.xml 2>/dev/null | tr '<' '\n<' \
        | grep -oE "text=\"$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" \
        | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 \
        | tr -dc '0-9,][' | awk -F'[][,]+' '{print int(($2+$4)/2), int(($3+$5)/2)}'
}

ui_id() {  # ui_id <resource-id-suffix> -> "x y" centre
    "${A[@]}" shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
    "${A[@]}" shell cat /sdcard/u.xml 2>/dev/null | tr '<' '\n<' \
        | grep -oE "resource-id=\"[^\"]*$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" \
        | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 \
        | tr -dc '0-9,][' | awk -F'[][,]+' '{print int(($2+$4)/2), int(($3+$5)/2)}'
}

open_drawer() {  # the hamburger moves with orientation; resolve it by id
    local xy; xy=$(ui_id "tak_nav_menu_button")
    if [ -z "$xy" ]; then echo "  ! no tak_nav_menu_button — is ATAK on the map?"; return 1; fi
    echo "  tap drawer at $xy"
    "${A[@]}" shell input tap $xy
    sleep 3
}

tap_text() {  # tap_text <text> <what-it-is> ; returns 1 if not found
    local xy; xy=$(ui "$1")
    if [ -z "$xy" ]; then echo "  ! could not find: $2"; return 1; fi
    echo "  tap $2 at $xy"
    "${A[@]}" shell input tap $xy
    sleep "${3:-3}"
}

scroll_to_text() {  # scroll the tool drawer until <text> appears
    # Derive the swipe from the live screen rather than hardcoding landscape
    # coordinates: in portrait the old x of 1350 is off-screen entirely, and every
    # tap after it misses in a way that reads as "the tile is not there".
    local wh w h sx y1 y2
    wh=$("${A[@]}" shell wm size 2>/dev/null | grep -oE '[0-9]+x[0-9]+' | tail -1)
    w=${wh%x*}; h=${wh#*x}
    if [ "$(rotation)" != "0" ]; then local t=$w; w=$h; h=$t; fi
    sx=$((w * 80 / 100)); y1=$((h * 65 / 100)); y2=$((h * 30 / 100))
    for _ in $(seq 1 8); do
        [ -n "$(ui "$1")" ] && return 0
        "${A[@]}" shell input swipe $sx $y1 $sx $y2 400 >/dev/null 2>&1
        sleep 1
    done
    [ -n "$(ui "$1")" ]
}

rotation() {
    "${A[@]}" shell dumpsys window 2>/dev/null \
        | grep -oE 'mRotation=ROTATION_[0-9]+' | head -1 | grep -oE '[0-9]+$'
}

if [ -n "$APK" ]; then
    echo "installing $(basename "$APK")"
    "${A[@]}" install -r "$APK" 2>&1 | tail -1
fi

echo "restarting ATAK"
"${A[@]}" shell svc power stayon true >/dev/null 2>&1
"${A[@]}" shell am force-stop "$PKG"
sleep 3
"${A[@]}" shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 45
"${A[@]}" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1

echo "opening the tool drawer"
open_drawer || exit 1

echo "loading the plugin"
scroll_to_text "Plugins" || { echo "  ! no Plugins tile"; exit 1; }
tap_text "Plugins" "Plugins" 6 || exit 1
tap_text "Not Loaded" "the load checkbox" 6 || echo "  (already loaded?)"
tap_text "Load" "Load" 12 || echo "  (no confirm dialog)"

echo "back to the map"
"${A[@]}" shell input keyevent KEYCODE_BACK; sleep 4
open_drawer || exit 1

echo "opening the plugin pane"
scroll_to_text "MeshCore TAK" || { echo "  ! plugin tile absent — it did not load"; exit 1; }
tap_text "MeshCore TAK" "MeshCore TAK" 6 || exit 1

echo "done"
