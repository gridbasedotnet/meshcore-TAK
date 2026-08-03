// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * One fully-encoded datagram queued for (or pulled toward) the air — the currency between
 * the facade / {@link TransferEngine} and the {@link AirtimeGovernor}. The header is
 * already stamped ({@link HeaderSource}) and the body already sealed if ENC applies; the
 * governor treats {@link #datagram} as opaque bytes and only reads {@link #priority} and
 * {@link #kind} for queue policy (§8.3) and {@code datagram.length} for the §8.1 cost.
 */
public final class OutboundDatagram {

    public final PriorityClass priority;
    /** {@link com.atakmap.android.meshcore.mctak.Mctak} KIND_* — drives the per-kind queue rules of §8.3. */
    public final int kind;
    /** Complete wire datagram (header + body), ≤ MAX_DATAGRAM; FRAG exactly 167. */
    public final byte[] datagram;
    /** {@link EngineClock#nowMillis()} at enqueue — the governor ages queue entries off this. */
    public final long enqueuedAtMillis;
    /** Opaque correlation echoed in {@link AirtimeGovernor.Listener#onExpired} / UX callbacks; may be null. */
    public final Object tag;

    public OutboundDatagram(PriorityClass priority, int kind, byte[] datagram,
            long enqueuedAtMillis, Object tag) {
        this.priority = priority;
        this.kind = kind;
        this.datagram = datagram;
        this.enqueuedAtMillis = enqueuedAtMillis;
        this.tag = tag;
    }
}
