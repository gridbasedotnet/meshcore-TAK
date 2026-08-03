// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/** The §6 machinery: PRNG anchor, schedule table, FRAG gates, and end-to-end decodes. */
public class FountainTest {

    /** §6.3 vector: seed 1 → first output 0x00042021. */
    @Test
    public void xorshiftAnchor() {
        assertEquals(0x00042021, new Xorshift32(1).nextU32());
    }

    @Test
    public void seedDerivation() {
        assertEquals(0x1234 * 31337 + 5 * 7919, Xorshift32.seedFor(0x1234, 5));
        // Zero seed substitution.
        assertEquals(0x6D2B79F5, Xorshift32.seedFor(0, 0));
    }

    /** The §6.4 worked table, row by row. */
    @Test
    public void scheduleTable() {
        int[][] rows = {
                // K, m*, R1, R2, R3
                { 1, 2, 3, 5, 6 },
                { 4, 6, 8, 13, 18 },
                { 7, 11, 14, 24, 33 },
                { 28, 38, 48, 80, 114 },
                { 110, 141, 177, 297, 423 },
                { 220, 282, 353, 593, 846 },
        };
        for (int[] r : rows) {
            assertEquals("m* K=" + r[0], r[1], FountainMath.mStar(r[0]));
            assertEquals("R1 K=" + r[0], r[2], FountainMath.r1(r[0]));
            assertEquals("R2 K=" + r[0], r[3], FountainMath.r2(r[0]));
            assertEquals("R3 K=" + r[0], r[4], FountainMath.r3(r[0]));
        }
        // Constants line up: 220 × 149 ≥ 32768.
        assertEquals(Mctak.K_MAX, FountainMath.kFor(Mctak.OBJ_MAX));
    }

    @Test
    public void solitonDistribution() {
        for (int k : new int[] { 2, 4, 10, 28, 50, 110, 220 }) {
            Soliton s = new Soliton(k);
            double sum = 0;
            for (int d = 1; d <= k; d++) {
                assertTrue("mu(" + d + ") >= 0 at K=" + k, s.mu[d] >= 0);
                sum += s.mu[d];
            }
            assertEquals("CDF(K)=1 at K=" + k, 1.0, s.cdf[k], 1e-12);
            assertEquals(1.0, sum, 1e-12);
        }
        // K=2 exercises the τ(d*) max(0,·) clamp (R < δ).
        Soliton s2 = new Soliton(2);
        assertTrue(s2.mu[1] > 0 && s2.mu[2] > 0);
    }

