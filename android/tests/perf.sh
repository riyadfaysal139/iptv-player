#!/usr/bin/env bash
# Tab-switch latency gate: every tab's first visible content must render < 50 ms.
# Reads the app's own PERF timestamps (from selectTab() to first frame).
# Usage: ./tests/perf.sh [serial]
set -uo pipefail

ADB="${ADB:-adb}"
SERIAL="${1:-10.66.66.5:15555}"
PKG="com.minipc.iptv"
BUDGET_MS="${BUDGET_MS:-50}"
SWITCHES="${SWITCHES:-20}"
WARM_S="${WARM_S:-22}"

"$ADB" -s "$SERIAL" shell am force-stop "$PKG" >/dev/null 2>&1
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
echo "warming panes for ${WARM_S}s…"
sleep "$WARM_S"
"$ADB" -s "$SERIAL" logcat -c >/dev/null 2>&1

echo "switching tabs ${SWITCHES} times…"
# sweep Home -> TV -> Movies -> Series and back, so every tab is measured
for _ in $(seq 1 "$SWITCHES"); do
  for _ in 1 2 3; do
    "$ADB" -s "$SERIAL" shell input keyevent 22 >/dev/null 2>&1; sleep 1.4
  done
  for _ in 1 2 3; do
    "$ADB" -s "$SERIAL" shell input keyevent 21 >/dev/null 2>&1; sleep 1.4
  done
done

OUT="$("$ADB" -s "$SERIAL" logcat -d 2>/dev/null | grep -o 'tab=[a-z]* ms=[0-9]*' | tail -n 60)"
echo "$OUT"

STATS="$(printf '%s\n' "$OUT" | sed -n 's/.*ms=\([0-9]*\)/\1/p' | python3 -c '
import sys, statistics
v=[int(x) for x in sys.stdin if x.strip()]
if not v:
    print("COUNT=0 P50=999 P90=999 MAX=999"); raise SystemExit
v.sort()
def pct(p):
    import math
    k=(len(v)-1)*p
    f=math.floor(k); c=math.ceil(k)
    return v[f] if f==c else round(v[f]+(v[c]-v[f])*(k-f))
print(f"COUNT={len(v)} P50={pct(0.5)} P90={pct(0.9)} MAX={max(v)}")
')"

echo "$STATS"
eval "$STATS"

if [[ "$COUNT" -lt 10 ]]; then
  echo "FAIL: only $COUNT samples"
  exit 1
fi
if [[ "$P90" -lt "$BUDGET_MS" && "$MAX" -lt "$BUDGET_MS" ]]; then
  echo "PASS: p50=${P50}ms p90=${P90}ms max=${MAX}ms (budget ${BUDGET_MS}ms)"
  exit 0
fi
echo "FAIL: p90=${P90}ms max=${MAX}ms exceeds ${BUDGET_MS}ms"
exit 1
