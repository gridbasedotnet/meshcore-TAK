// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * Raw DEFLATE, RFC 1951, no zlib wrapper (§7): Deflater(BEST_COMPRESSION, nowrap = true) /
 * iOS zlib windowBits −15. No dictionary in v0.1 (schemes 2/3 reserved).
 */
public final class DeflateCodec {

    /** Result of the §7 sender rule: scheme 1 if smaller, else scheme 0 with raw bytes. */
    public static final class Compressed {
        public final int scheme;
        public final byte[] data;

        Compressed(int scheme, byte[] data) {
            this.scheme = scheme;
            this.data = data;
        }
    }

    public static byte[] deflate(byte[] input) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            d.setInput(input);
            d.finish();
            byte[] buf = new byte[Math.max(64, input.length)];
            int total = 0;
            while (!d.finished()) {
                if (total == buf.length) {
                    byte[] grown = new byte[buf.length * 2];
                    System.arraycopy(buf, 0, grown, 0, total);
                    buf = grown;
                }
                total += d.deflate(buf, total, buf.length - total);
            }
            return Wire.slice(buf, 0, total);
        } finally {
            d.end();
        }
    }

    /** Inflate with an output cap — a hostile object must not balloon past OBJ_MAX-scale. */
    public static byte[] inflate(byte[] input, int maxOut) throws MctakParseException {
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(input);
            byte[] buf = new byte[Math.min(maxOut, Math.max(256, input.length * 4))];
            int total = 0;
            while (!inf.finished()) {
                if (total == buf.length) {
                    if (buf.length >= maxOut)
                        throw new MctakParseException(Reason.LENGTH_OVERRUN,
                                "inflated output exceeds " + maxOut + " B");
                    byte[] grown = new byte[Math.min(maxOut, buf.length * 2)];
                    System.arraycopy(buf, 0, grown, 0, total);
                    buf = grown;
                }
                int n = inf.inflate(buf, total, buf.length - total);
                if (n == 0 && inf.needsInput())
                    throw new MctakParseException(Reason.CRC_FAIL, "truncated DEFLATE stream");
                total += n;
            }
            return Wire.slice(buf, 0, total);
        } catch (DataFormatException e) {
            throw new MctakParseException(Reason.CRC_FAIL, "bad DEFLATE stream: " + e.getMessage());
        } finally {
            inf.end();
        }
    }

    /** §7 sender rule for content 0: scheme 1 unless compression fails to shrink the input. */
    public static Compressed compressForSend(byte[] payload) {
        byte[] deflated = deflate(payload);
        if (deflated.length < payload.length)
            return new Compressed(Mctak.SCHEME_DEFLATE, deflated);
        return new Compressed(Mctak.SCHEME_NONE, payload);
    }

    /** Decode a parsed object's payload per its scheme. */
    public static byte[] decodePayload(MctakObject obj, int maxOut) throws MctakParseException {
        switch (obj.scheme) {
            case Mctak.SCHEME_NONE:
                return obj.payload;
            case Mctak.SCHEME_DEFLATE:
                return inflate(obj.payload, maxOut);
            default:
                throw new MctakParseException(Reason.UNKNOWN_SCHEME, "scheme " + obj.scheme);
        }
    }

    private DeflateCodec() {
    }
}
