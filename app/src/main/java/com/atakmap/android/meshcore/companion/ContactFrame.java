// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * A contact record frame (§7, {@code writeContactRespFrame}, MyMesh.cpp:166-187):
 * {@code {code, pub_key[32], type, flags, out_path_len, out_path[64], name[32],
 * last_advert u32, gps_lat i32×1e6, gps_lon i32×1e6, lastmod u32}} — 148 bytes.
 *
 * The same layout arrives under two codes: RESP_CODE_CONTACT (3, contacts iteration) and
 * PUSH_CODE_NEW_ADVERT (0x8A, a newly discovered contact); {@link #parse} accepts both.
 */
public final class ContactFrame {

    public static final int FRAME_LEN = 148;
    /** out_path_len value meaning "no known outbound path". */
    public static final int PATH_UNKNOWN = 0xFF;

    /** RESP_CODE_CONTACT or PUSH_CODE_NEW_ADVERT. */
    public final int code;
    public final byte[] pubKey;
    public final int type;
    public final int flags;
    /** 0xFF = unknown; else path_len encoding (hash count in low 6 bits). */
    public final int outPathLen;
    public final byte[] outPath;
    public final String name;
    public final long lastAdvert;
    public final int latMicroDeg;
    public final int lonMicroDeg;
    public final long lastmod;

    private ContactFrame(int code, byte[] pubKey, int type, int flags, int outPathLen,
            byte[] outPath, String name, long lastAdvert, int latMicroDeg, int lonMicroDeg,
            long lastmod) {
        this.code = code;
        this.pubKey = pubKey;
        this.type = type;
        this.flags = flags;
        this.outPathLen = outPathLen;
        this.outPath = outPath;
        this.name = name;
        this.lastAdvert = lastAdvert;
        this.latMicroDeg = latMicroDeg;
        this.lonMicroDeg = lonMicroDeg;
        this.lastmod = lastmod;
    }

    public double latDeg() {
        return latMicroDeg / 1e6;
    }

    public double lonDeg() {
        return lonMicroDeg / 1e6;
    }

    public static ContactFrame parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkMinLen(f, FRAME_LEN, "CONTACT");
        int code = f[0] & 0xFF;
        if (code != CompanionFrames.RESP_CODE_CONTACT && code != CompanionFrames.PUSH_CODE_NEW_ADVERT)
            throw new CompanionParseException(CompanionParseException.Reason.BAD_CODE,
                    "CONTACT: code " + code);
        return new ContactFrame(
                code,
                Wire.slice(f, 1, 32),
                f[33] & 0xFF,
                f[34] & 0xFF,
                f[35] & 0xFF,
                Wire.slice(f, 36, 64),
                CompanionFrames.cString(f, 100, 32),
                Wire.getU32(f, 132),
                Wire.getI32(f, 136),
                Wire.getI32(f, 140),
                Wire.getU32(f, 144));
    }
}
