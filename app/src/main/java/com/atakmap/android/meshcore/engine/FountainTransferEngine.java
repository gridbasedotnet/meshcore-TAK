// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import com.atakmap.android.meshcore.companion.CompanionClient.Scheduler;
import com.atakmap.android.meshcore.mctak.FountainDecoder;
import com.atakmap.android.meshcore.mctak.FountainEncoder;
import com.atakmap.android.meshcore.mctak.FountainMath;
import com.atakmap.android.meshcore.mctak.Frag;
import com.atakmap.android.meshcore.mctak.Header;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.MctakObject;
import com.atakmap.android.meshcore.mctak.XferStatus;

/**
 * {@link TransferEngine} implementation: the §6.4 sender FSM over
 * {@link FountainEncoder}, and the §6.2/§6.5/§6.7 receiver over
 * {@link FountainDecoder}. All §6.3 math lives in mctak; all behavior constants in
 * {@link EngineParams}.
 *
 * <b>Sender</b>: rounds R1/R2/R3(+R4 when earned) with symbols emitted in index order,
 * pulled by the governor via {@link #pollFrame} and counted as sent on
 * {@link #frameSent}; T_ROUND after the last batch symbol is accepted; per-reporter
 * monotone STATUS aggregation with the round-minimum feeding the §6.4 step-4 batch
 * formula; the wall-clock starvation guard at 2 × the start ETA; post-abort retention
 * for the late-COMPLETE UX flip; transfer_id draw-and-reject against the §6.2 1800-s
 * non-reuse window.
 *
 * <b>Receiver</b>: reassembly keyed (sender, transfer_id) with param pinning and the
 * 3-consistent-mismatch reuse reset; ≤2-per-sender/≤8-global caps with reject-not-evict
 * and progress-aware eviction only; decoder committed after 2 distinct symbols; decode
 * attempt (peel + GE) after each symbol; the §6.3 CRC-fail policy (no act, no tombstone,
 * retry over a different symbol subset, purge + re-admit after 3); COMPLETE twice
 * (first copy overhear-suppressible, second never) and coverage/stall-triggered progress
 * STATUS with jitter, overhear suppression, ≥60-s spacing and a cap of 3; tombstones and
 * the (sender, crc) delivered set.
 *
 * Implementation decisions (flagged in the M3a report):
 * <ul>
 * <li><b>K = 1 commits immediately.</b> §6.7's "buffers committed only after 2 distinct
 *     symbols" guards the 32-KiB reservation; a K = 1 object is ≤ 149 B and the §13.3
 *     conformance target (≥ 95% delivery from the 6-send schedule at 50% loss) is
 *     unreachable if two arrivals were required, so tiny transfers decode on the first
 *     symbol.</li>
 * <li><b>Raw symbols are retained per transfer</b> (arrival order) — required to
 *     re-attempt decode over a different symbol subset after a CRC failure (§6.3).
 *     Worst case ≈ 165 KiB per transfer at K = 220, bounded by the ≤ 8 global cap.</li>
 * <li>After a CRC failure the most recently added symbol becomes a <i>suspect</i> and
 *     all later decode attempts rebuild from the non-suspect subset (plus a one-shot
 *     systematic-prefix-only attempt) — one forged symbol cannot permanently poison the
 *     solution; three failures purge and re-admit per §6.3.</li>
 * </ul>
 *
 * Threading: single-threaded under the engine lock (the scheduler passed in
 * {@link #init} is lock-wrapped by the facade); no internal locks, nothing blocks.
 */
public final class FountainTransferEngine implements TransferEngine {

    private EngineClock clock;
    private Scheduler scheduler;
    private AirtimeGovernor governor;
    private HeaderSource headers;
    private Events events;
    private EngineCounter.Sink counters;
    private final Random random;
    private boolean shutdown;
    /** Own sender id, learned from the first stamped header (progress-event field). */
    private int selfSender;

    // ---- sender state ----
    /** By transfer_id; includes DELIVERED/ABORTED entries retained for late COMPLETEs. */
    private final Map<Integer, OutboundTransfer> outbound =
            new LinkedHashMap<Integer, OutboundTransfer>();
    /** transfer_id → last-use monotonic ms, for the §6.2 non-reuse window. */
    private final Map<Integer, Long> recentTransferIds = new HashMap<Integer, Long>();
    private Scheduler.Pending p4RecheckTimer;

    // ---- receiver state ----
    /** Reassembly entries by key(sender, transfer_id); excludes tombstones. */
    private final Map<Long, InboundTransfer> inbound = new LinkedHashMap<Long, InboundTransfer>();
    /** Completed transfers (§6.7), insertion order for the 64-entry cap. */
    private final Map<Long, Tombstone> tombstones = new LinkedHashMap<Long, Tombstone>();
    /** (sender, object crc) → delivery monotonic ms; LRU 64 / TTL 24 h (§6.7). */
    private final LinkedHashMap<Long, Long> deliveredSet =
            new LinkedHashMap<Long, Long>(16, 0.75f, true);

    public FountainTransferEngine() {
        this(new Random());
    }

