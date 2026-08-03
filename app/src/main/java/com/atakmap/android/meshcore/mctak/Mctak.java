// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

/**
 * MCTAK wire constants — docs/payload-spec.md v0.1.
 *
 * MAX_DATAGRAM is the single authoritative size constant (§1); everything else is derived.
 * Do not introduce a second independent size gate anywhere in this package or its callers.
 */
public final class Mctak {

    public static final int MAX_DATAGRAM = 167;
    public static final int HDR_LEN = 10;
    public static final int BODY_MAX = MAX_DATAGRAM - HDR_LEN;          // 157
    public static final int FRAG_SUBHDR = 8;
    public static final int SYMBOL_LEN = MAX_DATAGRAM - HDR_LEN - FRAG_SUBHDR; // 149
    public static final int OBJ_MAX = 32768;
    public static final int K_MAX = 220;                                 // ceil(OBJ_MAX / SYMBOL_LEN)

    public static final int MAGIC0 = 0x54;  // 'T'
    public static final int MAGIC1 = 0x4B;  // 'K'
    public static final int VERSION = 0;

    // Kind registry (§4.1) — append-only.
    public static final int KIND_PLI = 0x01;
    public static final int KIND_GEOCHAT = 0x02;
    public static final int KIND_RECEIPT = 0x03;
    public static final int KIND_FRAG = 0x04;
    public static final int KIND_XFER_STATUS = 0x05;
    public static final int KIND_IDENT = 0x06;
    public static final int KIND_WHO = 0x07;

    // Transport binding (§2).
    public static final int DATA_TYPE_DEV = 0xFFFF;
    public static final int PACING_MIN_MS = 250;

    // Object codec byte, lo nibble (§6.1 / §7).
    public static final int SCHEME_NONE = 0;
    public static final int SCHEME_DEFLATE = 1;
    public static final int SCHEME_DEFLATE_DICT = 2;  // reserved
    public static final int SCHEME_ZSTD_DICT = 3;     // reserved

    // FRAG content types (§6.6).
    public static final int CONTENT_COT_XML = 0;
    public static final int CONTENT_VOICE = 1;        // post-v1, wire reserved
    public static final int CONTENT_FILE = 2;         // post-v1, wire reserved
    public static final int CONTENT_CHAT_OVERFLOW = 3;

    // Object overhead (§6.1): plain = codec(1) + crc(4); OBJENC = key_id(1) + nonce(12) + tag(16) + crc(4) + codec(1 inside ct).
    public static final int PLAIN_OBJ_OVERHEAD = 5;
    public static final int OBJENC_OBJ_OVERHEAD = 34;

    // ENC single-datagram overhead (§11.2): key_id(1) + nonce_rand(6) + tag(16).
    public static final int ENC_OVERHEAD = 23;
    public static final int ENC_BODY_MAX = BODY_MAX - ENC_OVERHEAD;      // 134

    /** Derived stable TAK uid for a sender (§3): "MCTAK-" + lowercase hex8. */
    public static String derivedUid(int sender) {
        return "MCTAK-" + hex8(sender);
    }

    /** Lowercase hex of the 4 sender bytes in wire order (§3, §5.2). */
    public static String hex8(int sender) {
        return String.format("%08x", sender);
    }

    private Mctak() {
    }
}
