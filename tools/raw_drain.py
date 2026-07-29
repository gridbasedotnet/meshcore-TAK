#!/usr/bin/env python3
"""Raw companion-protocol queue drain over serial.

maestro's meshcore-py has no RESP_CODE_CHANNEL_DATA_RECV (27), so binary
channel datagrams (MCTAK) are silently dropped by its reader. This speaks the
serial framing directly (0x3C+len out, 0x3E+len in) and decodes frame 27
itself. Run it, then transmit at the radio.

  raw_drain.py [seconds]
"""
import struct
import sys
import time

import serial

PORT = "/dev/heltec-meshcore"


def mctak(raw):
    if len(raw) < 10 or raw[0] != 0x54 or raw[1] != 0x4B:
        return "not MCTAK: %s" % raw.hex()
    kind = raw[3]
    frm = struct.unpack(">I", raw[4:8])[0]
    name = {1: "PLI", 2: "GEOCHAT", 3: "RECEIPT",
            6: "IDENT", 7: "WHO"}.get(kind, "kind %d" % kind)
    extra = ""
    if kind == 2:
        body = raw[10:]
        try:
            ts, msg_id, scope = struct.unpack("<IiB", body[:9])
            off = 9
            dest = ""
            if scope == 1:
                dest = "  dest=%08X" % struct.unpack(">I", body[9:13])[0]
                off += 4
            elif scope == 2:
                off += 1 + body[off]
            n = body[off]
            text = body[off + 1:off + 1 + n].decode("utf-8", "replace")
            extra = "  scope=%d%s msg=%08X text=%r" % (
                scope, dest, msg_id & 0xFFFFFFFF, text)
        except Exception as e:
            extra = "  (body undecoded: %r)" % e
    if kind == 3 and len(raw) >= 19:
        rtype, orig, mid = struct.unpack("<BiI", raw[10:19])
        extra = "  rtype=%d orig=%08X msg=%08X" % (rtype, orig, mid)
    return "MCTAK %-8s from %08X%s" % (name, frm, extra)


def frames(buf):
    """Yield (payload, rest) for each complete 0x3E frame in buf."""
    while True:
        i = buf.find(b"\x3e")
        if i < 0:
            return buf
        buf = buf[i:]
        if len(buf) < 3:
            return buf
        n = struct.unpack("<H", buf[1:3])[0]
        if n > 300:
            buf = buf[1:]
            continue
        if len(buf) < 3 + n:
            return buf
        yield buf[3:3 + n]
        buf = buf[3 + n:]


def main():
    secs = int(sys.argv[1]) if len(sys.argv) > 1 else 120
    s = serial.Serial(PORT, 115200, timeout=0.2)

    def tx(payload):
        s.write(b"\x3c" + struct.pack("<H", len(payload)) + payload)

    tx(bytes([1] + [0] * 7) + b"rawdrain")   # APP_START
    buf = b""
    end = time.time() + secs
    last_sync = 0.0
    print("draining %ds..." % secs, flush=True)
    while time.time() < end:
        if time.time() - last_sync > 2:
            tx(bytes([10]))                  # CMD_SYNC_NEXT_MESSAGE
            last_sync = time.time()
        data = s.read(512)
        if data:
            buf += data
            gen = frames(buf)
            try:
                while True:
                    p = next(gen)
                    code = p[0]
                    if code == 27:           # CHANNEL_DATA_RECV
                        ch = p[4]
                        dtype = struct.unpack("<H", p[6:8])[0]
                        dlen = p[8]
                        print("frame 27: ch=%d dtype=%d  %s"
                              % (ch, dtype, mctak(p[9:9 + dlen])), flush=True)
                    elif code == 10:
                        pass                 # NO_MORE_MESSAGES
                    elif code in (5,):
                        print("self_info ok", flush=True)
                    elif code in (0x84, 0x85):
                        print("push %02X (msg waiting)" % code, flush=True)
                    else:
                        print("frame %02X: %s" % (code, p.hex()), flush=True)
            except StopIteration as si:
                buf = si.value if si.value is not None else b""
    print("done", flush=True)
    s.close()


main()
