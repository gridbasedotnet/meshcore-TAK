// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * RECEIPT (kind 0x03), body 9 B (§5.3). Only ever generated for scope-1 chat, only by the
 * addressed recipient — the gating lives in the runtime, not here.
 */
public final class Receipt {

    public static final int BODY_LEN = 9;
    public static final int RTYPE_DELIVERED = 1;  // → b-t-f-d
    public static final int RTYPE_READ = 2;       // → b-t-f-r

    public final int rtype;
    /** The chat author's sender u32 (disambiguates msg_id space). */
    public final int origSender;
    /** Echo of the GEOCHAT msg_id. */
    public final int msgId;

    public Receipt(int rtype, int origSender, int msgId) {
        this.rtype = rtype;
        this.origSender = origSender;
        this.msgId = msgId;
    }

    public byte[] encodeBody() {
        byte[] b = new byte[BODY_LEN];
        b[0] = (byte) rtype;
        Wire.putSender(b, 1, origSender);
        Wire.putI32(b, 5, msgId);
        return b;
    }

    public static Receipt decodeBody(byte[] body) throws MctakParseException {
        if (body.length < BODY_LEN)
            throw new MctakParseException(Reason.TRUNCATED, "RECEIPT body " + body.length + " B");
        int rtype = body[0] & 0xFF;
        if (rtype != RTYPE_DELIVERED && rtype != RTYPE_READ)
            throw new MctakParseException(Reason.UNKNOWN_RTYPE, "rtype " + rtype);
        return new Receipt(rtype, Wire.getSender(body, 1), Wire.getI32(body, 5));
    }
}
