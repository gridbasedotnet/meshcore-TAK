#!/usr/bin/env bash
# Pair a freshly-reset MeshCore radio and immediately transmit, in one shot.
#
# Resetting a MeshCore radio does three things at once that fight each other:
# it clears the BLE bond, rotates the pairing PIN, and starts a SHORT advertising
# window that closes once the radio has been quiet for a while. Pairing by hand
# and then running a separate send reliably misses that window.
#
# So: cache the advert, pair with the supplied PIN through our own agent (the
# desktop's blueman applet must be stopped or it owns the agent slot and
# bluetoothctl cannot register one), then send without letting go.
#
#   ble_pair_and_send.sh <addr> <pin> [beacon args...]

set -u
ADDR="${1:?usage: $0 <addr> <pin> [beacon args...]}"
PIN="${2:?need the PIN shown after reset}"
shift 2

VENV="$HOME/.venvs/meshcore/bin/python"
HERE="$(dirname "$0")"

echo "1/3 waiting for the advert"
for i in $(seq 1 20); do
    if "$VENV" - "$ADDR" <<'PY'
import asyncio, sys
from bleak import BleakScanner
async def m():
    d = await BleakScanner.find_device_by_address(sys.argv[1], timeout=5.0)
    sys.exit(0 if d else 1)
asyncio.run(m())
PY
    then echo "    advertising"; break; fi
    [ "$i" = 20 ] && { echo "    never advertised — press RESET again"; exit 1; }
done

echo "2/3 pairing with $PIN"
bluetoothctl remove "$ADDR" >/dev/null 2>&1
( echo "agent KeyboardDisplay"; sleep 3; echo "default-agent"; sleep 2
  echo "pair $ADDR"; sleep 8; echo "$PIN"; sleep 10
  echo "trust $ADDR"; sleep 2; echo "quit" ) | bluetoothctl 2>&1 \
    | grep -iE "passkey|successful|failed" | tail -2

bluetoothctl info "$ADDR" 2>&1 | grep -E "Paired|Bonded" | sed 's/^/    /'

# A connected radio stops advertising, and the python side needs to find it, so
# hand the link back before reconnecting properly.
bluetoothctl disconnect "$ADDR" >/dev/null 2>&1
sleep 5

echo "3/3 transmitting"
exec "$VENV" "$HERE/mctak_beacon.py" --ble "$ADDR" "$@"
