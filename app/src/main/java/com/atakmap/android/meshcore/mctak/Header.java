// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * Common 10-byte header (§3), on every datagram.
 */
public final class Header {

    public static final int FLAG_ENC = 0x01;

    /** ver_flags byte: bits 7–4 version, bit 0 ENC, bits 1–3 reserved (send 0, ignore). */
    public final int verFlags;
    public final int kind;
    /** First 4 bytes of the sender's public key; MSB of this int = first wire byte. */
    public final int sender;
    /** Per-sender u16 counter over all datagrams, wraps mod 2^16 (§3). */
    public final int seq;

    public Header(int kind, int sender, int seq) {
        this(kind, sender, seq, false);
    }

    public Header(int kind, int sender, int seq, boolean enc) {
        this.verFlags = (Mctak.VERSION << 4) | (enc ? FLAG_ENC : 0);
        this.kind = kind;
        this.sender = sender;
        this.seq = seq & 0xFFFF;
    }

    private Header(int verFlags, int kind, int sender, int seq) {
        this.verFlags = verFlags;
        this.kind = kind;
        this.sender = sender;
        this.seq = seq;
    }

    public boolean enc() {
        return (verFlags & FLAG_ENC) != 0;
    }

    public int version() {
        return (verFlags >>> 4) & 0x0F;
    }

    public byte[] encode() {
        byte[] b = new byte[Mctak.HDR_LEN];
        b[0] = (byte) Mctak.MAGIC0;
        b[1] = (byte) Mctak.MAGIC1;
        b[2] = (byte) verFlags;
        b[3] = (byte) kind;
        Wire.putSender(b, 4, sender);
        Wire.putU16(b, 8, seq);
        return b;
    }

    /** Prepend this header to a body, yielding a full datagram. */
    public byte[] datagram(byte[] body) {
        if (Mctak.HDR_LEN + body.length > Mctak.MAX_DATAGRAM)
            throw new IllegalArgumentException("body " + body.length + " B exceeds BODY_MAX");
        return Wire.concat(encode(), body);
    }

    /**
     * Parse rules of §3, in order: magic, version nibble, kind guards. Reserved flag bits are
     * ignored (kept verbatim in {@link #verFlags}). Dedup (§9.1) is the caller's next step.
     */
    public static Header parse(byte[] datagram) throws MctakParseException {
        if (datagram.length < Mctak.HDR_LEN)
            throw new MctakParseException(Reason.TRUNCATED, "datagram " + datagram.length + " B");
        if ((datagram[0] & 0xFF) != Mctak.MAGIC0 || (datagram[1] & 0xFF) != Mctak.MAGIC1)
            throw new MctakParseException(Reason.BAD_MAGIC, "not TK");
        int verFlags = datagram[2] & 0xFF;
        if (((verFlags >>> 4) & 0x0F) > Mctak.VERSION)
            throw new MctakParseException(Reason.BAD_VERSION, "version " + (verFlags >>> 4));
        int kind = datagram[3] & 0xFF;
        if (kind == 0x00 || kind >= 0xF0)
            throw new MctakParseException(Reason.BAD_KIND, "kind 0x" + Integer.toHexString(kind));
        return new Header(verFlags, kind, Wire.getSender(datagram, 4), Wire.getU16(datagram, 8));
    }

    /** The body: everything after the header. */
    public static byte[] body(byte[] datagram) {
        return Wire.slice(datagram, Mctak.HDR_LEN, datagram.length - Mctak.HDR_LEN);
    }
}
