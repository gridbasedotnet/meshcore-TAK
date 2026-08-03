// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Belief-propagation peeling decoder (§6.3, REQUIRED strategy) with the RECOMMENDED
 * Gaussian-elimination fallback ({@link #tryGaussianDecode()}, decodes closer to K received).
 * Feed symbols as they arrive; {@link #complete()} flips when all K blocks are recovered.
 * Object-level CRC verification (and the retry-on-CRC-fail policy) is the caller's job via
 * {@link MctakObject}.
 */
public final class FountainDecoder {

    private final int transferId;
    public final int k;
    private final int objLen;

    private final byte[][] blocks;
    private int decodedCount;
    private final boolean[] seen;          // by sym_idx; duplicates are ignored (§6.7)
    private final List<Pending> pending = new ArrayList<Pending>();
    private int received;                  // distinct symbols accepted, for XFER_STATUS

    private static final class Pending {
        final Set<Integer> nbrs;
        final byte[] data;

        Pending(Set<Integer> nbrs, byte[] data) {
            this.nbrs = nbrs;
            this.data = data;
        }
    }

    public FountainDecoder(int transferId, int objLen) {
        this.transferId = transferId & 0xFFFF;
        this.objLen = objLen;
        this.k = FountainMath.kFor(objLen);
        this.blocks = new byte[k][];
        this.seen = new boolean[FountainMath.symIdxBound(k)];
    }

    /** Distinct symbols accepted so far (the `received` field of XFER_STATUS). */
    public int received() {
        return received;
    }

    public boolean complete() {
        return decodedCount == k;
    }

    /**
     * Add one symbol. Returns true if it was fresh (not a duplicate, in range).
     * Out-of-range sym_idx must already have been dropped by {@link Frag#validate}; here it
     * is simply ignored so the decoder is safe standalone.
     */
    public boolean addSymbol(int symIdx, byte[] data) {
        if (symIdx < 0 || symIdx >= seen.length || seen[symIdx])
            return false;
        if (data.length != Mctak.SYMBOL_LEN)
            return false;
        seen[symIdx] = true;
        received++;
        if (complete())
            return true; // late symbol after decode; tombstone logic lives above us

        Set<Integer> nbrs = new HashSet<Integer>();
        if (symIdx < k) {
            nbrs.add(symIdx);
        } else {
            for (int n : FountainEncoder.neighbors(transferId, symIdx, k))
                nbrs.add(n);
        }
        byte[] work = data.clone();
        reduce(nbrs, work);
        if (nbrs.isEmpty())
            return true; // fully redundant
        if (nbrs.size() == 1)
            decode(nbrs.iterator().next(), work);
        else
            pending.add(new Pending(nbrs, work));
        return true;
    }

    /** XOR already-decoded blocks out of a symbol and shrink its neighbor set. */
    private void reduce(Set<Integer> nbrs, byte[] work) {
        Iterator<Integer> it = nbrs.iterator();
        while (it.hasNext()) {
            int b = it.next();
            if (blocks[b] != null) {
                xorInto(work, blocks[b]);
                it.remove();
            }
        }
    }

    /** Record a recovered block and peel the ripple through the pending list. */
    private void decode(int blockIdx, byte[] data) {
        if (blocks[blockIdx] != null)
            return;
        blocks[blockIdx] = data;
        decodedCount++;
        boolean progress = true;
        while (progress && !complete()) {
            progress = false;
            Iterator<Pending> it = pending.iterator();
            List<Pending> ripple = new ArrayList<Pending>();
            while (it.hasNext()) {
                Pending p = it.next();
                reduce(p.nbrs, p.data);
                if (p.nbrs.size() <= 1) {
                    it.remove();
                    if (p.nbrs.size() == 1)
                        ripple.add(p);
                }
            }
            for (Pending p : ripple) {
                int b = p.nbrs.iterator().next();
                if (blocks[b] == null) {
                    blocks[b] = p.data;
                    decodedCount++;
                    progress = true;
                }
            }
        }
    }

    private static void xorInto(byte[] dst, byte[] src) {
        for (int i = 0; i < dst.length; i++)
            dst[i] ^= src[i];
    }

    /**
     * Gaussian elimination over GF(2) on the still-pending equations (§6.3 RECOMMENDED
     * fallback). Peeling stalls when no degree-1 symbol remains even though the equations
     * jointly have full rank; this recovers those decodes. Pending state is untouched on
     * failure, so symbols can keep accumulating. Returns {@link #complete()}.
     */
    public boolean tryGaussianDecode() {
        if (complete())
            return true;
        int rows = pending.size();
        if (rows == 0)
            return false;
        int words = (k + 63) / 64;
        long[][] mask = new long[rows][];
        byte[][] rhs = new byte[rows][];
        for (int r = 0; r < rows; r++) {
            Pending p = pending.get(r);
            mask[r] = new long[words];
            for (int b : p.nbrs)
                mask[r][b >>> 6] |= 1L << (b & 63);
            rhs[r] = p.data.clone();
        }
        // Reduced row echelon form; pivot per undecoded column when available.
        int[] pivotRowOfCol = new int[k];
        java.util.Arrays.fill(pivotRowOfCol, -1);
        int rank = 0;
        for (int col = 0; col < k && rank < rows; col++) {
            if (blocks[col] != null)
                continue;
            int pivot = -1;
            for (int r = rank; r < rows; r++) {
                if ((mask[r][col >>> 6] & (1L << (col & 63))) != 0) {
                    pivot = r;
                    break;
                }
            }
            if (pivot < 0)
                continue;
            long[] tm = mask[pivot];
            mask[pivot] = mask[rank];
            mask[rank] = tm;
            byte[] td = rhs[pivot];
            rhs[pivot] = rhs[rank];
            rhs[rank] = td;
            for (int r = 0; r < rows; r++) {
                if (r != rank && (mask[r][col >>> 6] & (1L << (col & 63))) != 0) {
                    for (int w = 0; w < words; w++)
                        mask[r][w] ^= mask[rank][w];
                    xorInto(rhs[r], rhs[rank]);
                }
            }
            pivotRowOfCol[col] = rank;
            rank++;
        }
        // Solvable only if every undecoded column got a pivot; each pivot row is then a
        // unit vector (RREF with no free undecoded columns).
        for (int col = 0; col < k; col++) {
            if (blocks[col] == null && pivotRowOfCol[col] < 0)
                return false;
        }
        for (int col = 0; col < k; col++) {
            if (blocks[col] == null) {
                blocks[col] = rhs[pivotRowOfCol[col]];
                decodedCount++;
            }
        }
        pending.clear();
        return true;
    }

    /** The reassembled object (padding beyond obj_len discarded). Only when complete. */
    public byte[] object() {
        if (!complete())
            throw new IllegalStateException("decode incomplete: " + decodedCount + "/" + k);
        byte[] out = new byte[objLen];
        for (int b = 0; b < k; b++) {
            int off = b * Mctak.SYMBOL_LEN;
            int len = Math.min(Mctak.SYMBOL_LEN, objLen - off);
            System.arraycopy(blocks[b], 0, out, off, len);
        }
        return out;
    }
}
