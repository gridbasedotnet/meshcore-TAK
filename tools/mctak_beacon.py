#!/usr/bin/env python3
"""Emit an MCTAK PLI from a MeshCore radio, to exercise the ATAK plugin's
inbound path (mesh -> engine -> CoT -> map marker).

🛑 MCTAK IS MIXED-ENDIAN. Getting this wrong is silent: the packet arrives and
decodes, but every multi-byte field is garbage (a seq of 11 shows as 2816, and
a Texas position lands in the South Pacific). Verified against Wire.java:

  putSender()  -> BIG endian    -- 4 raw public-key bytes, not a number
  putU16/U32/I32 -> LITTLE endian -- every other multi-byte field

  MCTAK header (10 B, Header.encode):
    [0]='T' [1]='K' [2]=verFlags [3]=kind
    [4..7]=sender  BIG endian
    [8..9]=seq     LITTLE endian

  PLI body (18 B, Pli.decodeBody) -- all LITTLE endian:
    ts:u32 lat:i32(deg*1e7) lon:i32 alt:u16(HAE+1000)
    course:u8(deg/2) speed:u8(m/s*2) battery:u8 teamRole:u8

  CMD_SEND_CHANNEL_DATA (MyMesh.cpp:1137):
    [0]=62 [1]=channel_idx [2]=path_len [3..4]=data_type u16 LITTLE endian

Two other traps this script guards against:

  * meshcore_py's send(data) without expected_events returns an optimistic OK
    that does NOT reflect the firmware reply, so a rejected send looks like a
    success. We wait on OK/ERROR and exit non-zero on ERROR.
  * CMD_SEND_CHANNEL_DATA (62) is v8+. Firmware below that answers
    ERR_CODE_UNSUPPORTED_CMD -- which is exactly what GRIDBASE-BASE did on
    fw v1.14.1 until it was reflashed to v1.16.0.
"""
import argparse
import asyncio
import struct
import sys
import time

MIN_PROTOCOL_VER = 8
CMD_SEND_CHANNEL_DATA = 62
DATA_TYPE_DEV = 0xFFFF
PATH_FLOOD = 0xFF
KIND_PLI = 0x01
KIND_IDENT = 0x06
KIND_GEOCHAT = 0x02
SCOPE_BROADCAST = 0
SCOPE_DIRECT = 1

# Ident.CAP_* -- claim only what a beacon actually does.
CAP_ENC = 1 << 3

ALT_UNKNOWN = 0xFFFF
COURSE_UNKNOWN = SPEED_UNKNOWN = BATTERY_UNKNOWN = 0xFF
TEAM_UNKNOWN = ROLE_UNKNOWN = 15


def pli_body(ts, lat, lon, alt_m=None, battery=None):
    """18-byte PLI body -- little endian throughout."""
    return struct.pack(
        "<IiiHBBBB",
        ts & 0xFFFFFFFF,
        int(round(lat * 1e7)),
        int(round(lon * 1e7)),
        ALT_UNKNOWN if alt_m is None else int(round(alt_m)) + 1000,
        COURSE_UNKNOWN,
        SPEED_UNKNOWN,
        BATTERY_UNKNOWN if battery is None else battery & 0xFF,
        ((TEAM_UNKNOWN & 0xF) << 4) | (ROLE_UNKNOWN & 0xF),
    )


def mctak_header(kind, sender, seq):
    """10-byte header: sender big endian, seq little endian."""
    return (struct.pack("<BBBB", 0x54, 0x4B, 0x00, kind)
            + struct.pack(">I", sender & 0xFFFFFFFF)
            + struct.pack("<H", seq & 0xFFFF))


def ident_body(ts, callsign, atak_uid, caps=0, app_ver=1):
    """IDENT body (Ident.encodeBody) -- little endian, length-prefixed strings."""
    cs = callsign.encode("utf-8")[:16]
    uid = atak_uid.encode("utf-8")[:48]
    return (struct.pack("<IHBB", ts & 0xFFFFFFFF, caps & 0xFFFF,
                        app_ver & 0xFF,
                        ((TEAM_UNKNOWN & 0xF) << 4) | (ROLE_UNKNOWN & 0xF))
            + bytes([len(cs)]) + cs
            + bytes([len(uid)]) + uid)


def build_ident_frame(channel, sender, seq, callsign, atak_uid):
    datagram = mctak_header(KIND_IDENT, sender, seq) + ident_body(
        int(time.time()), callsign, atak_uid)
    if len(datagram) > 167:
        raise ValueError("ident datagram %d B > 167" % len(datagram))
    return struct.pack("<BBBH", CMD_SEND_CHANNEL_DATA, channel,
                       PATH_FLOOD, DATA_TYPE_DEV) + datagram


