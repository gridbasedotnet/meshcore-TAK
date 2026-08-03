// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * Airtime priority classes of spec §8.3. Declaration order is drain order: strict priority
 * P0 → P4, with the one exception that an active P3/P4 transfer is guaranteed a 20% floor
 * of the token refill ({@link EngineParams#TRANSFER_REFILL_FLOOR}) so steady chat traffic
 * cannot starve it forever.
 *
 * Queue depths, lifetimes, and empty-bucket behavior (normative, §8.3 — constants in
 * {@link EngineParams}):
 * <ul>
 * <li><b>P0</b> RECEIPT, XFER_STATUS — queue depth 8, lifetime 30 s; expire → drop +
 *     counter. Never governor-exempt.</li>
 * <li><b>P1</b> GEOCHAT — queue depth 8, lifetime 60 s; expire → ATAK failed-message
 *     state + "airtime limit" toast (via {@link EngineListener#onSendExpired}).</li>
 * <li><b>P2</b> PLI, IDENT, WHO — PLI is <b>never queued</b>: unaffordable at beacon tick
 *     → skip (the next beacon supersedes; counter + congestion icon). IDENT and WHO queue
 *     at depth 1 each (a newer one replaces the queued one), lifetime 60 s.</li>
 * <li><b>P3</b> FRAG content 0/3 (CoT and chat-overflow transfers) — round-bounded per
 *     §6.4, never queued as datagrams: the governor pulls symbols from the
 *     {@link AirtimeGovernor.TransferSource} when tokens allow; pausing is free (rateless
 *     code, resume by continuing sym_idx).</li>
 * <li><b>P4</b> FRAG content 1/2 (voice/file, post-v1) — as P3, and additionally a P4
 *     transfer may only <b>start</b> when the bucket is more than 50% full.</li>
 * </ul>
 */
public enum PriorityClass {
    P0,
    P1,
    P2,
    P3,
    P4
}
