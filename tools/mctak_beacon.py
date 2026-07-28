#!/usr/bin/env python3
"""Emit an MCTAK PLI from a MeshCore radio, for testing the ATAK plugin's
inbound path (mesh -> engine -> CoT -> map marker).

WHY THIS EXISTS IN THIS FORM
----------------------------
The first version of this script reported success for every send while nothing
was ever transmitted. Two reasons, both fixed here:

  1. meshcore_py's send(data) with no expected_events returns an optimistic
     OK that does not reflect the firmware's reply. Every "OK" was fictional.
     We now wait for an explicit OK/ERROR and fail loudly on ERROR.

  2. CMD_SEND_CHANNEL_DATA (62) is a v8+ companion-protocol command. Older
     firmware answers ERR_CODE_UNSUPPORTED_CMD. The plugin's CompanionClient
     already refuses radios below APP_TARGET_VER=8; this script had no such
     check, so it happily talked to a radio that could not do the job.
     We now check the protocol version before transmitting.

Wire formats are taken from the firmware and plugin source, not inferred:

  MCTAK header (10 B, Header.encode):
    'T' 'K' verFlags kind sender:u32 seq:u16          -- big endian

  PLI body (18 B, Pli.decodeBody):
    ts:u32 lat:i32(deg*1e7) lon:i32 alt:u16(HAE+1000)
    course:u8(deg/2) speed:u8(m/s*2) battery:u8 teamRole:u8

  CMD_SEND_CHANNEL_DATA (MyMesh.cpp:1137):
    62 channel_idx path_len data_type:u16 payload
    NOTE: the firmware parses data_type LITTLE endian. 0xFFFF (DEV) is
    byte-symmetric so it does not matter here, but it will for other types.
"""
import argparse
import asyncio
import struct
import sys
import time

MIN_PROTOCOL_VER = 8          # CMD_SEND_CHANNEL_DATA is v8+
CMD_SEND_CHANNEL_DATA = 62
DATA_TYPE_DEV = 0xFFFF
PATH_FLOOD = 0xFF
KIND_PLI = 0x01

ALT_UNKNOWN = 0xFFFF
COURSE_UNKNOWN = SPEED_UNKNOWN = BATTERY_UNKNOWN = 0xFF
TEAM_UNKNOWN = ROLE_UNKNOWN = 15


def pli_body(ts, lat, lon, alt_m=None, battery=None):
    return struct.pack(
        ">IiiHBBBB",
        ts & 0xFFFFFFFF,
        int(round(lat * 1e7)),
        int(round(lon * 1e7)),
        ALT_UNKNOWN if alt_m is None else int(round(alt_m)) + 1000,
        COURSE_UNKNOWN,
        SPEED_UNKNOWN,
        BATTERY_UNKNOWN if battery is None else battery & 0xFF,
        ((TEAM_UNKNOWN & 0xF) << 4) | (ROLE_UNKNOWN & 0xF),
    )


def build_frame(channel, lat, lon, alt, sender, seq, battery):
    header = struct.pack(">BBBBIH", 0x54, 0x4B, 0x00, KIND_PLI,
                         sender & 0xFFFFFFFF, seq & 0xFFFF)
    datagram = header + pli_body(int(time.time()), lat, lon, alt, battery)
    if len(datagram) > 167:
        raise ValueError("datagram %d B > 167" % len(datagram))
    return struct.pack(">BBBH", CMD_SEND_CHANNEL_DATA, channel,
                       PATH_FLOOD, DATA_TYPE_DEV) + datagram


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", default="/dev/heltec-meshcore")
    ap.add_argument("--baud", type=int, default=115200)
    ap.add_argument("--channel", type=int, required=True,
                    help="channel slot -- NOT 0/Public unless you mean it")
    ap.add_argument("--lat", type=float, required=True)
    ap.add_argument("--lon", type=float, required=True)
    ap.add_argument("--alt", type=float, default=200.0)
    ap.add_argument("--sender", default="0xBEEF0001")
    ap.add_argument("--seq", type=int, default=1)
    ap.add_argument("--battery", type=int, default=77)
    ap.add_argument("--force", action="store_true",
                    help="transmit even if the firmware looks too old")
    a = ap.parse_args()

    from meshcore import MeshCore
    from meshcore.events import EventType

    mc = await MeshCore.create_serial(a.port, a.baud)
    try:
        info = await mc.commands.send_appstart()
        p = getattr(info, "payload", None) or {}
        print("node   : %s" % p.get("name"))
        print("radio  : %s MHz  sf%s  bw%s  cr%s" % (
            p.get("radio_freq"), p.get("radio_sf"),
            p.get("radio_bw"), p.get("radio_cr")))

        ver = p.get("fw_ver_code") or p.get("ver")
        if ver is not None:
            print("proto  : v%s" % ver)
            if int(ver) < MIN_PROTOCOL_VER and not a.force:
                sys.exit("firmware protocol v%s < v%d required for "
                         "CMD_SEND_CHANNEL_DATA; update the radio (--force to try anyway)"
                         % (ver, MIN_PROTOCOL_VER))
        else:
            print("proto  : unknown (appstart did not report a version)")

        frame = build_frame(a.channel, a.lat, a.lon, a.alt,
                            int(a.sender, 16), a.seq, a.battery)
        print("slot   : %d" % a.channel)
        print("pos    : %.5f, %.5f  alt %.0f m" % (a.lat, a.lon, a.alt))
        print("frame  : %s" % frame.hex())

        # Wait for the firmware's actual answer. Without expected_events this
        # returns an optimistic OK and silently hides ERR_CODE_UNSUPPORTED_CMD.
        ev = await mc.commands.send(frame, [EventType.OK, EventType.ERROR],
                                    timeout=10)
        etype = getattr(ev, "type", None)
        payload = getattr(ev, "payload", None)
        print("reply  : %s %s" % (etype, payload if payload else ""))

        if etype == EventType.ERROR:
            sys.exit("TRANSMIT REJECTED by firmware: %s" % payload)
        print("sent.")
    finally:
        await mc.disconnect()


asyncio.run(main())
