#!/usr/bin/env bash
# On-device smoke tests for IPTV Player, mirroring the desktop project's tests.
# Usage: ./tests/smoke.sh [serial]
set -uo pipefail

ADB="${ADB:-adb}"
SERIAL="${1:-10.66.66.5:15555}"
PKG="com.minipc.iptv"
PASS=0
FAIL=0

say()  { printf '%s\n' "$*"; }
ok()   { PASS=$((PASS+1)); printf '  PASS  %s\n' "$*"; }
bad()  { FAIL=$((FAIL+1)); printf '  FAIL  %s\n' "$*"; }

dump_ui() {
  "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  "$ADB" -s "$SERIAL" shell cat /sdcard/ui.xml 2>/dev/null
}

wait_for_text() {
  local pat="$1" secs="${2:-20}" waited=0
  while [ "$waited" -lt "$secs" ]; do
    if dump_ui | grep -qi -- "$pat"; then return 0; fi
    sleep 2; waited=$((waited+2))
  done
  return 1
}

top_activity() {
  "$ADB" -s "$SERIAL" shell dumpsys activity activities 2>/dev/null \
    | grep -m1 mResumedActivity | sed 's/.*u0 //;s/ .*//'
}

expect_activity() {
  local want="$1" label="$2"
  local got; got="$(top_activity)"
  if [[ "$got" == "$want" ]]; then ok "$label ($got)"; else bad "$label: wanted $want, got $got"; fi
}

say "== IPTV Player smoke tests ($SERIAL) =="

# 1. app installed
if "$ADB" -s "$SERIAL" shell pm list packages 2>/dev/null | grep -q "$PKG"; then
  ok "app installed"
else
  bad "app not installed"; exit 1
fi

# 2. launches to home
"$ADB" -s "$SERIAL" shell am force-stop "$PKG" >/dev/null 2>&1
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 8
expect_activity "$PKG/.MainActivity" "home launches"

# 3. home renders rails (catalog loaded)
if wait_for_text "rails" 25; then ok "home rails rendered"; else bad "home rails missing"; fi

# 4. search screen opens (icon sits left of the tabs)
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.SearchActivity" --es kind all >/dev/null 2>&1
sleep 3
expect_activity "$PKG/.SearchActivity" "search opens"

# 5. search shows per-tab scope
if wait_for_text "Search Category" 30; then ok "search sidebar present"; else bad "search sidebar missing"; fi

# 6. typing filters results
"$ADB" -s "$SERIAL" shell input text "avatar" >/dev/null 2>&1

if wait_for_text "matches" 25; then ok "typing produces matches"; else bad "no matches shown for query"; fi

# 7. back returns to home (either the IPTV home or the TV launcher — the
# second back legitimately exits the app to the TV home screen)
"$ADB" -s "$SERIAL" shell input keyevent 4 >/dev/null 2>&1; sleep 1
"$ADB" -s "$SERIAL" shell input keyevent 4 >/dev/null 2>&1; sleep 3
ACTIVITY="$("$ADB" -s "$SERIAL" shell dumpsys activity activities 2>/dev/null \
  | sed -n 's/.*mResumedActivity.* \([^ ]*\/[^ ]*\) .*/\1/p' | head -1)"
case "$ACTIVITY" in
  "$PKG/.MainActivity"|"$PKG/.LauncherActivity") ok "back returns home ($ACTIVITY)" ;;
  *) bad "back returns home: got ${ACTIVITY:-none}" ;;
esac

# 8. frame-jank budget while navigating
"$ADB" -s "$SERIAL" shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1
for _ in $(seq 1 14); do "$ADB" -s "$SERIAL" shell input keyevent 22 >/dev/null 2>&1; sleep 0.2; done
for _ in $(seq 1 8); do "$ADB" -s "$SERIAL" shell input keyevent 20 >/dev/null 2>&1; sleep 0.2; done
for _ in $(seq 1 8); do "$ADB" -s "$SERIAL" shell input keyevent 19 >/dev/null 2>&1; sleep 0.2; done
sleep 2
FRAMES="$("$ADB" -s "$SERIAL" shell dumpsys gfxinfo "$PKG" 2>/dev/null | sed -n 's/^Total frames rendered: //p' | head -1)"
JANK="$("$ADB" -s "$SERIAL" shell dumpsys gfxinfo "$PKG" 2>/dev/null | grep -m1 'Janky frames')"
PCT="$(printf '%s' "$JANK" | sed -n 's/.*(\([0-9.]*\)%).*/\1/p')"
if [[ -n "$FRAMES" && "$FRAMES" -lt 40 ]]; then
  bad "frame sample too small ($FRAMES frames)"
elif [[ -n "$PCT" ]] && awk "BEGIN{exit !($PCT < 25)}"; then
  ok "jank under budget ($JANK)"
else
  bad "jank over budget ($JANK)"
fi

say ""
say "== $PASS passed, $FAIL failed =="
[[ "$FAIL" -eq 0 ]]
