// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

/**
 * Systematic LT encoder (§6.3). Any symbol is regenerable from (transfer_id, sym_idx, K)
 * and the object bytes alone — there is no encoder state to persist across a pause/resume.
 */
public final class FountainEncoder {

    private final int transferId;
    private final byte[] object;
    public final int k;
    private final Soliton soliton;

    public FountainEncoder(int transferId, byte[] object) {
        if (object.length < 1 || object.length > Mctak.OBJ_MAX)
            throw new IllegalArgumentException("object " + object.length + " B");
        this.transferId = transferId & 0xFFFF;
        this.object = object;
        this.k = FountainMath.kFor(object.length);
        this.soliton = new Soliton(k);
    }

    /** Block b (0-based), zero-padded to SYMBOL_LEN for the last block. */
    private byte[] block(int b) {
        byte[] out = new byte[Mctak.SYMBOL_LEN];
        int off = b * Mctak.SYMBOL_LEN;
        int len = Math.min(Mctak.SYMBOL_LEN, object.length - off);
        System.arraycopy(object, off, out, 0, len);
        return out;
    }

    /**
     * The block indices XORed into coded symbol {@code symIdx} (≥ K). Exposed so the decoder
     * and fixtures share one implementation of the §6.3 draw.
     */
    public static int[] neighbors(int transferId, int symIdx, int k) {
        Xorshift32 prng = new Xorshift32(Xorshift32.seedFor(transferId, symIdx));
        int degree;
        if (k == 1) {
            degree = 1; // no draw is made for K = 1
        } else {
            degree = new Soliton(k).degreeFor(prng.nextUnit());
        }
        return drawNeighbors(prng, degree, k);
    }

    private static int[] drawNeighbors(Xorshift32 prng, int degree, int k) {
        int[] idx = new int[degree];
        int n = 0;
        while (n < degree) {
            int cand = (int) ((prng.nextU32() & 0xFFFFFFFFL) % k);
            boolean dup = false;
            for (int i = 0; i < n; i++) {
                if (idx[i] == cand) {
                    dup = true;
                    break;
                }
            }
            if (!dup)
                idx[n++] = cand;
        }
        return idx;
    }

    /** Symbol bytes for sym_idx: verbatim block below K (systematic prefix), coded above. */
    public byte[] symbol(int symIdx) {
        if (symIdx < k)
            return block(symIdx);
        Xorshift32 prng = new Xorshift32(Xorshift32.seedFor(transferId, symIdx));
        int degree = (k == 1) ? 1 : soliton.degreeFor(prng.nextUnit());
        int[] nbrs = drawNeighbors(prng, degree, k);
        byte[] out = new byte[Mctak.SYMBOL_LEN];
        for (int nbr : nbrs) {
            byte[] blk = block(nbr);
            for (int i = 0; i < Mctak.SYMBOL_LEN; i++)
                out[i] ^= blk[i];
        }
        return out;
    }

    /** The FRAG datagram body for sym_idx. */
    public Frag frag(int content, int symIdx) {
        return new Frag(transferId, content, object.length, k, symIdx, symbol(symIdx));
    }
}
