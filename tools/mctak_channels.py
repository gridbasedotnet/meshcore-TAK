#!/usr/bin/env python3
"""List or write MeshCore channel slots, and print the same key fingerprint the
ATAK plugin shows.

Two radios exchange traffic when they hold the SAME 16-byte channel key. The
slot number is local bookkeeping -- the firmware decrypts an inbound packet and
then resolves it to whichever local slot holds that key (MyMesh.cpp
findChannelIdx). So "are we on the same channel?" is really "do these two
fingerprints match?", and that is the first thing to check when a transmission
that reported OK produces nothing on the far end. A key mismatch and being out
of radio range look identical from the receiving side: silence.

The fingerprint is sha256(secret)[:6] hex, byte-for-byte what
MeshCoreDropDownReceiver.keyFingerprint() renders, so the two are directly
comparable by eye.

  list a radio's slots:
    mctak_channels.py --list
  copy a channel onto this radio so it can talk to one that already has it:
    mctak_channels.py --set 1 --name "GRIDBASE OPS" --key <32 hex chars>
"""
import argparse
import asyncio
import glob
import hashlib
import sys

CMD_GET_CHANNEL = 31
CMD_SET_CHANNEL = 32
CHANNEL_SLOTS = 4
KEY_LEN = 16


def find_port():
    """Pick the likely radio, skipping devices we know are not one."""
    candidates = sorted(glob.glob("/dev/ttyUSB*") + glob.glob("/dev/ttyACM*"))
    keep = []
    for dev in candidates:
        # The rugged laptop exposes its built-in u-blox GNSS as ttyACM0; it
        # enumerates exactly like a radio and answers nothing.
        try:
            import subprocess
            info = subprocess.run(["udevadm", "info", "-q", "property", "-n", dev],
                                  capture_output=True, text=True, timeout=5).stdout
            if "u-blox" in info or "GNSS" in info:
                continue
        except Exception:
            pass
        keep.append(dev)
    if not keep:
        sys.exit("no candidate serial port found (looked at %s)"
                 % (", ".join(candidates) or "nothing"))
    if len(keep) > 1:
        sys.exit("multiple candidates %s -- pass --port" % ", ".join(keep))
    return keep[0]


def fingerprint(secret):
    if not secret or not any(secret):
        return None
    return hashlib.sha256(bytes(secret)).hexdigest()[:12]


def parse_key(text):
    h = "".join(c for c in text if c in "0123456789abcdefABCDEF")
    if len(h) != KEY_LEN * 2:
        sys.exit("key must be %d hex characters (%d bytes); got %d"
                 % (KEY_LEN * 2, KEY_LEN, len(h)))
    return bytes.fromhex(h)


def set_frame(idx, name, secret):
    nb = name.encode("utf-8")[:32]
    return (bytes([CMD_SET_CHANNEL, idx]) + nb + b"\x00" * (32 - len(nb))
            + secret)


async def read_slot(mc, EventType, idx):
    ev = await mc.commands.send(bytes([CMD_GET_CHANNEL, idx]),
                                [EventType.CHANNEL_INFO, EventType.ERROR],
                                timeout=10)
    if getattr(ev, "type", None) != EventType.CHANNEL_INFO:
        return None
    return getattr(ev, "payload", None) or {}


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", default=None, help="serial port; auto-detected if omitted")
    ap.add_argument("--baud", type=int, default=115200)
    ap.add_argument("--list", action="store_true", help="dump every slot")
    ap.add_argument("--set", type=int, metavar="IDX", help="write this slot")
    ap.add_argument("--name", help="channel name for --set")
    ap.add_argument("--key", help="32 hex characters for --set")
    a = ap.parse_args()

    if a.set is None and not a.list:
        a.list = True
    if a.set is not None:
        if a.set == 0:
            sys.exit("slot 0 is Public on the shared mesh -- refusing to overwrite it")
        if not a.key:
            sys.exit("--set needs --key")

    port = a.port or find_port()

    from meshcore import MeshCore
    from meshcore.events import EventType

    mc = await MeshCore.create_serial(port, a.baud)
    try:
        info = await mc.commands.send_appstart()
        p = getattr(info, "payload", None) or {}
        print("port   : %s" % port)
        print("node   : %s" % p.get("name"))
        print("radio  : %s MHz sf%s bw%s cr%s" % (
            p.get("radio_freq"), p.get("radio_sf"),
            p.get("radio_bw"), p.get("radio_cr")))

        if a.set is not None:
            secret = parse_key(a.key)
            name = a.name or ("ch%d" % a.set)
            ev = await mc.commands.send(set_frame(a.set, name, secret),
                                        [EventType.OK, EventType.ERROR], timeout=10)
            if getattr(ev, "type", None) == EventType.ERROR:
                sys.exit("SET REJECTED: %s" % getattr(ev, "payload", None))
            print("wrote  : slot %d = %r" % (a.set, name))

        print()
        for idx in range(CHANNEL_SLOTS):
            slot = await read_slot(mc, EventType, idx)
            if slot is None:
                print("  %d: <no reply>" % idx)
                continue
            fp = fingerprint(slot.get("channel_secret"))
            print("  %d: %-20s %s" % (
                idx, slot.get("channel_name") or "(unnamed)",
                ("fp " + fp) if fp else "[empty]"))
    finally:
        await mc.disconnect()


asyncio.run(main())
