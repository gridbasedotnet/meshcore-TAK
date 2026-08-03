// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_CHANNEL_DATA_RECV (27), a queued inbound channel datagram
 * (§5, MyMesh.cpp:589-622): {@code {code, snr×4, rsv, rsv, channel_idx,
 * path_len (0xFF = direct/zero-hop), data_type u16, data_len u8, data…}}.
 *
 * This is the MCTAK CoT receive path. Note there is no sender identity at this layer —
 * that lives in the inner MCTAK header.
 */
public final class ChannelDataRecv {

    public static final int HDR_LEN = 9;

    /** Raw SNR ×4 as a signed byte; {@link #snrDb()} for the value in dB. */
    public final int snrRaw;
    public final int channelIdx;
    /** 0xFF = arrived direct (zero-hop); else flood path length. */
    public final int pathLen;
    public final int dataType;
    public final byte[] data;

    private ChannelDataRecv(int snrRaw, int channelIdx, int pathLen, int dataType, byte[] data) {
        this.snrRaw = snrRaw;
        this.channelIdx = channelIdx;
        this.pathLen = pathLen;
        this.dataType = dataType;
        this.data = data;
    }

    public double snrDb() {
        return snrRaw / 4.0;
    }

    public static ChannelDataRecv parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_CHANNEL_DATA_RECV, "CHANNEL_DATA_RECV");
        CompanionFrames.checkMinLen(f, HDR_LEN, "CHANNEL_DATA_RECV");
        int dataLen = f[8] & 0xFF;
        if (HDR_LEN + dataLen > f.length)
            throw new CompanionParseException(CompanionParseException.Reason.LENGTH_OVERRUN,
                    "CHANNEL_DATA_RECV: data_len " + dataLen + " in " + f.length + " B frame");
        return new ChannelDataRecv(
                f[1],  // signed
                f[4] & 0xFF,
                f[5] & 0xFF,
                Wire.getU16(f, 6),
                Wire.slice(f, HDR_LEN, dataLen));
    }
}
