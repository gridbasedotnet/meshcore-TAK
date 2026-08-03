// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

/**
 * Robust Soliton degree distribution (§6.3), c = 0.1, δ = 0.5, in IEEE-754 doubles.
 * Instances are per-K and immutable; build once per transfer.
 */
public final class Soliton {

    public static final double C = 0.1;
    public static final double DELTA = 0.5;

    public final int k;
    /** μ(d) for d = 1..K at index d (index 0 unused). */
    public final double[] mu;
    /** CDF(d) = Σ μ(1..d) at index d (index 0 unused). */
    public final double[] cdf;

    public Soliton(int k) {
        if (k < 1 || k > Mctak.K_MAX)
            throw new IllegalArgumentException("K " + k);
        this.k = k;
        this.mu = new double[k + 1];
        this.cdf = new double[k + 1];
        if (k == 1) {
            // Degree is always 1 for K = 1; no draw is ever made, but the table is well-defined.
            mu[1] = 1.0;
            cdf[1] = 1.0;
            return;
        }
        double[] rho = new double[k + 1];
        double[] tau = new double[k + 1];
        rho[1] = 1.0 / k;
        for (int d = 2; d <= k; d++)
            rho[d] = 1.0 / (d * (d - 1.0));
        double r = C * Math.log(k / DELTA) * Math.sqrt(k);
        int dStar = (int) Math.min(Math.ceil(k / r), k);
        for (int d = 1; d < dStar; d++)
            tau[d] = r / (d * (double) k);
        // The max(0, ·) clamp matters for small K where R < δ.
        tau[dStar] = Math.max(0.0, r * Math.log(r / DELTA) / k);
        double beta = 0.0;
        for (int d = 1; d <= k; d++)
            beta += rho[d] + tau[d];
        double run = 0.0;
        for (int d = 1; d <= k; d++) {
            mu[d] = (rho[d] + tau[d]) / beta;
            run += mu[d];
            cdf[d] = run;
        }
    }

    /** Smallest d with CDF(d) ≥ u. Callers must not invoke for K = 1 (no draw is made). */
    public int degreeFor(double u) {
        for (int d = 1; d <= k; d++) {
            if (cdf[d] >= u)
                return d;
        }
        return k; // u ≤ 1 and CDF(K) ≈ 1; guard against terminal rounding.
    }
}
