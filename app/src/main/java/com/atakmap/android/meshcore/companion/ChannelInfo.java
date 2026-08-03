// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_CHANNEL_INFO (18), reply to CMD_GET_CHANNEL (MyMesh.cpp:1683-1697):
 * {@code {code, channel_idx, name[32], secret[16]}} — 50 bytes. Only 128-bit channel
 * secrets are supported by the firmware.
 */
public final class ChannelInfo {

    public static final int FRAME_LEN = 50;

    public final int channelIdx;
    public final String name;
    /** The 16-byte channel PSK. */
    public final byte[] secret;

    private ChannelInfo(int channelIdx, String name, byte[] secret) {
        this.channelIdx = channelIdx;
        this.name = name;
        this.secret = secret;
    }

    public static ChannelInfo parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_CHANNEL_INFO, "CHANNEL_INFO");
        CompanionFrames.checkMinLen(f, FRAME_LEN, "CHANNEL_INFO");
        return new ChannelInfo(f[1] & 0xFF, CompanionFrames.cString(f, 2, 32), Wire.slice(f, 34, 16));
    }
}