def geochat_body(ts, msg_id, text, dest=None):
    """GEOCHAT body -- little endian, u8-length-prefixed text.

    With dest set this is scope 1 (direct), which is the ONLY scope the receiver
    acknowledges: a broadcast has no defined recipient, so "delivered" would be
    meaningless. dest is a sender id, so it is BIG endian like every other sender
    field -- getting that wrong addresses the message to a stranger and the ack
    never comes back.
    """
    tb = text.encode("utf-8")
    if len(tb) > 255:
        raise ValueError("text %d B > u8 length prefix" % len(tb))
    scope = SCOPE_BROADCAST if dest is None else SCOPE_DIRECT
    body = struct.pack("<IiB", ts & 0xFFFFFFFF, msg_id, scope)
    if dest is not None:
        body += struct.pack(">I", dest & 0xFFFFFFFF)
    return body + bytes([len(tb)]) + tb


def build_chat_frame(channel, sender, seq, msg_id, text, dest=None):
    datagram = mctak_header(KIND_GEOCHAT, sender, seq) + geochat_body(
        int(time.time()), msg_id, text, dest)
    if len(datagram) > 167:
        raise ValueError("chat datagram %d B > 167" % len(datagram))
    return struct.pack("<BBBH", CMD_SEND_CHANNEL_DATA, channel,
                       PATH_FLOOD, DATA_TYPE_DEV) + datagram


def build_frame(channel, lat, lon, alt, sender, seq, battery):
    datagram = mctak_header(KIND_PLI, sender, seq) + pli_body(
        int(time.time()), lat, lon, alt, battery)
    if len(datagram) > 167:
        raise ValueError("datagram %d B > 167" % len(datagram))
    return struct.pack("<BBBH", CMD_SEND_CHANNEL_DATA, channel,
                       PATH_FLOOD, DATA_TYPE_DEV) + datagram



