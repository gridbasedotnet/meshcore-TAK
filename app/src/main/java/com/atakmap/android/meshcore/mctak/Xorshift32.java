// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

/**
 * The PRNG of §6.3, bit-exact: xorshift32 with Java shift semantics ({@code >>>} logical).
 * Each step's resulting state is the next output. Vector: seed 1 → first output 0x00042021.
 */
public final class Xorshift32 {

    private int x;

    public Xorshift32(int seed) {
        if (seed == 0)
            throw new IllegalArgumentException("xorshift32 seed must be nonzero");
        this.x = seed;
    }

    /** Fountain seed derivation (§6.3): (transfer_id × 31337 + sym_idx × 7919) mod 2^32. */
    public static int seedFor(int transferId, int symIdx) {
        int seed = transferId * 31337 + symIdx * 7919;
        return seed == 0 ? 0x6D2B79F5 : seed;
    }

    /** Next output as a Java int holding the unsigned 32-bit value. */
    public int nextU32() {
        x ^= x << 13;
        x ^= x >>> 17;
        x ^= x << 5;
        return x;
    }

    /** Next output mapped to [0, 1): u32 / 2^32 as an IEEE-754 double. */
    public double nextUnit() {
        return (nextU32() & 0xFFFFFFFFL) / 4294967296.0;
    }
}
