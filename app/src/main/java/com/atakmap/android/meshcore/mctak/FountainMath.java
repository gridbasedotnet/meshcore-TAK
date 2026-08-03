// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

/**
 * Schedule arithmetic of §6.4: the m* decode target and the R1/R2/R3(/R4) cumulative send
 * targets, plus the sym_idx admission bound of §6.2 (which also sizes receiver bitmaps).
 */
public final class FountainMath {

    public static int kFor(int objLen) {
        if (objLen < 1 || objLen > Mctak.OBJ_MAX)
            throw new IllegalArgumentException("obj_len " + objLen);
        return (objLen + Mctak.SYMBOL_LEN - 1) / Mctak.SYMBOL_LEN;
    }

    /** Engineering decode target: symbols received for P(decode) ≳ 0.99. */
    public static int mStar(int k) {
        double eps = k <= 10 ? 0.5 : (k <= 50 ? 0.35 : 0.28);
        return (int) Math.ceil((1 + eps) * k);
    }

    public static int r1(int k) {
        return (int) Math.ceil(1.25 * mStar(k));
    }

    public static int r2(int k) {
        return (int) Math.ceil(2.1 * mStar(k));
    }

    public static int r3(int k) {
        return (int) Math.ceil(3.0 * mStar(k));
    }

    /** Extra fresh symbols permitted in round 4 (gate: progress STATUS during round 3). */
    public static int r4Extra(int k) {
        return (int) Math.ceil(0.5 * mStar(k));
    }

    /** Exclusive upper bound on sym_idx (§6.2): R3 + ⌈0.5·m*⌉. */
    public static int symIdxBound(int k) {
        return r3(k) + r4Extra(k);
    }

    private FountainMath() {
    }
}
