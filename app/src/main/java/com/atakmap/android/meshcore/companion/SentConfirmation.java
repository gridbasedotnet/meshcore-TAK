// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_SENT (6), reply to CMD_SEND_TXT_MSG (§6, MyMesh.cpp:1106-1110):
 * {@code {code, flood_flag, expected_ack u32, est_timeout_millis u32}} — 10 bytes.
 *
 * {@code expectedAck} is 0 when no ACK will come (CLI data); otherwise match it against a
 * later {@link SendConfirmedPush#ackCrc}.
 */
public final class SentConfirmation {

    public static final int FRAME_LEN = 10;

    public final boolean flood;
    /** ACK CRC to expect in PUSH_CODE_SEND_CONFIRMED; 0 = none expected. */
    public final long expectedAck;
    public final long estTimeoutMillis;

    private SentConfirmation(boolean flood, long expectedAck, long estTimeoutMillis) {
        this.flood = flood;
        this.expectedAck = expectedAck;
        this.estTimeoutMillis = estTimeoutMillis;
    }

    public static SentConfirmation parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_SENT, "SENT");
        CompanionFrames.checkMinLen(f, FRAME_LEN, "SENT");
        return new SentConfirmation((f[1] & 0xFF) != 0, Wire.getU32(f, 2), Wire.getU32(f, 6));
    }
}
