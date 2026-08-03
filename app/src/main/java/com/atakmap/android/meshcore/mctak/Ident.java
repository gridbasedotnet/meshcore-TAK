// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * IDENT (kind 0x06), body 10–74 B (§5.4). Identity and capabilities, off the hot path.
 * Send triggers, caching, and atak_uid re-keying rules are runtime concerns.
 */
public final class Ident {

    public static final int CS_MAX = 16;
    public static final int UID_MAX = 48;

    public static final int CAP_FRAG_RX = 1;
    public static final int CAP_VOICE_RX = 1 << 1;
    public static final int CAP_FILE_RX = 1 << 2;
    public static final int CAP_ENC = 1 << 3;
    public static final int CAP_DEFLATE_DICT_RX = 1 << 4;  // reserved
    public static final int CAP_ZSTD_DICT_RX = 1 << 5;     // reserved

    public final long ts;        // u32 epoch seconds
    public final int caps;       // u16
    /** Implementation version, major×16 + minor; informational. */
    public final int appVer;
    public final int teamRole;   // as PLI
    /** ≤ {@link #CS_MAX} UTF-8 bytes. */
    public final String callsign;
    /** Real ATAK uid, ≤ {@link #UID_MAX} UTF-8 bytes; empty ⇒ derived uid (§3). */
    public final String atakUid;

    public Ident(long ts, int caps, int appVer, int teamRole, String callsign, String atakUid) {
        this.ts = ts & 0xFFFFFFFFL;
        this.caps = caps & 0xFFFF;
        this.appVer = appVer & 0xFF;
        this.teamRole = teamRole & 0xFF;
        this.callsign = callsign == null ? "" : callsign;
        this.atakUid = atakUid == null ? "" : atakUid;
    }

    public byte[] encodeBody() {
        byte[] cs = Wire.utf8Truncated(callsign, CS_MAX);
        byte[] uid = Wire.utf8Truncated(atakUid, UID_MAX);
        byte[] b = new byte[8 + 1 + cs.length + 1 + uid.length];
        Wire.putU32(b, 0, ts);
        Wire.putU16(b, 4, caps);
        b[6] = (byte) appVer;
        b[7] = (byte) teamRole;
        b[8] = (byte) cs.length;
        System.arraycopy(cs, 0, b, 9, cs.length);
        b[9 + cs.length] = (byte) uid.length;
        System.arraycopy(uid, 0, b, 10 + cs.length, uid.length);
        return b;
    }

    public static Ident decodeBody(byte[] body) throws MctakParseException {
        if (body.length < 10)
            throw new MctakParseException(Reason.TRUNCATED, "IDENT body " + body.length + " B");
        long ts = Wire.getU32(body, 0);
        int caps = Wire.getU16(body, 4);
        int appVer = body[6] & 0xFF;
        int teamRole = body[7] & 0xFF;
        int csLen = body[8] & 0xFF;
        if (csLen > CS_MAX)
            throw new MctakParseException(Reason.FIELD_RANGE, "cs_len " + csLen);
        if (9 + csLen + 1 > body.length)
            throw new MctakParseException(Reason.LENGTH_OVERRUN, "cs_len " + csLen);
        String callsign = Wire.utf8Lenient(body, 9, csLen);
        int off = 9 + csLen;
        int uidLen = body[off] & 0xFF;
        if (uidLen > UID_MAX)
            throw new MctakParseException(Reason.FIELD_RANGE, "uid_len " + uidLen);
        if (off + 1 + uidLen > body.length)
            throw new MctakParseException(Reason.LENGTH_OVERRUN, "uid_len " + uidLen);
        String atakUid = Wire.utf8Lenient(body, off + 1, uidLen);
        return new Ident(ts, caps, appVer, teamRole, callsign, atakUid);
    }
}
