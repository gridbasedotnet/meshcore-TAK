#!/usr/bin/env bash
# Wait for a MeshCore companion-BLE radio to start advertising, then transmit
# immediately -- in ONE session.
#
# Why: the companion-BLE build advertises in a window and goes quiet once a
# session closes, so a connect attempt made a minute later just fails. Watching
# for the advert and firing straight away is the difference between "works" and
# "ConnectionError" forever. Everything the test needs (IDENT, PLI, GEOCHAT) goes
# out on that single connection.
#
#   ble_wait_and_beacon.sh <ble-addr> <channel-slot> [extra beacon args...]

set -u
ADDR="${1:?usage: $0 <ble-addr> <channel-slot> [args...]}"
CHAN="${2:?need a channel slot}"
shift 2

VENV="$HOME/.venvs/meshcore/bin/python"
BEACON="$(dirname "$0")/mctak_beacon.py"
DEADLINE=$(( $(date +%s) + 900 ))   # give the operator 15 minutes to press RESET

echo "waiting for $ADDR to advertise (press RESET on the board)..."
while [ "$(date +%s)" -lt "$DEADLINE" ]; do
    if "$VENV" - "$ADDR" <<'PY'
import asyncio, sys
from bleak import BleakScanner
async def main():
    d = await BleakScanner.find_device_by_address(sys.argv[1], timeout=6.0)
    sys.exit(0 if d else 1)
asyncio.run(main())
PY
    then
        echo "advertising — connecting now"
        exec "$VENV" "$BEACON" --ble "$ADDR" --channel "$CHAN" "$@"
    fi
done

echo "gave up: $ADDR never advertised within 15 minutes"
exit 1
