// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_CHANNEL_MSG_RECV_V3 (17), a queued inbound channel text message
 * (§4, MyMesh.cpp:542-567): {@code {code, snr×4, rsv, rsv, channel_idx,
 * path_len (0xFF = direct), txt_type, sender_timestamp u32, "name: text"…}}.
 *
 * The sender's node name is prepended to the text by the sending device
 * ({@code "name: text"}); this class does not attempt to split it.
 */
public final class ChannelMsgRecvV3 {

    public static final int HDR_LEN = 11;

    /** Raw SNR ×4 as a signed byte. */
    public final int snrRaw;
    public final int channelIdx;
    /** 0xFF = arrived direct (zero-hop); else flood path length. */
    public final int pathLen;
    public final int txtType;
    public final long senderTimestamp;
    /** The on-air text, conventionally {@code "name: text"}. */
    public final String text;

    private ChannelMsgRecvV3(int snrRaw, int channelIdx, int pathLen, int txtType,
            long senderTimestamp, String text) {
        this.snrRaw = snrRaw;
        this.channelIdx = channelIdx;
        this.pathLen = pathLen;
        this.txtType = txtType;
        this.senderTimestamp = senderTimestamp;
        this.text = text;
    }

    public double snrDb() {
        return snrRaw / 4.0;
    }

    public static ChannelMsgRecvV3 parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_CHANNEL_MSG_RECV_V3, "CHANNEL_MSG_RECV_V3");
        CompanionFrames.checkMinLen(f, HDR_LEN, "CHANNEL_MSG_RECV_V3");
        return new ChannelMsgRecvV3(
                f[1],  // signed
                f[4] & 0xFF,
                f[5] & 0xFF,
                f[6] & 0xFF,
                Wire.getU32(f, 7),
                Wire.utf8Lenient(f, HDR_LEN, f.length - HDR_LEN));
    }
}
