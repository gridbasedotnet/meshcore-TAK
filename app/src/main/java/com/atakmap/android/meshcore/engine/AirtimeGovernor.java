// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.companion.CompanionClient.Scheduler;
import com.atakmap.android.meshcore.companion.SelfInfo;

/**
 * The airtime governor of spec §8: the single component allowed to call
 * {@link DatagramSink#send}. Owns the §8.1 cost model (LoRa airtime from the node's radio
 * params, PL = datagram + MESH_OVERHEAD), the §8.2 token bucket (duty rate from freq_khz,
 * capacity clamp(600·r s, 5 s, 60 s), tokens = airtime ms, cost debited on send), and the
 * §8.3 priority queues with strict-priority drain, the 20% active-transfer refill floor,
 * and ≥ {@link com.atakmap.android.meshcore.mctak.Mctak#PACING_MIN_MS} between frames.
 *
 * Implementation: {@code TokenBucketGovernor} (agent "governor"). All §8 constants are in
 * {@link EngineParams}; the §8.1 reference table rows are governor-normative — all
 * conforming implementations pace identically.
 *
 * Threading: every method (and every scheduler task the implementation arms) runs under
 * the engine lock — the facade passes a lock-wrapping scheduler in {@link #init}. No
 * internal locking needed; no method may block.
 *
 * A {@link DatagramSink#send} returning false (session not READY / transport refused)
 * must NOT debit tokens; the frame stays queued (or the transfer pull is not consumed —
 * probe affordability and sink acceptance before consuming a pulled frame, or re-offer
 * it) and the drain retries on the next scheduler tick.
 */
public interface AirtimeGovernor {

    /** Outcomes the facade turns into counters and UX; called under the engine lock. */
    interface Listener {
        /** A queued datagram exceeded its §8.3 lifetime — drop + counter (+ chat failed-state UX). */
        void onExpired(OutboundDatagram d);

        /**
         * Congestion indicator edge (§8.3): raise (true) when traffic is being
         * skipped/expired for lack of tokens, clear (false) once the backlog drains.
         * Must not chatter — edge-triggered, at most one raise per congested episode.
         */
        void onCongestion(boolean active);
    }

    /**
     * Where P3/P4 frames come from: the governor pulls instead of queueing (§8.3 —
     * pausing a rateless transfer is free). Implemented by {@link TransferEngine}.
     */
    interface TransferSource {
        /**
         * The next FRAG datagram due now, or null if none (no active transfer, between
         * rounds, or round exhausted). Only called when the governor can afford a
         * full-size FRAG (cost of a 167-B datagram) out of the transfer's token share —
         * a returned frame is consumed and MUST be counted by the source as sent once
         * the sink accepts it, which the governor reports via
         * {@link #frameSent(OutboundDatagram)}.
         */
        OutboundDatagram pollFrame(long nowMillis);

        /**
         * True while any transfer is active (started, not yet delivered/aborted —
         * including waits between rounds). Gates the §8.3 20% refill floor.
         */
        boolean transferActive();

        /** The sink accepted this pulled frame — the source's cue to count it as sent. */
        void frameSent(OutboundDatagram d);
    }

    /**
     * Wire-up, called once by the facade before any traffic. {@code scheduler} is already
     * lock-wrapped; use it for all drain/refill/expiry timing. {@code clock} is the only
     * time source the implementation may consult.
     */
    void init(EngineClock clock, Scheduler scheduler, DatagramSink sink, Listener listener,
            EngineCounter.Sink counters);

    /** The transfer pull source (the facade passes the {@link TransferEngine}). */
    void setTransferSource(TransferSource source);

    /** The channel index passed to {@link DatagramSink#send}; updatable (pref). */
    void setChannel(int channelIdx);

    /**
     * Radio params arrived (session READY): derive the duty rate from freq_khz per §8.2
     * and rebuild the §8.1 cost model from bw/sf/cr. Until first called, {@link #enqueue}
     * must refuse (there is no legal rate to spend).
     */
    void onRadioParams(SelfInfo self);

    /** Pref override of the duty rate (§8.2, surfaced in UI); ≤ 0 restores automatic. */
    void setDutyOverride(double dutyFraction);

    /**
     * Offer a P0–P2 datagram (never P3/P4 — transfers are pulled). Per §8.3:
     * P0/P1 → queue (depth 8; at depth, refuse → false); P2 PLI → send now if affordable
     * else refuse (never queued; false = skip, the facade counts TX_PLI_SKIPPED);
     * P2 IDENT/WHO → depth-1 queue where a newer entry replaces the queued one (the
     * replaced entry is silently superseded, no onExpired). Expiry of queued entries
     * (lifetimes in {@link EngineParams}) → {@link Listener#onExpired}.
     *
     * @return true iff the datagram was sent or queued.
     */
    boolean enqueue(OutboundDatagram d);

    /**
     * The transfer source has (or will soon have) frames to pull — schedule a drain.
     * Called by {@link TransferEngine} at round start/resume and by the facade after
     * wiring. Idempotent, cheap.
     */
    void notifyTransferWork();

    /** §8.3 P4 start gate: true iff the bucket is more than 50% full. */
    boolean mayStartP4();

    /**
     * Governor-paced wall time to move {@code symbolCount} full-size FRAG datagrams:
     * {@code symbolCount × airtimeMillis(MAX_DATAGRAM) / dutyRate} (the §8.3 ETA basis —
     * the 4 KiB / 1% worked example lands at ≈ 67 min). Used for the up-front transfer
     * ETA and, ×{@link EngineParams#STARVATION_ETA_MULTIPLE}, the §6.4 starvation guard.
     * Returns 0 before {@link #onRadioParams}.
     */
    long etaMillisForSymbols(int symbolCount);

    /**
     * §8.1 per-datagram cost: LoRa airtime in ms of one own transmission of
     * {@code datagramBytes} (+ MESH_OVERHEAD) at the current radio params. Exposed for
     * the fixture tests against the §8.1 reference table. Returns 0 before
     * {@link #onRadioParams}.
     */
    long airtimeMillis(int datagramBytes);

    /** Current bucket fill as a fraction of capacity, for diagnostics/UI. */
    double bucketFraction();

    /** Cancel all pending scheduler work; the governor sends nothing afterwards. */
    void shutdown();
}
