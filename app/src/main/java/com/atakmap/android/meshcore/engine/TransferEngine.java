// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.companion.CompanionClient.Scheduler;
import com.atakmap.android.meshcore.mctak.Frag;
import com.atakmap.android.meshcore.mctak.XferStatus;

/**
 * The generic transfer path, both directions: the §6.4 sender FSM and the §6.5/§6.7
 * receiver (reassembly, feedback, tombstones, delivered set). One mechanism for every
 * content type — even a single-datagram CoT is a K=1 transfer (§6).
 *
 * Implementation: {@code FountainTransferEngine} (agent "transfer"), building on
 * {@link com.atakmap.android.meshcore.mctak.FountainEncoder},
 * {@link com.atakmap.android.meshcore.mctak.FountainDecoder} and
 * {@link com.atakmap.android.meshcore.mctak.FountainMath} — do not reimplement any §6.3
 * math. Objects arrive here already built (facade owns §6.1 build/CRC/OBJENC) and leave
 * here still raw (facade owns parse/decrypt/decompress after
 * {@link Events#onObjectComplete}).
 *
 * <b>Sender side (§6.4)</b>: rounds R1/R2/R3(+R4 when earned), symbols in index order,
 * T_ROUND after the last round symbol is accepted, per-reporter monotone STATUS
 * aggregation with round-minimum, the step-4 batch formula, the starvation guard at
 * {@link EngineParams#STARVATION_ETA_MULTIPLE} × the start ETA (compute the start ETA as
 * {@code governor.etaMillisForSymbols(FountainMath.r1(k))} — the same basis the facade
 * showed the user), the §6.2 transfer_id non-reuse window, and the §6.4 post-abort
 * 600-s late-COMPLETE window. Symbols are generated lazily in {@link #pollFrame} (the
 * governor pulls; "accepted by the radio" for the T_ROUND timer = {@link #frameSent}).
 *
 * <b>Receiver side (§6.2/§6.5/§6.7)</b>: first-symbol validation is already done by the
 * facade ({@link Frag#validate}); this component pins params, enforces the
 * 3-consistent-mismatch reuse reset, commits buffers only after 2 distinct symbols,
 * enforces the ≤2-per-sender/≤8-global caps with progress-aware (never LRU) eviction,
 * attempts decode per §6.3 including the CRC-fail retry/purge policy, emits COMPLETE
 * (jitter, second copy never suppressed, tombstone re-answer) and coverage-triggered
 * progress STATUS (jitter, overhear suppression, ≥60 s spacing, ≤3) as P0 datagrams via
 * {@code governor.enqueue}, headers from the {@link HeaderSource}, and maintains
 * tombstones and the delivered set — a delivered-set hit still answers COMPLETE but
 * never re-fires {@link Events#onObjectComplete}.
 *
 * Threading: every method (and every scheduler task) runs under the engine lock — the
 * scheduler passed in {@link #init} is lock-wrapped. No internal locking; never block.
 */
public interface TransferEngine extends AirtimeGovernor.TransferSource {

    /** Events toward the facade; called under the engine lock. */
    interface Events {
        /**
         * An inbound transfer decoded and passed its trailing CRC, and (sender, crc) is
         * not in the delivered set. {@code content} is the pinned §6.2 content byte
         * (type bits + OBJENC flag); {@code object} is the raw §6.1 object bytes —
         * the facade parses/decrypts/decompresses and dispatches.
         */
        void onObjectComplete(int sender, int transferId, int content, byte[] object);

        /**
         * An outbound transfer is delivered: a COMPLETE with matching crc_echo (and for
         * a scope-1 chat overflow, header sender == chatDest — §5.2/§6.4 step 3).
         * Also fired on a §6.4 post-abort late COMPLETE (after {@link #onOutboundFailed};
         * count TX_LATE_COMPLETE first).
         */
        void onOutboundDelivered(int transferId, Object tag);

        /** §6.4 step 6 exhaustion or the starvation guard: "delivery unconfirmed". */
        void onOutboundFailed(int transferId, Object tag, String reason);

        /** An inbound transfer was abandoned (TTL eviction / CRC purge without re-decode). */
        void onInboundFailed(int sender, int transferId, String reason);

