// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * Synchronous outcome of {@link MctakEngine#send}. Terminal for {@link Disposition#DROPPED}
 * and {@link Disposition#REJECTED}; {@link Disposition#QUEUED} and
 * {@link Disposition#TRANSFER_STARTED} may still fail later, reported asynchronously via
 * {@link EngineListener#onSendExpired} / {@link EngineListener#onTransferFailed}.
 */
public final class SendResult {

    public enum Disposition {
        /** Handed to a governor queue (P0–P2); will transmit when tokens allow. */
        QUEUED,
        /** P2 PLI skip-not-queue (§8.3): unaffordable now, the next beacon supersedes. */
        SKIPPED,
        /** Riding the transfer path; {@link #transferId} and {@link #etaMillis} are set. */
        TRANSFER_STARTED,
        /** Dropped by policy with a counter (classifier drop, WHO rate limit, queue full, pref gate). */
        DROPPED,
        /** Request unusable (engine not ready, object over cap, malformed request). */
        REJECTED
    }

    public final Disposition disposition;
    /** The transfer's id (u16, own-sender scope) — TRANSFER_STARTED only, else 0. */
    public final int transferId;
    /**
     * Governor-paced ETA of round 1 (§8.3: "the UX MUST state the ETA up front") —
     * TRANSFER_STARTED only, else 0. 0 on a manual {@link MctakEngine#resendTransfer}
     * (the original ETA basis still governs its starvation guard).
     */
    public final long etaMillis;
    /** Human-readable reason for SKIPPED / DROPPED / REJECTED, else null. */
    public final String detail;

    private SendResult(Disposition disposition, int transferId, long etaMillis, String detail) {
        this.disposition = disposition;
        this.transferId = transferId;
        this.etaMillis = etaMillis;
        this.detail = detail;
    }

    public boolean accepted() {
        return disposition == Disposition.QUEUED || disposition == Disposition.TRANSFER_STARTED;
    }

    public static SendResult queued() {
        return new SendResult(Disposition.QUEUED, 0, 0, null);
    }

    public static SendResult skipped(String detail) {
        return new SendResult(Disposition.SKIPPED, 0, 0, detail);
    }

    public static SendResult transfer(int transferId, long etaMillis) {
        return new SendResult(Disposition.TRANSFER_STARTED, transferId, etaMillis, null);
    }

    public static SendResult dropped(String detail) {
        return new SendResult(Disposition.DROPPED, 0, 0, detail);
    }

    public static SendResult rejected(String detail) {
        return new SendResult(Disposition.REJECTED, 0, 0, detail);
    }
}
