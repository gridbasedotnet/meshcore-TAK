// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * WHO (kind 0x07), body 4 B (§5.5). Rate limits and reply jitter are runtime concerns.
 */
public final class Who {

    public static final int BODY_LEN = 4;
    public static final int TARGET_ALL = 0x00000000;

    /** Sender u32 being asked to IDENT; {@link #TARGET_ALL} = every MCTAK peer. */
    public final int target;

    public Who(int target) {
        this.target = target;
    }

    public byte[] encodeBody() {
        byte[] b = new byte[BODY_LEN];
        Wire.putSender(b, 0, target);
        return b;
    }

    public static Who decodeBody(byte[] body) throws MctakParseException {
        if (body.length < BODY_LEN)
            throw new MctakParseException(Reason.TRUNCATED, "WHO body " + body.length + " B");
        return new Who(Wire.getSender(body, 0));
    }
}
