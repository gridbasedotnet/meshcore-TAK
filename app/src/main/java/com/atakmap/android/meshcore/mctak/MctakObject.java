// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import java.util.zip.CRC32;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * Plain transfer object (§6.1): codec byte ‖ payload ‖ CRC-32 (little-endian) over everything
 * preceding. The trailing CRC is the universal decode verification and the COMPLETE anti-spoof
 * token (§6.5). The encrypted (OBJENC) form lives in {@link MctakCrypto}.
 */
public final class MctakObject {

    public final int scheme;      // codec lo nibble (§6.1)
    public final int dictId;      // codec hi nibble; 0 for schemes 0/1
    public final byte[] payload;

    public MctakObject(int scheme, int dictId, byte[] payload) {
        this.scheme = scheme & 0x0F;
        this.dictId = dictId & 0x0F;
        this.payload = payload;
    }

    public static byte[] buildPlain(int scheme, int dictId, byte[] payload) {
        if (1 + payload.length + 4 > Mctak.OBJ_MAX)
            throw new IllegalArgumentException(
                    "payload " + payload.length + " B exceeds OBJ_MAX − " + Mctak.PLAIN_OBJ_OVERHEAD);
        byte[] obj = new byte[1 + payload.length + 4];
        obj[0] = (byte) (((dictId & 0x0F) << 4) | (scheme & 0x0F));
        System.arraycopy(payload, 0, obj, 1, payload.length);
        Wire.putU32(obj, 1 + payload.length, crc32(obj, obj.length - 4));
        return obj;
    }

    /** Verifies the trailing CRC and splits the codec byte. Unknown scheme → drop + count. */
    public static MctakObject parsePlain(byte[] object) throws MctakParseException {
        if (object.length < Mctak.PLAIN_OBJ_OVERHEAD)
            throw new MctakParseException(Reason.TRUNCATED, "object " + object.length + " B");
        if (!crcOk(object))
            throw new MctakParseException(Reason.CRC_FAIL, "object CRC mismatch");
        int codec = object[0] & 0xFF;
        int scheme = codec & 0x0F;
        if (scheme > Mctak.SCHEME_DEFLATE) // 2/3 reserved, not yet receivable; 4–15 reserved
            throw new MctakParseException(Reason.UNKNOWN_SCHEME, "scheme " + scheme);
        return new MctakObject(scheme, codec >>> 4,
                Wire.slice(object, 1, object.length - Mctak.PLAIN_OBJ_OVERHEAD));
    }

    /** The trailing CRC-32 as stored (COMPLETE's crc_echo value). */
    public static long trailingCrc(byte[] object) {
        return Wire.getU32(object, object.length - 4);
    }

    public static boolean crcOk(byte[] object) {
        return object.length >= 4
                && crc32(object, object.length - 4) == trailingCrc(object);
    }

    /** CRC-32/ISO-HDLC over the first {@code len} bytes (java.util.zip semantics, §1). */
    public static long crc32(byte[] b, int len) {
        CRC32 c = new CRC32();
        c.update(b, 0, len);
        return c.getValue();
    }
}
