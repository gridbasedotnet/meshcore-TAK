// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * Injectable time source so tests control time (companion to
 * {@link com.atakmap.android.meshcore.companion.CompanionClient.Scheduler}, which controls
 * <em>delayed</em> work; this controls <em>what time it is now</em>).
 *
 * Two distinct time bases, deliberately:
 * <ul>
 * <li>{@link #nowMillis()} — <b>monotonic</b> milliseconds, arbitrary epoch. Used for every
 *     TTL, rate limit, window, token-bucket refill, and timer comparison inside the engine.
 *     Never affected by wall-clock steps.</li>
 * <li>{@link #epochSeconds()} — wall-clock Unix epoch seconds, used <b>only</b> to stamp
 *     the {@code ts} fields of outbound datagrams (spec §3). Never used for drop or expiry
 *     decisions (a stepped-back clock must not black-hole anything, §5.1).</li>
 * </ul>
 */
public interface EngineClock {

    /** Monotonic milliseconds (arbitrary epoch). All engine TTLs and timers use this. */
    long nowMillis();

    /** Wall-clock Unix epoch seconds — outbound {@code ts} stamps only (§3). */
    long epochSeconds();

    /** Production clock: System.nanoTime for monotonic, currentTimeMillis for epoch. */
    EngineClock SYSTEM = new EngineClock() {
        @Override
        public long nowMillis() {
            return System.nanoTime() / 1000000L;
        }

        @Override
        public long epochSeconds() {
            return System.currentTimeMillis() / 1000L;
        }
    };
}
