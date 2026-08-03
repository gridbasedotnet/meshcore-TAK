// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * XFER_STATUS (kind 0x05), body 13 B (§6.5). COMPLETE is flag bit0; a COMPLETE's crc_echo
 * MUST equal the decoded object's trailing CRC-32 (the anti-spoof token), progress reports
 * carry 0 there.
 */
public final class XferStatus {

    public static final int BODY_LEN = 13;
    public static final int FLAG_COMPLETE = 0x01;

    /** The transfer's sender u32. */
    public final int origSender;
    public final int transferId;   // u16
    public final long crcEcho;     // u32
    public final int flags;
    /** Distinct symbols held for this transfer. */
    public final int received;     // u16

    public XferStatus(int origSender, int transferId, long crcEcho, int flags, int received) {
        this.origSender = origSender;
        this.transferId = transferId & 0xFFFF;
        this.crcEcho = crcEcho & 0xFFFFFFFFL;
        this.flags = flags & 0xFF;
        this.received = received & 0xFFFF;
    }

    public static XferStatus progress(int origSender, int transferId, int received) {
        return new XferStatus(origSender, transferId, 0, 0, received);
    }

    public static XferStatus complete(int origSender, int transferId, long objectCrc,
            int received) {
        return new XferStatus(origSender, transferId, objectCrc, FLAG_COMPLETE, received);
    }

    public boolean complete() {
        return (flags & FLAG_COMPLETE) != 0;
    }

    public byte[] encodeBody() {
        byte[] b = new byte[BODY_LEN];
        Wire.putSender(b, 0, origSender);
        Wire.putU16(b, 4, transferId);
        Wire.putU32(b, 6, crcEcho);
        b[10] = (byte) flags;
        Wire.putU16(b, 11, received);
        return b;
    }

    public static XferStatus decodeBody(byte[] body) throws MctakParseException {
        if (body.length < BODY_LEN)
            throw new MctakParseException(Reason.TRUNCATED,
                    "XFER_STATUS body " + body.length + " B");
        return new XferStatus(Wire.getSender(body, 0), Wire.getU16(body, 4),
                Wire.getU32(body, 6), body[10] & 0xFF, Wire.getU16(body, 11));
    }
}