    /** Test constructor: inject the randomness behind jitters and transfer_id draws. */
    public FountainTransferEngine(Random random) {
        this.random = random;
    }

    private enum OtState {
        WAIT_P4, SENDING, ROUND_WAIT, DELIVERED, ABORTED
    }

    /** Tag on pulled FRAG datagrams so {@link #frameSent} finds its transfer. */
    private static final class FrameTag {
        final OutboundTransfer transfer;
        final int symIdx;

        FrameTag(OutboundTransfer transfer, int symIdx) {
            this.transfer = transfer;
            this.symIdx = symIdx;
        }
    }

    private static final class OutboundTransfer {
        final int transferId;
        final int content;
        final PriorityClass priority;
        final int chatDest;
        final Object tag;
        final FountainEncoder encoder;
        final long objectCrc;
        final int k, mStar, r1, r2, r3, r4Extra;

        OtState state;
        int nextSymIdx;                 // consumed by pollFrame (monotonic, fresh symbols)
        int sent;                       // accepted by the radio (frameSent)
        int batchTarget;                // cumulative: current batch ends at this count
        int currentRTarget;             // the nextR this batch runs toward (round marker)
        boolean r4Earned;
        /** Per-reporter maximum `received` ever seen (§6.4 monotonicity). */
        final Map<Integer, Integer> reporterMax = new HashMap<Integer, Integer>();
        /** Qualifying reports since the last round decision (§6.4 step 4 minimum). */
        final Map<Integer, Integer> reportsThisRound = new HashMap<Integer, Integer>();
        Scheduler.Pending roundTimer, starvationTimer, retireTimer;

        OutboundTransfer(int transferId, int content, byte[] object, PriorityClass priority,
                int chatDest, Object tag) {
            this.transferId = transferId;
            this.content = content;
            this.priority = priority;
            this.chatDest = chatDest;
            this.tag = tag;
            this.encoder = new FountainEncoder(transferId, object);
            this.objectCrc = MctakObject.trailingCrc(object);
            this.k = encoder.k;
            this.mStar = FountainMath.mStar(k);
            this.r1 = FountainMath.r1(k);
            this.r2 = FountainMath.r2(k);
            this.r3 = FountainMath.r3(k);
            this.r4Extra = FountainMath.r4Extra(k);
        }

        boolean active() {
            return state == OtState.WAIT_P4 || state == OtState.SENDING
                    || state == OtState.ROUND_WAIT;
        }
    }

    private static final class InboundTransfer {
        final long key;
        final int sender;
        final int transferId;
        // Pinned by the first accepted symbol (§6.2).
        final int content, objLen, k, mStar;

        /** Raw symbols by sym_idx, arrival order — CRC-fail subset retries need them. */
        final LinkedHashMap<Integer, byte[]> symbols = new LinkedHashMap<Integer, byte[]>();
        boolean committed;              // decoder allocated (≥ 2 symbols, or K = 1)
        FountainDecoder decoder;
        final Set<Integer> suspects = new HashSet<Integer>();
        boolean rebuildMode;            // after a CRC failure: rebuild per arrival
        int crcFails;
        int mismatchStreak;
        int mmContent, mmObjLen, mmK;   // params of the current mismatch streak

        long lastSymbolAt;
        double ewmaGapMs;
        int gapSamples;
        boolean coverage1Fired, coverage2Fired;
        int progressSent;
        long lastProgressAt;
        boolean progressSurfaced;
        long absDeadline;
        Scheduler.Pending pendingProgress, stallTimer, idleTimer, absTimer;

        InboundTransfer(long key, int sender, Frag first) {
            this.key = key;
            this.sender = sender;
            this.transferId = first.transferId;
            this.content = first.content;
            this.objLen = first.objLen;
            this.k = first.k;
            this.mStar = FountainMath.mStar(k);
        }

        int received() {
            return symbols.size();
        }
    }

    private static final class Tombstone {
        final long key;
        final int sender, transferId;
        final int content, objLen, k;   // pinned params — a disagreeing symbol is a reuse
        final long crc;
        final int receivedAtComplete;
        final long createdAt;
        long lastAnswerAt = Long.MIN_VALUE / 2;
        Scheduler.Pending firstCopy, secondCopy;

        Tombstone(InboundTransfer e, long crc, long createdAt) {
            this.key = e.key;
            this.sender = e.sender;
            this.transferId = e.transferId;
            this.content = e.content;
            this.objLen = e.objLen;
            this.k = e.k;
            this.crc = crc;
            this.receivedAtComplete = e.received();
            this.createdAt = createdAt;
        }
    }

    // ---- wire-up ----

    @Override
    public void init(EngineClock clock, Scheduler scheduler, AirtimeGovernor governor,
            HeaderSource headers, Events events, EngineCounter.Sink counters) {
        this.clock = clock;
        this.scheduler = scheduler;
        this.governor = governor;
        this.headers = headers;
        this.events = events;
        this.counters = counters;
    }

    // ---- sender: §6.4 FSM ----

