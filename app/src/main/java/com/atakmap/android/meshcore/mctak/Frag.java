// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * FRAG (kind 0x04), datagram exactly 167 B (§6.2) — the one size-locked kind: the symbol
 * field consumes the body exactly, so trailing-append never applies and FRAG evolution
 * requires a new kind number.
 */
public final class Frag {

    public static final int BODY_LEN = Mctak.FRAG_SUBHDR + Mctak.SYMBOL_LEN; // 157 exact

    public static final int CONTENT_TYPE_MASK = 0x0F;
    public static final int FLAG_OBJENC = 0x10;

    public final int transferId;  // u16 random nonzero, scoped per sender
    /** bits 0–3 content type, bit 4 OBJENC, bits 5–7 reserved send-0. */
    public final int content;
    public final int objLen;      // u16, 1..OBJ_MAX
    public final int k;           // u8 = ceil(objLen / SYMBOL_LEN)
    public final int symIdx;      // u16, 0-based
    /** Always exactly SYMBOL_LEN bytes. */
    public final byte[] symbol;

    public Frag(int transferId, int content, int objLen, int k, int symIdx, byte[] symbol) {
        if (symbol.length != Mctak.SYMBOL_LEN)
            throw new IllegalArgumentException("symbol " + symbol.length + " B");
        this.transferId = transferId & 0xFFFF;
        this.content = content & 0xFF;
        this.objLen = objLen;
        this.k = k & 0xFF;
        this.symIdx = symIdx & 0xFFFF;
        this.symbol = symbol;
    }

    public int contentType() {
        return content & CONTENT_TYPE_MASK;
    }

    public boolean objEnc() {
        return (content & FLAG_OBJENC) != 0;
    }

    public byte[] encodeBody() {
        byte[] b = new byte[BODY_LEN];
        Wire.putU16(b, 0, transferId);
        b[2] = (byte) content;
        Wire.putU16(b, 3, objLen);
        b[5] = (byte) k;
        Wire.putU16(b, 6, symIdx);
        System.arraycopy(symbol, 0, b, 8, Mctak.SYMBOL_LEN);
        return b;
    }

    /**
     * Structural decode. FRAG bodies of any length other than 157 (datagram ≠ 167) are
     * malformed — receivers MUST drop them (§6.2).
     */
    public static Frag decodeBody(byte[] body) throws MctakParseException {
        if (body.length != BODY_LEN)
            throw new MctakParseException(Reason.FRAG_SIZE, "FRAG body " + body.length + " B");
        return new Frag(Wire.getU16(body, 0), body[2] & 0xFF, Wire.getU16(body, 3),
                body[5] & 0xFF, Wire.getU16(body, 6), Wire.slice(body, 8, Mctak.SYMBOL_LEN));
    }

    /**
     * The §6.2 validation gates (MUST; violation → drop + count, no state created):
     * parameter consistency, ranges, known content type, header ENC clear, sym_idx bound.
     * Applies to the first symbol of a transfer in full; the sym_idx bound applies to every
     * symbol (it also sizes the receiver's bitmap).
     */
    public void validate(boolean headerEncBit) throws MctakParseException {
        if (headerEncBit)
            throw new MctakParseException(Reason.FRAG_PARAMS, "header ENC set on FRAG");
        if (objLen < 1 || objLen > Mctak.OBJ_MAX)
            throw new MctakParseException(Reason.FRAG_PARAMS, "obj_len " + objLen);
        if (k != FountainMath.kFor(objLen))
            throw new MctakParseException(Reason.FRAG_PARAMS,
                    "K " + k + " != ceil(" + objLen + "/" + Mctak.SYMBOL_LEN + ")");
        int ct = contentType();
        if (ct > Mctak.CONTENT_CHAT_OVERFLOW)
            throw new MctakParseException(Reason.UNKNOWN_CONTENT, "content type " + ct);
        if (symIdx >= FountainMath.symIdxBound(k))
            throw new MctakParseException(Reason.FRAG_PARAMS,
                    "sym_idx " + symIdx + " >= " + FountainMath.symIdxBound(k));
    }
}
