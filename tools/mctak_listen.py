#!/usr/bin/env python3
"""Listen on a MeshCore radio and decode inbound MCTAK datagrams.

The other tools prove we SENT something; this proves it was received on a second
radio. Without it, "the log says mesh tx" only shows the plugin handed bytes to
the engine -- it says nothing about whether the packet ever left the antenna, and
those two failures look identical from the transmitting side.

  mctak_listen.py --ble <addr> --seconds 60
"""
import argparse
import asyncio
import struct
import sys
import time

KIND = {0x01: "PLI", 0x02: "GEOCHAT", 0x03: "RECEIPT", 0x04: "FRAG",
        0x05: "XFER", 0x06: "IDENT", 0x07: "WHO"}


def decode(data):
    """Header is 10 B: 'TK', verFlags, kind, sender(BE), seq(LE)."""
    if len(data) < 10 or data[0] != 0x54 or data[1] != 0x4B:
        return None
    kind = data[3]
    sender = struct.unpack(">I", data[4:8])[0]
    seq = struct.unpack("<H", data[8:10])[0]
    body = data[10:]
    out = {"kind": KIND.get(kind, "kind %d" % kind), "sender": sender, "seq": seq}

    if kind == 0x02 and len(body) >= 10:
        ts, msg_id, scope = struct.unpack("<IiB", body[:9])
        off = 9
        if scope == 1:
            off += 4
        elif scope == 2:
            off += 1 + body[off]
        if off < len(body):
            n = body[off]
            out["text"] = body[off + 1:off + 1 + n].decode("utf-8", "replace")
    elif kind == 0x01 and len(body) >= 18:
        _, lat7, lon7 = struct.unpack("<Iii", body[:12])
        out["pos"] = (lat7 / 1e7, lon7 / 1e7)
    return out


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ble", metavar="ADDR", required=True)
    ap.add_argument("--pin")
    ap.add_argument("--seconds", type=int, default=60)
    a = ap.parse_args()

    from meshcore import MeshCore
    from meshcore.events import EventType
    from bleak import BleakScanner

    dev = await BleakScanner.find_device_by_address(a.ble, timeout=15.0)
    await asyncio.sleep(2.0)
    # Pass address AND device: meshcore's BLEConnection returns self.address as its
    # success value and the device= branch never sets it, so device-only "fails".
    mc = await MeshCore.create_ble(address=a.ble, device=dev, pin=a.pin)
    if mc is None:
        sys.exit("could not connect to %s" % a.ble)

    try:
        info = await mc.commands.send_appstart()
        p = getattr(info, "payload", None) or {}
        print("node   : %s" % p.get("name"))

        # MeshCore does NOT push inbound traffic at you: the firmware queues it and
        # the client has to fetch it. Sitting on wait_for_event without this drains
        # nothing and reports zero packets no matter what actually arrived -- which
        # reads exactly like "the transmitter never keyed".
        await mc.start_auto_message_fetching()

        print("listening %ds..." % a.seconds)
        sys.stdout.flush()

        seen = 0
        end = time.time() + a.seconds
        while time.time() < end:
            try:
                ev = await mc.dispatcher.wait_for_event(
                    EventType.CHANNEL_DATA_RECV, timeout=max(1, end - time.time()))
            except Exception:
                break
            if ev is None:
                continue
            payload = getattr(ev, "payload", None) or {}
            raw = payload.get("data") or payload.get("payload")
            if not raw:
                continue
            seen += 1
            # The library hands the payload back as a hex STRING on some paths and
            # as raw bytes on others; normalise before decoding.
            if isinstance(raw, str):
                try:
                    raw = bytes.fromhex(raw)
                except ValueError:
                    raw = raw.encode("latin-1", "ignore")
            else:
                raw = bytes(raw)
            d = decode(raw)
            if d is None:
                print("  rx %d B (not MCTAK): %s" % (len(raw), raw[:24].hex()))
            else:
                line = "  rx %-8s from %08X seq %d" % (d["kind"], d["sender"], d["seq"])
                if "text" in d:
                    line += "   %r" % d["text"]
                if "pos" in d:
                    line += "   %.5f, %.5f" % d["pos"]
                print(line)
            sys.stdout.flush()
        print("done — %d channel datagram(s)" % seen)
    finally:
        await mc.disconnect()


asyncio.run(main())