async def open_ble(MeshCore, addr, pin, settle=2.0):
    """Resolve the advertising device first, then connect to that object.

    BlueZ routinely refuses a connect issued while a discovery session is still
    winding down, and connecting by bare address makes bleak start its own scan --
    so the connect races the scan it just did. Grabbing the BLEDevice once and
    handing it over avoids the second discovery entirely, and the settle pause
    gives BlueZ time to drop the first one.
    """
    from bleak import BleakScanner
    dev = await BleakScanner.find_device_by_address(addr, timeout=15.0)
    if dev is None:
        # Not advertising is NOT the same as unreachable: a radio that is already
        # connected (e.g. straight after pairing) stops advertising entirely.
        # Fall through to an address connect and let that be the real verdict.
        print("not advertising — trying a direct connect (already-linked radios go quiet)")
        dev = None
    await asyncio.sleep(settle)
    last = None
    for attempt in range(3):
        try:
            # Pass BOTH: meshcore's BLEConnection.connect() returns self.address
            # as its success value, but the device= branch never sets it -- so a
            # device-only connect succeeds and is then reported as a failure.
            return await MeshCore.create_ble(address=addr, device=dev, pin=pin)
        except Exception as e:
            last = e
            await asyncio.sleep(3.0)
    sys.exit("could not connect to %s after 3 attempts: %s" % (addr, last))


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", default="/dev/heltec-meshcore")
    ap.add_argument("--baud", type=int, default=115200)
    ap.add_argument("--ble", metavar="ADDR",
                    help="talk over BLE to this address instead of serial -- a "
                         "companion-BLE build is SILENT on USB serial, so this is "
                         "the only way to reach one without reflashing it")
    ap.add_argument("--pin", help="BLE pairing PIN; omit once the radio is bonded")
    ap.add_argument("--channel", type=int, required=True,
                    help="channel slot -- NOT 0/Public unless you mean it")
    ap.add_argument("--lat", type=float, required=True)
    ap.add_argument("--lon", type=float, required=True)
    ap.add_argument("--alt", type=float, default=200.0)
    ap.add_argument("--sender", default="0xBEEF0001")
    ap.add_argument("--seq", type=int, default=1)
    ap.add_argument("--battery", type=int, default=77)
    ap.add_argument("--callsign", default="BEACON",
                    help="callsign announced in the IDENT")
    ap.add_argument("--uid", default="",
                    help="ATAK uid announced in the IDENT; defaults to meshcore-<sender>")
    ap.add_argument("--no-ident", action="store_true",
                    help="skip the IDENT (engine will count RX_PLI_UNESTABLISHED and drop the PLI)")
    ap.add_argument("--message",
                    help="also send a GEOCHAT broadcast with this text")
    ap.add_argument("--direct", metavar="HEX",
                    help="address the message to this sender id (e.g. 0x7825567D) -- "
                         "scope 1, the only scope that gets a delivered receipt")
    ap.add_argument("--listen-after", type=int, default=0, metavar="SECS",
                    help="keep the session open afterwards and decode inbound traffic; "
                         "the way to see the receipt come back without racing the "
                         "advertising window on a reconnect")
    ap.add_argument("--no-pli", action="store_true",
                    help="skip the position report (message only)")
    ap.add_argument("--force", action="store_true")
    a = ap.parse_args()

    from meshcore import MeshCore
    from meshcore.events import EventType

    if a.ble:
        mc = await open_ble(MeshCore, a.ble, a.pin)
    else:
        mc = await MeshCore.create_serial(a.port, a.baud)
    if mc is None:
        sys.exit("no MeshCore firmware answered (%s)"
                 % (a.ble if a.ble else a.port))
    try:
        info = await mc.commands.send_appstart()
        p = getattr(info, "payload", None) or {}
        print("node   : %s" % p.get("name"))
        print("radio  : %s MHz sf%s bw%s cr%s" % (
            p.get("radio_freq"), p.get("radio_sf"),
            p.get("radio_bw"), p.get("radio_cr")))

        ver = p.get("fw_ver_code") or p.get("ver")
        if ver is not None and int(ver) < MIN_PROTOCOL_VER and not a.force:
            sys.exit("protocol v%s < v%d required for CMD_SEND_CHANNEL_DATA"
                     % (ver, MIN_PROTOCOL_VER))

        sender_id = int(a.sender, 16)

        if not a.no_ident:
            uid = a.uid or ("meshcore-%08X" % sender_id)
            ident = build_ident_frame(a.channel, sender_id, a.seq,
                                      a.callsign, uid)
            print("ident  : %s / %s" % (a.callsign, uid))
            iev = await mc.commands.send(ident, [EventType.OK, EventType.ERROR],
                                         timeout=10)
            if getattr(iev, "type", None) == EventType.ERROR:
                sys.exit("IDENT REJECTED: %s" % getattr(iev, "payload", None))
            print("ident  : sent, settling before PLI")
            # Give the receiver a moment to register the station before the
            # position arrives, or it is dropped as unestablished.
            await asyncio.sleep(3)

        frame = build_frame(a.channel, a.lat, a.lon, a.alt,
                            sender_id, a.seq + 1, a.battery)
        print("slot   : %d" % a.channel)
        print("pos    : %.5f, %.5f  alt %.0f m  batt %d%%"
              % (a.lat, a.lon, a.alt, a.battery))
        print("sender : %08X  seq %d" % (sender_id, a.seq + 1))
        print("frame  : %s" % frame.hex())

        if not a.no_pli:
            ev = await mc.commands.send(frame, [EventType.OK, EventType.ERROR],
                                        timeout=10)
            etype = getattr(ev, "type", None)
            payload = getattr(ev, "payload", None)
            print("reply  : %s %s" % (etype, payload if payload else ""))
            if etype == EventType.ERROR:
                sys.exit("PLI REJECTED: %s" % payload)
            print("pli    : sent.")

        if a.message:
            await asyncio.sleep(3)
            msg_id = int(time.time()) & 0x7FFFFFFF or 1
            dest = int(a.direct, 16) if a.direct else None
            chat = build_chat_frame(a.channel, sender_id, a.seq + 2,
                                    msg_id, a.message, dest)
            if dest is not None:
                print("chat   : direct to %08X" % dest)
            print("chat   : %r (msgId %08X)" % (a.message, msg_id))
            cev = await mc.commands.send(chat, [EventType.OK, EventType.ERROR],
                                         timeout=10)
            if getattr(cev, "type", None) == EventType.ERROR:
                sys.exit("CHAT REJECTED: %s" % getattr(cev, "payload", None))
            print("chat   : sent.")

        if a.listen_after > 0:
            # MeshCore queues inbound traffic and hands it over only when asked;
            # without this the radio looks silent no matter what arrived.
            await mc.start_auto_message_fetching()
            print("listen : %ds for a reply/receipt..." % a.listen_after)
            sys.stdout.flush()
            end = time.time() + a.listen_after
            seen = 0
            while time.time() < end:
                try:
                    ev = await mc.dispatcher.wait_for_event(
                        EventType.CHANNEL_DATA_RECV,
                        timeout=max(1, end - time.time()))
                except Exception:
                    break
                if ev is None:
                    continue
                raw = (getattr(ev, "payload", None) or {}).get("data")
                if not raw:
                    continue
                if isinstance(raw, str):
                    try:
                        raw = bytes.fromhex(raw)
                    except ValueError:
                        continue
                seen += 1
                if len(raw) >= 10 and raw[0] == 0x54 and raw[1] == 0x4B:
                    kind = raw[3]
                    frm = struct.unpack(">I", raw[4:8])[0]
                    name = {1: "PLI", 2: "GEOCHAT", 3: "RECEIPT",
                            6: "IDENT", 7: "WHO"}.get(kind, "kind %d" % kind)
                    extra = ""
                    if kind == 3 and len(raw) >= 19:
                        rtype, orig, mid = struct.unpack("<BiI", raw[10:19])
                        extra = "  rtype=%d orig=%08X msg=%08X" % (rtype, orig, mid)
                    print("  rx %-8s from %08X%s" % (name, frm, extra))
                else:
                    print("  rx %d B (not MCTAK)" % len(raw))
                sys.stdout.flush()
            print("listen : done, %d datagram(s)" % seen)
    finally:
        await mc.disconnect()


asyncio.run(main())
