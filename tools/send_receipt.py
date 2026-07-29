#!/usr/bin/env python3
"""Send one MCTAK delivered-RECEIPT (kind 3) from the base radio.

Acknowledges a GEOCHAT observed by raw_drain.py, to exercise the plugin's
inbound-receipt -> b-t-f-d path (the last unverified chat feature).

  send_receipt.py <orig_sender_hex> <msg_id_hex> [our_sender_hex]

Wire facts (docs/payload-spec.md): header sender and body orig_sender are
BIG-endian (putSender); msg_id is LITTLE-endian (putI32); header seq is LE.
"""
import struct
import sys
import time

import serial

PORT = "/dev/heltec-meshcore"


def main():
    orig = int(sys.argv[1], 16)
    msg_id = int(sys.argv[2], 16)
    us = int(sys.argv[3], 16) if len(sys.argv) > 3 else 0x8F35FA67

    hdr = b"TK" + bytes([0, 3]) + struct.pack(">I", us) + struct.pack("<H", 7)  # seq 7
    body = bytes([1]) + struct.pack(">I", orig) + struct.pack("<i", msg_id if msg_id < 0x80000000 else msg_id - 0x100000000)
    datagram = hdr + body
    frame = bytes([62, 1, 0xFF, 0xFF, 0xFF]) + datagram

    s = serial.Serial(PORT, 115200, timeout=0.3)

    def tx(payload):
        s.write(b"\x3c" + struct.pack("<H", len(payload)) + payload)

    tx(bytes([1] + [0] * 7) + b"receipt")
    time.sleep(1.0)
    s.read(4096)
    tx(frame)
    print("sent RECEIPT delivered orig=%08X msg=%08X (%d B datagram)"
          % (orig, msg_id, len(datagram)), flush=True)
    deadline = time.time() + 5
    buf = b""
    while time.time() < deadline:
        buf += s.read(256)
    i = buf.find(b"\x3e")
    while i >= 0 and len(buf) >= i + 3:
        n = struct.unpack("<H", buf[i + 1:i + 3])[0]
        p = buf[i + 3:i + 3 + n]
        if p[:1] == b"\x00":
            print("radio: OK", flush=True)
        elif p[:1] == b"\x01":
            print("radio: ERROR %s" % p.hex(), flush=True)
        buf = buf[i + 3 + n:]
        i = buf.find(b"\x3e")
    s.close()


main()