    /** Systematic prefix: symbols 0..K−1 are the blocks verbatim; feeding them decodes. */
    @Test
    public void systematicDecode() throws Exception {
        byte[] payload = patternBytes(1000, 42);
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, payload);
        FountainEncoder enc = new FountainEncoder(0x0BEE, object);
        assertEquals(7, enc.k);
        FountainDecoder dec = new FountainDecoder(0x0BEE, object.length);
        for (int i = 0; i < enc.k; i++) {
            assertFalse(dec.complete());
            dec.addSymbol(i, enc.symbol(i));
        }
        assertTrue(dec.complete());
        assertArrayEquals(object, dec.object());
        assertTrue(MctakObject.crcOk(dec.object()));
        assertArrayEquals(payload, MctakObject.parsePlain(dec.object()).payload);
    }

    /**
     * The §13.3 shape: a 4 KiB object under exactly-50% symbol loss (alternating channel)
     * completes within the fixed R1→R3 schedule; R2 (≈52% loss coverage) should suffice
     * with the peeling decoder given a small margin past m*.
     */
    @Test
    public void lossyDecodeK28() throws Exception {
        byte[] payload = patternBytes(4096, 7);
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, payload);
        FountainEncoder enc = new FountainEncoder(0x1234, object);
        assertEquals(28, enc.k);
        FountainDecoder dec = new FountainDecoder(0x1234, object.length);
        int sent = 0;
        int r3 = FountainMath.r3(enc.k);
        int completedAt = -1;
        while (!dec.complete() && sent < r3) {
            int symIdx = sent++;
            if ((symIdx & 1) == 0)
                continue; // every even index lost on air: exact 50%
            if (dec.addSymbol(symIdx, enc.symbol(symIdx)) && dec.complete())
                completedAt = sent;
        }
        assertTrue("decode incomplete after " + sent + " sent, " + dec.received() + " received",
                dec.complete());
        assertTrue("completed only at " + completedAt + " > R3 " + r3, completedAt <= r3);
        assertArrayEquals(object, dec.object());
        assertArrayEquals(payload, MctakObject.parsePlain(dec.object()).payload);
    }

    /** K=1: every symbol is the object; a lone repeat delivers. Degree is 1, no draw made. */
    @Test
    public void k1Transfer() throws Exception {
        byte[] payload = patternBytes(100, 3);
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, payload);
        FountainEncoder enc = new FountainEncoder(0x0001, object);
        assertEquals(1, enc.k);
        assertArrayEquals(enc.symbol(0), enc.symbol(2)); // repeats carry the same bytes
        FountainDecoder dec = new FountainDecoder(0x0001, object.length);
        dec.addSymbol(2, enc.symbol(2)); // only the third send survived
        assertTrue(dec.complete());
        assertArrayEquals(payload, MctakObject.parsePlain(dec.object()).payload);
    }

    /**
     * Gaussian fallback (§6.3 RECOMMENDED): a symbol set on which pure peeling stalls
     * (no degree-1 ripple left) still decodes when the equations jointly have full rank.
     */
    @Test
    public void gaussianFallbackBeatsPeelingStall() throws Exception {
        byte[] payload = patternBytes(4096, 7);
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, payload);
        FountainEncoder enc = new FountainEncoder(0x1234, object);
        FountainDecoder dec = new FountainDecoder(0x1234, object.length);
        // Systematic blocks 10…27 plus coded 28…47: exactly m* = 38 symbols, blocks 0…9
        // recoverable only by combining coded equations — the known peeling-stall shape.
        for (int i = 10; i < 48; i++)
            dec.addSymbol(i, enc.symbol(i));
        assertEquals(FountainMath.mStar(enc.k), dec.received());
        assertFalse("expected a peeling stall for this construction", dec.complete());
        assertTrue("GE fallback should decode", dec.tryGaussianDecode());
        assertTrue(dec.complete());
        assertArrayEquals(object, dec.object());
    }

    /** Failed GE must leave state intact so later symbols can still finish the decode. */
    @Test
    public void gaussianFailureKeepsAccumulating() throws Exception {
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, patternBytes(4096, 7));
        FountainEncoder enc = new FountainEncoder(0x1234, object);
        FountainDecoder dec = new FountainDecoder(0x1234, object.length);
        // 16 systematic + 8 coded = 24 < K = 28: provably underdetermined, GE must fail.
        for (int i = 12; i < 36; i++)
            dec.addSymbol(i, enc.symbol(i));
        assertFalse(dec.tryGaussianDecode());
        assertFalse(dec.complete());
        for (int i = 0; i < 12; i++) // the missing systematic blocks arrive late
            dec.addSymbol(i, enc.symbol(i));
        assertTrue(dec.complete());
        assertArrayEquals(object, dec.object());
    }

    /** Duplicate symbols are ignored; received() counts distinct only (§6.7). */
    @Test
    public void duplicateSymbolsIgnored() throws Exception {
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, patternBytes(400, 9));
        FountainEncoder enc = new FountainEncoder(7, object);
        FountainDecoder dec = new FountainDecoder(7, object.length);
        assertTrue(dec.addSymbol(0, enc.symbol(0)));
        assertFalse(dec.addSymbol(0, enc.symbol(0)));
        assertEquals(1, dec.received());
    }

    /** A forged/corrupt symbol yields a CRC failure, not a false accept (§6.3 handling). */
    @Test
    public void corruptSymbolFailsCrc() throws Exception {
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, patternBytes(300, 11));
        FountainEncoder enc = new FountainEncoder(9, object);
        FountainDecoder dec = new FountainDecoder(9, object.length);
        byte[] forged = enc.symbol(0).clone();
        forged[10] ^= 0x55;
        dec.addSymbol(0, forged);
        for (int i = 1; i < enc.k; i++)
            dec.addSymbol(i, enc.symbol(i));
        assertTrue(dec.complete());
        assertFalse(MctakObject.crcOk(dec.object()));
        try {
            MctakObject.parsePlain(dec.object());
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.CRC_FAIL, e.reason);
        }
    }

    // ---- FRAG datagram + §6.2 gates ----

    @Test
    public void fragRoundTripExact167() throws Exception {
        byte[] object = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, patternBytes(4096, 5));
        FountainEncoder enc = new FountainEncoder(0x4242, object);
        Frag frag = enc.frag(Mctak.CONTENT_COT_XML, 30);
        byte[] datagram = new Header(Mctak.KIND_FRAG, 0xDEADBEEF, 77).datagram(frag.encodeBody());
        assertEquals(Mctak.MAX_DATAGRAM, datagram.length); // 167 exact, always

        Header h = Header.parse(datagram);
        Frag back = Frag.decodeBody(Header.body(datagram));
        back.validate(h.enc());
        assertEquals(0x4242, back.transferId);
        assertEquals(object.length, back.objLen);
        assertEquals(28, back.k);
        assertEquals(30, back.symIdx);
        assertArrayEquals(enc.symbol(30), back.symbol);
    }

    private static void expectFragReason(Reason want, Frag frag, boolean encBit) {
        try {
            frag.validate(encBit);
            fail("expected " + want);
        } catch (MctakParseException e) {
            assertEquals(want, e.reason);
        }
    }

    @Test
    public void fragValidationGates() throws Exception {
        byte[] sym = new byte[Mctak.SYMBOL_LEN];

        // Wrong body size → FRAG_SIZE (size-locked kind).
        try {
            Frag.decodeBody(new byte[156]);
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.FRAG_SIZE, e.reason);
        }

        // K/obj_len mismatch.
        expectFragReason(Reason.FRAG_PARAMS, new Frag(1, 0, 4101, 27, 0, sym), false);
        // obj_len out of range (u16 33000 > OBJ_MAX).
        expectFragReason(Reason.FRAG_PARAMS, new Frag(1, 0, 33000, 222, 0, sym), false);
        // Header ENC bit set on FRAG.
        expectFragReason(Reason.FRAG_PARAMS, new Frag(1, 0, 4101, 28, 0, sym), true);
        // Unknown content type.
        expectFragReason(Reason.UNKNOWN_CONTENT, new Frag(1, 4, 4101, 28, 0, sym), false);
        // sym_idx at/over the R3 + ⌈0.5·m*⌉ bound (K=28 → 114 + 19 = 133).
        assertEquals(133, FountainMath.symIdxBound(28));
        expectFragReason(Reason.FRAG_PARAMS, new Frag(1, 0, 4101, 28, 133, sym), false);
        new Frag(1, 0, 4101, 28, 132, sym).validate(false); // last admissible index
    }

    static byte[] patternBytes(int n, int seed) {
        Xorshift32 prng = new Xorshift32(seed);
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++)
            out[i] = (byte) prng.nextU32();
        return out;
    }
}