        /**
         * Progress for UX, both directions (semantics per
         * {@link EngineListener#onTransferProgress}). Emit at most one per
         * round/coverage step — not per symbol.
         */
        void onProgress(boolean outbound, int sender, int transferId, int have, int goal,
                long etaMillis);
    }

    /**
     * Wire-up, called once by the facade. {@code scheduler} is lock-wrapped; all timers
     * (T_ROUND, jitters, TTL sweeps) go through it and {@code clock} is the only time
     * source. {@code governor} is used for: P0 XFER_STATUS via
     * {@link AirtimeGovernor#enqueue}, {@link AirtimeGovernor#notifyTransferWork} at
     * round start/resume, {@link AirtimeGovernor#etaMillisForSymbols} (ETAs, starvation
     * guard, §6.7 absolute reassembly cap = max(1800 s,
     * {@link EngineParams#REASSEMBLY_ABS_CAP_R3_MULTIPLE} × etaMillisForSymbols(R3))),
     * and {@link AirtimeGovernor#mayStartP4} for the P4 start gate.
     */
    void init(EngineClock clock, Scheduler scheduler, AirtimeGovernor governor,
            HeaderSource headers, Events events, EngineCounter.Sink counters);

    /**
     * Draw a fresh outbound transfer_id: u16, nonzero, not used within
     * {@link EngineParams#TRANSFER_ID_REUSE_WINDOW_MS} (§6.2). Allocated before
     * {@link #startOutbound} because the OBJENC AAD binds it (§6.1).
     */
    int allocateTransferId(long nowMillis);

    /**
     * Start the §6.4 FSM for a built object. {@code content} is the full §6.2 content
     * byte (type + OBJENC bit); {@code priority} P3 or P4 (P4 must honor the start
     * gate — hold until {@link AirtimeGovernor#mayStartP4}); {@code chatDestOrZero} is
     * the §5.2 addressee whose COMPLETE alone confirms a scope-1 chat overflow, 0
     * otherwise; {@code tag} is echoed on the outcome events. The object reference is
     * kept until the transfer ends (symbols regenerate from it on demand).
     */
    void startOutbound(int transferId, int content, byte[] object, PriorityClass priority,
            int chatDestOrZero, Object tag, long nowMillis);

    /**
     * Manual re-send after a failure (§6.4 step 6): restart the schedule for this
     * still-retained transfer, reusing the original transfer_id so receiver tombstones
     * absorb duplicates. @return false if the transfer is unknown/expired.
     */
    boolean resendOutbound(int transferId, long nowMillis);

    /**
     * An inbound FRAG that passed header sanity, dedup, and {@link Frag#validate}
     * (which enforced the §6.2 ranges and sym_idx bound). This component applies the
     * per-transfer §6.2/§6.7 rules: param pinning/mismatch, caps, bitmap dup-drop,
     * tombstone/delivered-set absorption, decode attempt, feedback scheduling.
     */
    void onFrag(int sender, Frag frag, long nowMillis);

    /**
     * An XFER_STATUS about one of OUR outbound transfers (facade routed
     * {@code origSender == self}): §6.4 feedback — COMPLETE ends the transfer (crc_echo
     * must match; for chat overflow also reporter == chatDest), progress reports feed
     * the per-reporter monotone aggregation and the R4 gate. {@code reporter} is the
     * datagram's header sender.
     */
    void onFeedback(int reporter, XferStatus status, long nowMillis);

    /**
     * An XFER_STATUS about someone else's transfer (facade routed
     * {@code origSender != self}): §6.5 overhear suppression — cancels our own pending
     * first-copy COMPLETE for the same (orig_sender, transfer_id, crc) and suppresses a
     * progress STATUS pending within its jitter window.
     */
    void onOverheard(int reporter, XferStatus status, long nowMillis);

    /** Active outbound transfer count (diagnostics/tests). */
    int outboundCount();

    /** Active inbound reassembly count (diagnostics/tests; excludes tombstones). */
    int inboundCount();

    /** Cancel all pending scheduler work and drop all transfer state. */
    void shutdown();
}
