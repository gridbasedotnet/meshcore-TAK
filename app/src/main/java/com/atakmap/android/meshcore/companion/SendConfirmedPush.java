// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * PUSH_CODE_SEND_CONFIRMED (0x82), an ACK arrived for an earlier direct send
 * (§4, {@code processAck}, MyMesh.cpp:411-427): {@code {code, ack_crc u32,
 * round_trip_millis u32}} — 9 bytes. The same ACK can be pushed more than once.
 */
public final class SendConfirmedPush {

    public static final int FRAME_LEN = 9;

    /** Matches {@link SentConfirmation#expectedAck}. */
    public final long ackCrc;
    public final long roundTripMillis;

    private SendConfirmedPush(long ackCrc, long roundTripMillis) {
        this.ackCrc = ackCrc;
        this.roundTripMillis = roundTripMillis;
    }

    public static SendConfirmedPush parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.PUSH_CODE_SEND_CONFIRMED, "SEND_CONFIRMED");
        CompanionFrames.checkMinLen(f, FRAME_LEN, "SEND_CONFIRMED");
        return new SendConfirmedPush(Wire.getU32(f, 1), Wire.getU32(f, 5));
    }
}