    @Override
    public int allocateTransferId(long nowMillis) {
        pruneRecentIds(nowMillis);
        for (int attempt = 0; attempt < 64; attempt++) {
            int id = 1 + random.nextInt(0xFFFF);
            if (idFree(id)) {
                recentTransferIds.put(id, nowMillis);
                return id;
            }
        }
        for (int id = 1; id <= 0xFFFF; id++) { // pathological fallback: linear scan
            if (idFree(id)) {
                recentTransferIds.put(id, nowMillis);
                return id;
            }
        }
        throw new IllegalStateException("transfer_id space exhausted");
    }

    private boolean idFree(int id) {
        return !recentTransferIds.containsKey(id) && !outbound.containsKey(id);
    }

    private void pruneRecentIds(long now) {
        Iterator<Map.Entry<Integer, Long>> it = recentTransferIds.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Long> en = it.next();
            if (now - en.getValue() >= EngineParams.TRANSFER_ID_REUSE_WINDOW_MS
                    && !outbound.containsKey(en.getKey()))
                it.remove();
        }
    }

    @Override
    public void startOutbound(int transferId, int content, byte[] object,
            PriorityClass priority, int chatDestOrZero, Object tag, long nowMillis) {
        if (shutdown)
            return;
        OutboundTransfer t = new OutboundTransfer(transferId, content, object, priority,
                chatDestOrZero, tag);
        outbound.put(transferId, t);
        recentTransferIds.put(transferId, nowMillis);
        if (priority == PriorityClass.P4 && !governor.mayStartP4()) {
            t.state = OtState.WAIT_P4; // §8.3 start gate; rechecked in pollFrame
            armP4Recheck();
        } else {
            beginSchedule(t);
        }
        governor.notifyTransferWork();
    }

    @Override
    public boolean resendOutbound(int transferId, long nowMillis) {
        OutboundTransfer t = outbound.get(transferId);
        if (t == null || t.state != OtState.ABORTED)
            return false;
        cancel(t.retireTimer);
        t.retireTimer = null;
        t.reportsThisRound.clear(); // reporterMax kept: §6.4 monotonicity spans the re-send
        recentTransferIds.put(transferId, nowMillis);
        beginSchedule(t);
        governor.notifyTransferWork();
        return true;
    }

    /** (Re)start the schedule: round 1 toward R1, fresh symbols from index 0. */
    private void beginSchedule(final OutboundTransfer t) {
        t.state = OtState.SENDING;
        t.nextSymIdx = 0;
        t.sent = 0;
        t.batchTarget = t.r1;
        t.currentRTarget = t.r1;
        t.r4Earned = false;
        cancel(t.starvationTimer);
        long eta = governor.etaMillisForSymbols(t.r1); // the ETA the UX displayed (§8.3)
        if (eta > 0) {
            t.starvationTimer = scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    if (t.active())
                        abortOutbound(t, "starved: exceeded "
                                + EngineParams.STARVATION_ETA_MULTIPLE + "x start ETA",
                                clock.nowMillis());
                }
            }, EngineParams.STARVATION_ETA_MULTIPLE * eta);
        }
    }

    private void armP4Recheck() {
        if (p4RecheckTimer != null)
            return;
        p4RecheckTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                p4RecheckTimer = null;
                boolean waiting = false;
                for (OutboundTransfer t : outbound.values())
                    waiting |= t.state == OtState.WAIT_P4;
                if (!waiting)
                    return;
                if (governor.mayStartP4())
                    governor.notifyTransferWork(); // pollFrame performs the start
                armP4Recheck();
            }
        }, EngineParams.T_ROUND_MS);
    }

    // ---- AirtimeGovernor.TransferSource ----

    @Override
    public OutboundDatagram pollFrame(long nowMillis) {
        if (shutdown)
            return null;
        for (OutboundTransfer t : outbound.values()) {
            if (t.state == OtState.WAIT_P4 && governor.mayStartP4())
                beginSchedule(t); // §8.3: P4 may start now
            if (t.state != OtState.SENDING || t.nextSymIdx >= t.batchTarget)
                continue;
            Frag frag = t.encoder.frag(t.content, t.nextSymIdx);
            Header h = headers.nextHeader(Mctak.KIND_FRAG);
            selfSender = h.sender;
            OutboundDatagram d = new OutboundDatagram(t.priority, Mctak.KIND_FRAG,
                    h.datagram(frag.encodeBody()), nowMillis, new FrameTag(t, t.nextSymIdx));
            t.nextSymIdx++;
            return d;
        }
        return null;
    }

    @Override
    public boolean transferActive() {
        for (OutboundTransfer t : outbound.values())
            if (t.active())
                return true;
        return false;
    }

    @Override
    public void frameSent(OutboundDatagram d) {
        if (!(d.tag instanceof FrameTag))
            return;
        final OutboundTransfer t = ((FrameTag) d.tag).transfer;
        if (t.state != OtState.SENDING)
            return; // delivered/aborted while the frame was in flight
        t.sent++;
        if (t.sent >= t.batchTarget) {
            t.state = OtState.ROUND_WAIT; // §6.4 step 2: last round symbol accepted
            armRoundTimer(t);
        }
    }

    private void armRoundTimer(final OutboundTransfer t) {
        cancel(t.roundTimer);
        t.roundTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                t.roundTimer = null;
                if (t.state == OtState.ROUND_WAIT)
                    roundWaitDone(t, clock.nowMillis());
            }
        }, EngineParams.T_ROUND_MS);
    }

    /** §6.4 steps 3–5, at T_ROUND expiry. COMPLETE (step 3) already ended the FSM. */
    private void roundWaitDone(OutboundTransfer t, long now) {
        int nextR = nextTarget(t);
        if (nextR < 0) { // step 6: schedule exhausted with no COMPLETE
            abortOutbound(t, "delivery unconfirmed: schedule exhausted", now);
            return;
        }
        int batch;
        if (!t.reportsThisRound.isEmpty()) { // step 4: feedback tunes the batch
            int received = Integer.MAX_VALUE;
            for (int r : t.reportsThisRound.values())
                received = Math.min(received, r);
            double pHat = 0;
            if (t.sent > 0)
                pHat = Math.max(0, Math.min(EngineParams.PHAT_CLAMP_MAX,
                        1.0 - (double) received / t.sent));
            int raw = (int) Math.ceil((t.mStar - received) / (1.0 - pHat));
            batch = Math.min(Math.max(raw, EngineParams.SEND_BATCH_FLOOR), nextR - t.sent);
            if (batch < 0)
                batch = 0;
        } else { // step 5: silence — assume 50% loss, walk to the next R target
            batch = nextR - t.sent;
        }
        t.reportsThisRound.clear();
        t.currentRTarget = nextR;
        t.batchTarget = t.sent + batch;
        if (batch == 0) { // legal per §6.4 step 4: nothing to send, wait again
            armRoundTimer(t);
            return;
        }
        t.state = OtState.SENDING;
        governor.notifyTransferWork();
        events.onProgress(true, selfSender, t.transferId, t.sent, t.batchTarget,
                governor.etaMillisForSymbols(t.batchTarget - t.sent));
    }

    /** Smallest of {R1, R2, R3, R3+extra iff earned} strictly greater than sent, or −1. */
    private static int nextTarget(OutboundTransfer t) {
        if (t.r1 > t.sent)
            return t.r1;
        if (t.r2 > t.sent)
            return t.r2;
        if (t.r3 > t.sent)
            return t.r3;
        if (t.r4Earned && t.r3 + t.r4Extra > t.sent)
            return t.r3 + t.r4Extra;
        return -1;
    }

    @Override
    public void onFeedback(int reporter, XferStatus status, long nowMillis) {
        OutboundTransfer t = outbound.get(status.transferId);
        if (t == null)
            return;
        if (t.state == OtState.DELIVERED)
            return; // late duplicate COMPLETE copies etc.
        boolean crcOk = status.complete() && status.crcEcho == t.objectCrc;
        boolean reporterOk = t.chatDest == 0 || reporter == t.chatDest; // §5.2 scope-1 rule
        if (t.state == OtState.ABORTED) {
            // §6.4 post-abort window: a late matching COMPLETE flips the UX to delivered.
            if (crcOk && reporterOk) {
                t.state = OtState.DELIVERED;
                counters.increment(EngineCounter.TX_LATE_COMPLETE, 0);
                events.onOutboundDelivered(t.transferId, t.tag);
            }
            return; // any later STATUS is ignored
        }
        if (status.complete()) {
            if (crcOk && reporterOk) { // §6.5: stop on the first valid COMPLETE
                finishOutbound(t, nowMillis);
                return;
            }
            // A COMPLETE that cannot confirm (wrong reporter for a scope-1 chat, or a
            // crc mismatch) still tells us that node's symbol count — treat as progress.
        }
        Integer prev = t.reporterMax.get(reporter);
        if (prev != null && status.received <= prev)
            return; // §6.4 monotonicity: replayed/stale report
        t.reporterMax.put(reporter, status.received);
        t.reportsThisRound.put(reporter, status.received);
        if (t.currentRTarget == t.r3)
            t.r4Earned = true; // new qualifying report during round 3 (§6.4 R4 gate)
    }

    private void finishOutbound(OutboundTransfer t, long now) {
        cancel(t.roundTimer);
        cancel(t.starvationTimer);
        t.roundTimer = null;
        t.starvationTimer = null;
        t.state = OtState.DELIVERED;
        recentTransferIds.put(t.transferId, now);
        armRetire(t);
        events.onOutboundDelivered(t.transferId, t.tag);
    }

    private void abortOutbound(OutboundTransfer t, String reason, long now) {
        cancel(t.roundTimer);
        cancel(t.starvationTimer);
        t.roundTimer = null;
        t.starvationTimer = null;
        t.state = OtState.ABORTED;
        recentTransferIds.put(t.transferId, now);
        armRetire(t); // retain (transfer_id, crc, object) for the late-COMPLETE window
        events.onOutboundFailed(t.transferId, t.tag, reason);
    }

    /** Drop the retained record after the §6.4 post-abort window (also used post-delivery). */
    private void armRetire(final OutboundTransfer t) {
        cancel(t.retireTimer);
        t.retireTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                if (outbound.get(t.transferId) == t && !t.active())
                    outbound.remove(t.transferId);
            }
        }, EngineParams.POST_ABORT_COMPLETE_WINDOW_MS);
    }

    // ---- receiver: §6.2 / §6.5 / §6.7 ----

    @Override
    public void onFrag(int sender, Frag frag, long nowMillis) {
        if (shutdown)
            return;
        long key = key(sender, frag.transferId);
        Tombstone ts = tombstoneFor(key, nowMillis);
        if (ts != null) {
            if (ts.content == frag.content && ts.objLen == frag.objLen && ts.k == frag.k) {
                counters.increment(EngineCounter.RX_TOMBSTONE_HIT, 0);
                maybeReanswerComplete(ts, nowMillis);
                return;
            }
            // §6.7: a symbol disagreeing with the tombstone's params is not a late
            // symbol — transfer_id reuse; the tombstone yields to new state.
            removeTombstone(ts);
        }
        InboundTransfer e = inbound.get(key);
        if (e != null) {
            if (frag.content != e.content || frag.objLen != e.objLen || frag.k != e.k) {
                onParamMismatch(e, sender, frag, nowMillis);
                return;
            }
            e.mismatchStreak = 0;
            acceptSymbol(e, frag, nowMillis);
            return;
        }
        admitNew(sender, frag, nowMillis);
    }

    /** §6.2: count the anomaly; 3 consecutive consistent mismatches = transfer_id reuse. */
    private void onParamMismatch(InboundTransfer e, int sender, Frag frag, long now) {
        counters.increment(EngineCounter.RX_FRAG_PARAM_MISMATCH, 0);
        if (e.mismatchStreak > 0 && frag.content == e.mmContent && frag.objLen == e.mmObjLen
                && frag.k == e.mmK) {
            e.mismatchStreak++;
        } else {
            e.mismatchStreak = 1;
            e.mmContent = frag.content;
            e.mmObjLen = frag.objLen;
            e.mmK = frag.k;
        }
        if (e.mismatchStreak >= EngineParams.PARAM_MISMATCH_REUSE_COUNT) {
            counters.increment(EngineCounter.RX_TRANSFER_REUSE_RESET, 0);
            purgeEntry(e, "transfer_id reuse");
            admitNew(sender, frag, now); // admit the new parameters
        }
    }

    private void admitNew(int sender, Frag frag, long now) {
        double newcomerProgress = 1.0 / FountainMath.mStar(frag.k); // 1 symbol on admission
        if (countForSender(sender) >= EngineParams.REASSEMBLY_MAX_PER_SENDER
                && !evictLowest(sender, newcomerProgress)) {
            counters.increment(EngineCounter.RX_TRANSFER_REJECTED_CAP, 0);
            return;
        }
        if (inbound.size() >= EngineParams.REASSEMBLY_MAX_GLOBAL
                && !evictLowest(null, newcomerProgress)) {
            counters.increment(EngineCounter.RX_TRANSFER_REJECTED_CAP, 0);
            return;
        }
        long key = key(sender, frag.transferId);
        InboundTransfer e = new InboundTransfer(key, sender, frag);
        inbound.put(key, e);
        e.lastSymbolAt = now;
        // §6.7 absolute cap, computed at first symbol from K and the governor's pacing.
        e.absDeadline = now + Math.max(EngineParams.REASSEMBLY_ABS_CAP_MIN_MS,
                EngineParams.REASSEMBLY_ABS_CAP_R3_MULTIPLE
                        * governor.etaMillisForSymbols(FountainMath.r3(frag.k)));
        armIdleTimer(e, EngineParams.REASSEMBLY_IDLE_TTL_MS);
        armAbsTimer(e, e.absDeadline - now);
        armStallTimer(e, currentTStall(e));
        acceptSymbol(e, frag, now);
    }

    private int countForSender(int sender) {
        int n = 0;
        for (InboundTransfer e : inbound.values())
            if (e.sender == sender)
                n++;
        return n;
    }

    /**
     * §6.7 progress-aware eviction (never plain LRU): evict the lowest-progress entry —
     * scoped to one sender when {@code sender} is non-null — but only if its progress is
     * strictly below the newcomer's; otherwise the newcomer is rejected.
     */
    private boolean evictLowest(Integer sender, double newcomerProgress) {
        InboundTransfer victim = null;
        double worst = Double.MAX_VALUE;
        for (InboundTransfer e : inbound.values()) {
            if (sender != null && e.sender != sender)
                continue;
            double p = (double) e.received() / e.mStar;
            if (p < worst) {
                worst = p;
                victim = e;
            }
        }
        if (victim == null || worst >= newcomerProgress)
            return false;
        purgeEntry(victim, "evicted by higher-progress transfer");
        return true;
    }

    private void acceptSymbol(InboundTransfer e, Frag frag, long now) {
        if (e.symbols.containsKey(frag.symIdx))
            return; // §6.7: duplicates are ignored via the bitmap
        if (e.received() > 0) {
            long gap = now - e.lastSymbolAt;
            e.ewmaGapMs = e.gapSamples == 0 ? gap
                    : EngineParams.T_STALL_EWMA_ALPHA * gap
                            + (1 - EngineParams.T_STALL_EWMA_ALPHA) * e.ewmaGapMs;
            e.gapSamples++;
        }
        e.symbols.put(frag.symIdx, frag.symbol);
        e.lastSymbolAt = now;

        if (!e.committed) {
            // §6.7: buffers only after 2 distinct symbols — except K = 1 (class javadoc).
            if (e.received() < EngineParams.REASSEMBLY_COMMIT_SYMBOLS && e.k > 1)
                return;
            e.committed = true;
            e.decoder = new FountainDecoder(e.transferId, e.objLen);
            for (Map.Entry<Integer, byte[]> s : e.symbols.entrySet())
                e.decoder.addSymbol(s.getKey(), s.getValue());
        } else if (e.rebuildMode) {
            e.decoder = rebuildDecoder(e, false); // post-CRC-fail: fresh non-suspect solve
        } else {
            e.decoder.addSymbol(frag.symIdx, frag.symbol);
        }
        if (!e.decoder.complete() && e.received() >= e.k)
            e.decoder.tryGaussianDecode(); // §6.3 RECOMMENDED fallback
        if (e.decoder.complete()) {
            byte[] object = e.decoder.object();
            if (MctakObject.crcOk(object)) {
                deliver(e, object, now);
                return;
            }
            onCrcFail(e, frag.symIdx, now);
            if (inbound.get(e.key) != e)
                return; // purged or delivered by the retry path
        }
        maybeCoverageTriggers(e, now);
    }

    /** §6.5 coverage triggers at ⌈0.5·m*⌉ and ⌈0.9·m*⌉ + the inbound progress events. */
    private void maybeCoverageTriggers(InboundTransfer e, long now) {
        int received = e.received();
        if (!e.coverage1Fired
                && received >= (int) Math.ceil(EngineParams.PROGRESS_COVERAGE_1 * e.mStar)) {
            e.coverage1Fired = true;
            surfaceProgress(e);
            scheduleProgressStatus(e, now);
        }
        if (!e.coverage2Fired
                && received >= (int) Math.ceil(EngineParams.PROGRESS_COVERAGE_2 * e.mStar)) {
            e.coverage2Fired = true;
            surfaceProgress(e);
            scheduleProgressStatus(e, now);
        }
    }

    private void surfaceProgress(InboundTransfer e) {
        e.progressSurfaced = true;
        events.onProgress(false, e.sender, e.transferId, e.received(), e.mStar, 0);
    }

    /**
     * Schedule one progress STATUS at jitter U(0, 5 s), pushed out to honor the 60-s
     * spacing, capped at 3 per transfer, cancellable by an overheard XFER_STATUS (§6.5).
     */
    private void scheduleProgressStatus(final InboundTransfer e, long now) {
        if (e.progressSent >= EngineParams.PROGRESS_MAX_PER_TRANSFER || e.pendingProgress != null)
            return;
        long spacingWait = e.progressSent == 0 ? 0
                : Math.max(0, e.lastProgressAt + EngineParams.PROGRESS_MIN_SPACING_MS - now);
        e.pendingProgress = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                e.pendingProgress = null;
                if (inbound.get(e.key) != e)
                    return;
                long fireNow = clock.nowMillis();
                XferStatus st = XferStatus.progress(e.sender, e.transferId, e.received());
                enqueueStatus(st, fireNow);
                e.progressSent++;
                e.lastProgressAt = fireNow;
            }
        }, spacingWait + uniform(EngineParams.PROGRESS_JITTER_MS));
    }

    /** §6.3 CRC-fail policy: count, keep state, retry over a different symbol subset. */
    private void onCrcFail(InboundTransfer e, int suspectIdx, long now) {
        while (true) {
            counters.increment(EngineCounter.RX_CRC_FAIL, 0);
            e.crcFails++;
            if (e.crcFails >= EngineParams.CRC_FAIL_PURGE_COUNT) {
                counters.increment(EngineCounter.RX_CRC_PURGE, 0);
                purgeEntry(e, "crc purge"); // §6.3: purge + re-admit from scratch
                return;
            }
            e.suspects.add(suspectIdx);
            e.rebuildMode = true;
            FountainDecoder d = rebuildDecoder(e, false);
            if (!d.complete()) {
                // One-shot GE over the systematic prefix only (§6.3's other example).
                FountainDecoder sys = rebuildDecoder(e, true);
                if (sys.complete()) {
                    byte[] obj = sys.object();
                    if (MctakObject.crcOk(obj)) {
                        deliver(e, obj, now);
                        return;
                    }
                }
                return; // keep collecting; next symbol re-attempts
            }
            byte[] obj = d.object();
            if (MctakObject.crcOk(obj)) {
                deliver(e, obj, now);
                return;
            }
            suspectIdx = newestNonSuspect(e); // still poisoned: widen the suspect set
            if (suspectIdx < 0)
                return;
        }
    }

    /** Fresh decoder over the retained symbols minus suspects (± coded symbols). */
    private FountainDecoder rebuildDecoder(InboundTransfer e, boolean systematicOnly) {
        FountainDecoder d = new FountainDecoder(e.transferId, e.objLen);
        for (Map.Entry<Integer, byte[]> s : e.symbols.entrySet()) {
            int idx = s.getKey();
            if (e.suspects.contains(idx))
                continue;
            if (systematicOnly && idx >= e.k)
                continue;
            d.addSymbol(idx, s.getValue());
        }
        if (!d.complete())
            d.tryGaussianDecode();
        return d;
    }

    private int newestNonSuspect(InboundTransfer e) {
        int newest = -1;
        for (int idx : e.symbols.keySet()) // arrival order; last wins
            if (!e.suspects.contains(idx))
                newest = idx;
        return newest;
    }

    /** Decode + CRC pass: delivered set, tombstone, COMPLETE twice, facade event. */
    private void deliver(InboundTransfer e, byte[] object, long now) {
        long crc = MctakObject.trailingCrc(object);
        removeEntryQuietly(e);
        boolean dup = deliveredSetHit(e.sender, crc, now);
        if (dup)
            counters.increment(EngineCounter.RX_DELIVERED_DUP, 0);
        else
            deliveredSetAdd(e.sender, crc, now);
        Tombstone ts = new Tombstone(e, crc, now);
        addTombstone(ts);
        scheduleComplete(ts);
        if (!dup) // §6.7: never dispatched twice; a dup still answers COMPLETE
            events.onObjectComplete(e.sender, e.transferId, e.content, object);
    }

    /** §6.5 COMPLETE: first copy at U(0, 3 s) (overhear-suppressible), second +3 s (never). */
    private void scheduleComplete(final Tombstone ts) {
        long jitter = uniform(EngineParams.COMPLETE_JITTER_MS);
        ts.firstCopy = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                ts.firstCopy = null;
                sendComplete(ts);
            }
        }, jitter);
        ts.secondCopy = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                ts.secondCopy = null;
                sendComplete(ts);
            }
        }, jitter + EngineParams.COMPLETE_SECOND_COPY_MS);
    }

    private void sendComplete(Tombstone ts) {
        long now = clock.nowMillis();
        ts.lastAnswerAt = now;
        enqueueStatus(XferStatus.complete(ts.sender, ts.transferId, ts.crc,
                ts.receivedAtComplete), now);
    }

    /** §6.5 tombstone re-answer: at most one COMPLETE per 10 s while symbols arrive. */
    private void maybeReanswerComplete(Tombstone ts, long now) {
        if (ts.firstCopy != null || ts.secondCopy != null)
            return; // initial copies still pending — they will answer
        if (now - ts.lastAnswerAt < EngineParams.TOMBSTONE_REANSWER_MIN_MS)
            return;
        sendComplete(ts);
    }

    private void enqueueStatus(XferStatus st, long now) {
        Header h = headers.nextHeader(Mctak.KIND_XFER_STATUS);
        selfSender = h.sender;
        boolean ok = governor.enqueue(new OutboundDatagram(PriorityClass.P0,
                Mctak.KIND_XFER_STATUS, h.datagram(st.encodeBody()), now, null));
        if (!ok)
            counters.increment(EngineCounter.TX_QUEUE_REFUSED, PriorityClass.P0.ordinal());
    }

    @Override
    public void onOverheard(int reporter, XferStatus status, long nowMillis) {
        long key = key(status.origSender, status.transferId);
        // §6.5: any overheard XFER_STATUS for the transfer suppresses a pending progress.
        InboundTransfer e = inbound.get(key);
        if (e != null && e.pendingProgress != null) {
            cancel(e.pendingProgress);
            e.pendingProgress = null;
        }
        // §6.5: an overheard matching COMPLETE cancels our own pending first copy only.
        if (status.complete()) {
            Tombstone ts = tombstones.get(key);
            if (ts != null && ts.crc == status.crcEcho && ts.firstCopy != null) {
                cancel(ts.firstCopy);
                ts.firstCopy = null;
            }
        }
    }

    // ---- receiver timers ----

    private void armIdleTimer(final InboundTransfer e, long delay) {
        e.idleTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                e.idleTimer = null;
                if (inbound.get(e.key) != e)
                    return;
                long now = clock.nowMillis();
                long idle = now - e.lastSymbolAt;
                if (idle >= EngineParams.REASSEMBLY_IDLE_TTL_MS)
                    purgeEntry(e, "idle timeout"); // §6.7 600-s idle eviction
                else
                    armIdleTimer(e, EngineParams.REASSEMBLY_IDLE_TTL_MS - idle);
            }
        }, delay);
    }

    private void armAbsTimer(final InboundTransfer e, long delay) {
        e.absTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                e.absTimer = null;
                if (inbound.get(e.key) == e)
                    purgeEntry(e, "absolute reassembly cap"); // §6.7
            }
        }, delay);
    }

    private void armStallTimer(final InboundTransfer e, long delay) {
        e.stallTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                e.stallTimer = null;
                if (inbound.get(e.key) != e)
                    return;
                long now = clock.nowMillis();
                long stall = currentTStall(e);
                long idle = now - e.lastSymbolAt;
                if (idle >= stall) { // §6.5 backstop trigger
                    scheduleProgressStatus(e, now);
                    armStallTimer(e, stall);
                } else {
                    armStallTimer(e, stall - idle);
                }
            }
        }, delay);
    }

    /** T_STALL = max(30 s, 8 × EWMA gap); gap estimate is 30 s before two symbols (§6.5). */
    private long currentTStall(InboundTransfer e) {
        double gap = e.gapSamples == 0 ? EngineParams.T_STALL_MIN_MS : e.ewmaGapMs;
        return Math.max(EngineParams.T_STALL_MIN_MS,
                (long) (EngineParams.T_STALL_GAP_MULTIPLE * gap));
    }

    // ---- receiver bookkeeping ----

    private void purgeEntry(InboundTransfer e, String reason) {
        removeEntryQuietly(e);
        // Per the EngineListener contract, failure UX only for transfers whose progress
        // was surfaced; the abandonment itself is visible through the counters.
        if (e.progressSurfaced)
            events.onInboundFailed(e.sender, e.transferId, reason);
    }

    private void removeEntryQuietly(InboundTransfer e) {
        inbound.remove(e.key);
        cancel(e.pendingProgress);
        cancel(e.stallTimer);
        cancel(e.idleTimer);
        cancel(e.absTimer);
        e.pendingProgress = null;
        e.stallTimer = null;
        e.idleTimer = null;
        e.absTimer = null;
    }

    private Tombstone tombstoneFor(long key, long now) {
        Tombstone ts = tombstones.get(key);
        if (ts == null)
            return null;
        if (now - ts.createdAt >= EngineParams.TOMBSTONE_TTL_MS) {
            removeTombstone(ts);
            return null;
        }
        return ts;
    }

    private void addTombstone(Tombstone ts) {
        while (tombstones.size() >= EngineParams.TOMBSTONE_MAX) {
            Iterator<Tombstone> it = tombstones.values().iterator();
            removeTombstone(it.next()); // oldest first (insertion order)
        }
        tombstones.put(ts.key, ts);
    }

    private void removeTombstone(Tombstone ts) {
        tombstones.remove(ts.key);
        cancel(ts.firstCopy);
        cancel(ts.secondCopy);
        ts.firstCopy = null;
        ts.secondCopy = null;
    }

    private boolean deliveredSetHit(int sender, long crc, long now) {
        Long at = deliveredSet.get(deliveredKey(sender, crc));
        if (at == null)
            return false;
        if (now - at >= EngineParams.DELIVERED_SET_TTL_MS) {
            deliveredSet.remove(deliveredKey(sender, crc));
            return false;
        }
        return true;
    }

    private void deliveredSetAdd(int sender, long crc, long now) {
        deliveredSet.put(deliveredKey(sender, crc), now);
        while (deliveredSet.size() > EngineParams.DELIVERED_SET_MAX) {
            Iterator<Long> it = deliveredSet.keySet().iterator();
            it.next();
            it.remove(); // LRU eldest (access-order map)
        }
    }

    // ---- diagnostics / lifecycle ----

    @Override
    public int outboundCount() {
        int n = 0;
        for (OutboundTransfer t : outbound.values())
            if (t.active())
                n++;
        return n;
    }

    @Override
    public int inboundCount() {
        return inbound.size();
    }

    @Override
    public void shutdown() {
        shutdown = true;
        for (OutboundTransfer t : outbound.values()) {
            cancel(t.roundTimer);
            cancel(t.starvationTimer);
            cancel(t.retireTimer);
        }
        outbound.clear();
        List<InboundTransfer> entries = new ArrayList<InboundTransfer>(inbound.values());
        for (InboundTransfer e : entries)
            removeEntryQuietly(e);
        List<Tombstone> stones = new ArrayList<Tombstone>(tombstones.values());
        for (Tombstone ts : stones)
            removeTombstone(ts);
        deliveredSet.clear();
        recentTransferIds.clear();
        cancel(p4RecheckTimer);
        p4RecheckTimer = null;
    }

    // ---- small helpers ----

    private static long key(int sender, int transferId) {
        return ((sender & 0xFFFFFFFFL) << 16) | (transferId & 0xFFFFL);
    }

    private static long deliveredKey(int sender, long crc) {
        return ((sender & 0xFFFFFFFFL) << 32) | (crc & 0xFFFFFFFFL);
    }

    /** U(0, bound) milliseconds. */
    private long uniform(long bound) {
        return (long) (random.nextDouble() * bound);
    }

    private static void cancel(Scheduler.Pending p) {
        if (p != null)
            p.cancel();
    }
}
