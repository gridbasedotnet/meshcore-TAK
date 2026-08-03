// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import com.atakmap.android.meshcore.companion.CompanionClient.Scheduler;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.mctak.Mctak;

/**
 * {@link AirtimeGovernor} implementation: the spec §8 cost model, token bucket, and
 * priority queues.
 *
 * <b>§8.1 cost model</b> — LoRa airtime of one own transmission, computed from the
 * SELF_INFO radio params with {@code PL = datagram_len + MESH_OVERHEAD} (13 B), explicit
 * header, CRC on, {@code N_PRE = 8}, {@code DE = 1} iff {@code T_sym ≥ 16.4 ms}. The
 * reference-table rows of §8.1 are governor-normative; {@code TokenBucketGovernorTest}
 * pins them to ±1 ms.
 *
 * <b>§8.2 token bucket</b> — tokens are milliseconds of airtime; refill is
 * {@code duty × elapsed} (computed lazily from {@link EngineClock#nowMillis}), capacity
 * {@code clamp(600·duty s, 5 s, 60 s)}. The duty rate comes from {@code freq_khz}
 * (EU g3 sub-band 10%, other 868–870 MHz 1%, US915 self-cap 10%, default 1%) unless
 * {@link #setDutyOverride} is set. The bucket starts <em>full</em> on the first
 * {@link #onRadioParams} (engine-local decision: a just-connected node may spend its
 * burst allowance immediately; duty limits are averages).
 *
 * <b>§8.3 queues and drain</b> — strict priority P0 → P1 → P2 with:
 * <ul>
 * <li>P0/P1: FIFO queues (depth 8, lifetimes 30/60 s; expiry →
 *     {@link Listener#onExpired}); a newcomer at depth is refused.</li>
 * <li>P2 PLI: never queued — sent inside {@link #enqueue} iff no P0/P1 backlog, tokens
 *     cover the cost, pacing allows, and the sink accepts; anything else is a skip
 *     (return false; the facade counts TX_PLI_SKIPPED).</li>
 * <li>P2 IDENT/WHO: one slot each; a newer entry silently supersedes the queued one
 *     (no {@link Listener#onExpired}); lifetime 60 s.</li>
 * <li>P3/P4: never enqueued — frames are pulled from the {@link TransferSource} when
 *     affordable. The 20% transfer floor is a reserve sub-bucket: while a transfer is
 *     active, 20% of every refill accrues to the reserve (capped at
 *     {@code max(cost(MAX_DATAGRAM), 20% of capacity)}, overflow returning to the main
 *     bucket) and only transfer frames may spend it, reserve first. When the reserve
 *     alone covers a frame, that frame is sent <em>ahead</em> of P0–P2 — this is §8.3's
 *     one exception to strict priority and is what makes the floor a guarantee rather
 *     than an accident of queue timing. With no P0–P2 work pending, transfer frames
 *     spend reserve + main (full rate). When no transfer is active the reserve drains
 *     back into the main bucket.</li>
 * </ul>
 * One datagram per drain pass; successive passes are ≥ {@link Mctak#PACING_MIN_MS}
 * apart (§2). A {@link DatagramSink#send} returning false never debits tokens: queued
 * entries stay queued, a pulled transfer frame is held and re-offered before the source
 * is polled again.
 *
 * <b>Congestion (§8.3 icon)</b> — edge-triggered: raised when traffic is refused or
 * expired for lack of airtime (PLI token/backlog skip, queue-depth refusal, lifetime
 * expiry); cleared once the P0–P2 backlog is empty and the bucket could afford the
 * largest datagram ({@code MAX_DATAGRAM}) — i.e. nothing would currently be skipped.
 *
 * <b>Counters</b> — this class increments none itself: every drop is surfaced either as
 * an {@link #enqueue} false return or a {@link Listener#onExpired} callback, and the
 * facade charges the counter (TX_PLI_SKIPPED / TX_QUEUE_REFUSED / TX_QUEUE_EXPIRED) so
 * nothing is double-counted. The {@link EngineCounter.Sink} from {@link #init} is
 * retained for future governor-local counters.
 *
 * Threading: all methods and all scheduler tasks run under the engine lock (the facade
 * passes a lock-wrapping scheduler); no internal locking. Listener/source callbacks may
 * re-enter this class; a nested drain is coalesced into the outer one.
 */
public final class TokenBucketGovernor implements AirtimeGovernor {

    /** Floor for scheduled ticks so a zero/negative computed delay cannot busy-loop. */
    private static final long MIN_TICK_MS = 1;

    private EngineClock clock;
    private Scheduler scheduler;
    private DatagramSink sink;
    private Listener listener;
    /** Unused today (see class javadoc); kept for future governor-local counters. */
    private EngineCounter.Sink counters;
    private TransferSource transferSource;

    private int channelIdx;
    private boolean shutdown;

    // ---- §8.1 cost model (valid once haveParams) ----
    private boolean haveParams;
    private double tSymMs;
    private int sf;
    private int crIndex;              // 1..4 (CR 4/5 .. 4/8)
    private boolean lowDataRate;      // DE
    private double dutyAuto = EngineParams.DUTY_DEFAULT;
    private double dutyOverride;      // ≤ 0 = automatic

    // ---- §8.2 bucket + §8.3 transfer reserve ----
    private double tokens;
    private double reserveTokens;
    private double capacityMs;
    private double reserveCapMs;
    private long lastRefillMillis;

    // ---- §8.3 queues ----
    private final ArrayDeque<OutboundDatagram> p0Queue = new ArrayDeque<OutboundDatagram>();
    private final ArrayDeque<OutboundDatagram> p1Queue = new ArrayDeque<OutboundDatagram>();
    private OutboundDatagram identSlot;
    private OutboundDatagram whoSlot;
    /** A pulled transfer frame the sink refused; re-offered before the next poll. */
    private OutboundDatagram pendingTransferFrame;

    // ---- drain machinery ----
    private Scheduler.Pending drainTimer;
    private long drainDeadline;
    private long lastSendAtMillis = Long.MIN_VALUE / 4; // pacing satisfied before 1st send
    private boolean inDrain;
    private boolean sinkRefusedThisPass;
    private boolean transferPolledEmpty;
    private boolean congested;

    @Override
    public void init(EngineClock clock, Scheduler scheduler, DatagramSink sink,
            Listener listener, EngineCounter.Sink counters) {
        this.clock = clock;
        this.scheduler = scheduler;
        this.sink = sink;
        this.listener = listener;
        this.counters = counters;
        this.lastRefillMillis = clock.nowMillis();
    }

    @Override
    public void setTransferSource(TransferSource source) {
        this.transferSource = source;
    }

    @Override
    public void setChannel(int channelIdx) {
        this.channelIdx = channelIdx;
    }

    @Override
    public void onRadioParams(SelfInfo self) {
        long now = clock.nowMillis();
        if (haveParams)
            refill(now); // settle accrual at the old rate before switching
        if (self.bwHz <= 0 || self.sf < 5 || self.sf > 12)
            return; // unusable radio params — stay closed rather than compute garbage
        boolean first = !haveParams;
        tSymMs = Math.pow(2, self.sf) * 1000.0 / self.bwHz;
        sf = self.sf;
        lowDataRate = tSymMs >= 16.4;
        crIndex = normalizeCr(self.cr);
        dutyAuto = dutyForFreq(self.freqKhz);
        haveParams = true;
        recomputeCapacity();
        if (first) {
            tokens = capacityMs;
            reserveTokens = 0;
            lastRefillMillis = now;
        }
        drain();
    }

    @Override
    public void setDutyOverride(double dutyFraction) {
        long now = clock.nowMillis();
        if (haveParams)
            refill(now);
        this.dutyOverride = dutyFraction;
        if (haveParams) {
            recomputeCapacity();
            drain();
        }
    }

    @Override
    public boolean enqueue(OutboundDatagram d) {
        if (shutdown || !haveParams)
            return false;
        long now = clock.nowMillis();
        refill(now);
        fireExpired(collectExpired(now)); // free depth slots before the depth check
        switch (d.priority) {
            case P0:
                return offerQueue(p0Queue, EngineParams.QUEUE_DEPTH_P0, d);
            case P1:
                return offerQueue(p1Queue, EngineParams.QUEUE_DEPTH_P1, d);
            case P2:
                switch (d.kind) {
                    case Mctak.KIND_PLI:
                        return sendPliNow(d, now);
                    case Mctak.KIND_IDENT:
                        identSlot = d; // newer silently supersedes (§8.3)
                        drain();
                        return true;
                    case Mctak.KIND_WHO:
                        whoSlot = d;
                        drain();
                        return true;
                    default:
                        throw new IllegalArgumentException("unexpected P2 kind " + d.kind);
                }
            default:
                throw new IllegalArgumentException(
                        d.priority + " is pulled via TransferSource, never enqueued");
        }
    }

    @Override
    public void notifyTransferWork() {
        if (shutdown || scheduler == null)
            return;
        scheduleDrain(0, clock.nowMillis());
    }

    @Override
    public boolean mayStartP4() {
        if (!haveParams)
            return false;
        refill(clock.nowMillis());
        return tokens > EngineParams.P4_START_MIN_BUCKET * capacityMs;
    }

    @Override
    public long etaMillisForSymbols(int symbolCount) {
        if (!haveParams)
            return 0;
        return Math.round(symbolCount * airtimeMillis(Mctak.MAX_DATAGRAM) / dutyRate());
    }

    @Override
    public long airtimeMillis(int datagramBytes) {
        if (!haveParams)
            return 0;
        int pl = datagramBytes + EngineParams.MESH_OVERHEAD_BYTES;
        int de = lowDataRate ? 1 : 0;
        int num = 8 * pl - 4 * sf + 28 + 16;
        int den = 4 * (sf - 2 * de);
        long paySymbols = (long) Math.ceil(num / (double) den) * (crIndex + 4);
        long nPay = 8 + Math.max(paySymbols, 0);
        return Math.round((EngineParams.LORA_N_PRE + 4.25) * tSymMs + nPay * tSymMs);
    }

    @Override
    public double bucketFraction() {
        if (!haveParams)
            return 0;
        refill(clock.nowMillis());
        return Math.min(1.0, tokens / capacityMs);
    }

    @Override
    public void shutdown() {
        shutdown = true;
        if (drainTimer != null) {
            drainTimer.cancel();
            drainTimer = null;
        }
        p0Queue.clear();
        p1Queue.clear();
        identSlot = null;
        whoSlot = null;
        pendingTransferFrame = null;
    }

    // ---- §8.2 duty / cost derivation ----

    private double dutyRate() {
        return dutyOverride > 0 ? dutyOverride : dutyAuto;
    }

    private static double dutyForFreq(long freqKhz) {
        if (freqKhz >= EngineParams.EU_G3_LOW_KHZ && freqKhz <= EngineParams.EU_G3_HIGH_KHZ)
            return EngineParams.DUTY_EU_G3;
        if (freqKhz >= EngineParams.EU_868_LOW_KHZ && freqKhz <= EngineParams.EU_868_HIGH_KHZ)
            return EngineParams.DUTY_EU_868;
        if (freqKhz >= EngineParams.US_915_LOW_KHZ && freqKhz <= EngineParams.US_915_HIGH_KHZ)
            return EngineParams.DUTY_US_915_SELF_CAP;
        return EngineParams.DUTY_DEFAULT;
    }

    /** SELF_INFO carries the denominator (5..8 for 4/5..4/8); the formula wants 1..4. */
    private static int normalizeCr(int cr) {
        int idx = cr >= 5 ? cr - 4 : cr;
        return Math.max(1, Math.min(4, idx));
    }

    private void recomputeCapacity() {
        double r = dutyRate();
        capacityMs = Math.max(EngineParams.BUCKET_CAPACITY_MIN_MS,
                Math.min(EngineParams.BUCKET_CAPACITY_MAX_MS,
                        EngineParams.BUCKET_CAPACITY_FACTOR_MS * r));
        reserveCapMs = Math.max((double) airtimeMillis(Mctak.MAX_DATAGRAM),
                EngineParams.TRANSFER_REFILL_FLOOR * capacityMs);
        if (tokens > capacityMs)
            tokens = capacityMs;
        if (reserveTokens > reserveCapMs) {
            tokens = Math.min(capacityMs, tokens + (reserveTokens - reserveCapMs));
            reserveTokens = reserveCapMs;
        }
    }

    /** Lazy continuous refill; splits 20% to the transfer reserve while one is active. */
    private void refill(long now) {
        long dt = now - lastRefillMillis;
        if (dt <= 0)
            return;
        lastRefillMillis = now;
        if (!haveParams)
            return;
        double r = dutyRate();
        if (transferSource != null && transferSource.transferActive()) {
            reserveTokens += EngineParams.TRANSFER_REFILL_FLOOR * r * dt;
            if (reserveTokens > reserveCapMs) {
                tokens += reserveTokens - reserveCapMs; // earmark overflow is not wasted
                reserveTokens = reserveCapMs;
            }
            tokens += (1 - EngineParams.TRANSFER_REFILL_FLOOR) * r * dt;
        } else {
            tokens += reserveTokens + r * dt; // no transfer: reserve returns to the pool
            reserveTokens = 0;
        }
        if (tokens > capacityMs)
            tokens = capacityMs;
    }

    // ---- enqueue helpers ----

    private boolean offerQueue(ArrayDeque<OutboundDatagram> q, int depth, OutboundDatagram d) {
        if (q.size() >= depth) {
            raiseCongestion();
            drain();
            return false;
        }
        q.addLast(d);
        drain();
        return true;
    }

    /** §8.3 PLI skip-not-queue: send inside the call or refuse; never held. */
    private boolean sendPliNow(OutboundDatagram d, long now) {
        long cost = airtimeMillis(d.datagram.length);
        if (!p0Queue.isEmpty() || !p1Queue.isEmpty() || tokens < cost) {
            raiseCongestion(); // skipped for airtime — §8.3 congestion icon
            drain();
            return false;
        }
        if (now - lastSendAtMillis < Mctak.PACING_MIN_MS || !sink.send(channelIdx, d.datagram)) {
            drain(); // pacing/transport skip: not an airtime-shortage signal
            return false;
        }
        tokens -= cost;
        lastSendAtMillis = now;
        drain();
        return true;
    }

    // ---- drain ----

    private void drain() {
        if (shutdown || inDrain)
            return;
        inDrain = true;
        try {
            long now = clock.nowMillis();
            refill(now);
            sinkRefusedThisPass = false;
            transferPolledEmpty = false;
            List<OutboundDatagram> expired = collectExpired(now);
            if (haveParams)
                attemptSend(now);
            fireExpired(expired);
            maybeClearCongestion();
            scheduleNext(now);
        } finally {
            inDrain = false;
        }
    }

    /** At most one datagram per pass; pacing spaces the passes. */
    private void attemptSend(long now) {
        if (now - lastSendAtMillis < Mctak.PACING_MIN_MS)
            return;
        // §8.3 floor exception: a reserve-funded transfer frame goes ahead of P0–P2.
        if (trySendTransferFrame(now, true))
            return;
        OutboundDatagram head = peekHighest();
        if (head != null) {
            long cost = airtimeMillis(head.datagram.length);
            if (tokens >= cost) {
                if (sink.send(channelIdx, head.datagram)) {
                    removeQueued(head);
                    tokens -= cost;
                    lastSendAtMillis = now;
                } else {
                    sinkRefusedThisPass = true; // no debit; entry stays queued
                }
            }
            return; // strict priority: an unaffordable head blocks lower classes' main tokens
        }
        trySendTransferFrame(now, false); // no P0–P2 work: transfer may spend the full pool
    }

    /**
     * Offer one transfer frame, funded by the reserve (plus the main bucket unless
     * {@code reserveOnly}). Reserve is debited first. A fresh poll requires affordability
     * of a full-size FRAG (interface contract); a sink-refused frame is retained and
     * re-offered before the source is polled again.
     *
     * @return true if a send happened or was attempted and refused (pass consumed).
     */
    private boolean trySendTransferFrame(long now, boolean reserveOnly) {
        if (transferSource == null)
            return false;
        double avail = reserveTokens + (reserveOnly ? 0 : tokens);
        OutboundDatagram frame = pendingTransferFrame;
        if (frame == null) {
            if (!transferSource.transferActive()
                    || avail < airtimeMillis(Mctak.MAX_DATAGRAM))
                return false;
            frame = transferSource.pollFrame(now);
            if (frame == null) {
                transferPolledEmpty = true; // between rounds: wait for notifyTransferWork
                return false;
            }
            pendingTransferFrame = frame;
        }
        long cost = airtimeMillis(frame.datagram.length);
        if (avail < cost)
            return false;
        if (!sink.send(channelIdx, frame.datagram)) {
            sinkRefusedThisPass = true;
            return true;
        }
        double fromReserve = Math.min(reserveTokens, (double) cost);
        reserveTokens -= fromReserve;
        tokens -= cost - fromReserve;
        pendingTransferFrame = null;
        lastSendAtMillis = now;
        transferSource.frameSent(frame);
        return true;
    }

    // ---- queue bookkeeping ----

    /** Drain order within the queued classes: P0, P1, then the older of IDENT/WHO. */
    private OutboundDatagram peekHighest() {
        if (!p0Queue.isEmpty())
            return p0Queue.peekFirst();
        if (!p1Queue.isEmpty())
            return p1Queue.peekFirst();
        if (identSlot != null && (whoSlot == null
                || identSlot.enqueuedAtMillis <= whoSlot.enqueuedAtMillis))
            return identSlot;
        return whoSlot;
    }

    private void removeQueued(OutboundDatagram d) {
        if (d == identSlot)
            identSlot = null;
        else if (d == whoSlot)
            whoSlot = null;
        else if (p0Queue.peekFirst() == d)
            p0Queue.pollFirst();
        else if (p1Queue.peekFirst() == d)
            p1Queue.pollFirst();
    }

    private List<OutboundDatagram> collectExpired(long now) {
        List<OutboundDatagram> out = new ArrayList<OutboundDatagram>();
        expireDeque(p0Queue, EngineParams.QUEUE_LIFETIME_P0_MS, now, out);
        expireDeque(p1Queue, EngineParams.QUEUE_LIFETIME_P1_MS, now, out);
        if (identSlot != null && now - identSlot.enqueuedAtMillis
                >= EngineParams.QUEUE_LIFETIME_IDENT_WHO_MS) {
            out.add(identSlot);
            identSlot = null;
        }
        if (whoSlot != null && now - whoSlot.enqueuedAtMillis
                >= EngineParams.QUEUE_LIFETIME_IDENT_WHO_MS) {
            out.add(whoSlot);
            whoSlot = null;
        }
        return out;
    }

    private static void expireDeque(ArrayDeque<OutboundDatagram> q, long lifetimeMs, long now,
            List<OutboundDatagram> out) {
        while (!q.isEmpty() && now - q.peekFirst().enqueuedAtMillis >= lifetimeMs)
            out.add(q.pollFirst());
    }

    /** Callbacks after all state mutation (they may re-enter; nested drains coalesce). */
    private void fireExpired(List<OutboundDatagram> expired) {
        if (expired.isEmpty())
            return;
        raiseCongestion(); // aged out unaffordable — §8.3 icon
        for (int i = 0; i < expired.size(); i++)
            listener.onExpired(expired.get(i));
    }

    // ---- congestion edge ----

    private void raiseCongestion() {
        if (!congested) {
            congested = true;
            listener.onCongestion(true);
        }
    }

    private void maybeClearCongestion() {
        if (congested && haveParams && peekHighest() == null
                && tokens >= airtimeMillis(Mctak.MAX_DATAGRAM)) {
            congested = false;
            listener.onCongestion(false);
        }
    }

    // ---- scheduling ----

    private void scheduleNext(long now) {
        long delay = Long.MAX_VALUE;
        delay = Math.min(delay,
                expiryDelay(p0Queue.peekFirst(), EngineParams.QUEUE_LIFETIME_P0_MS, now));
        delay = Math.min(delay,
                expiryDelay(p1Queue.peekFirst(), EngineParams.QUEUE_LIFETIME_P1_MS, now));
        delay = Math.min(delay,
                expiryDelay(identSlot, EngineParams.QUEUE_LIFETIME_IDENT_WHO_MS, now));
        delay = Math.min(delay,
                expiryDelay(whoSlot, EngineParams.QUEUE_LIFETIME_IDENT_WHO_MS, now));
        if (haveParams) {
            OutboundDatagram head = peekHighest();
            boolean transferWork = pendingTransferFrame != null
                    || (transferSource != null && transferSource.transferActive()
                            && !transferPolledEmpty);
            if (head != null || transferWork) {
                long pacingWait = lastSendAtMillis + Mctak.PACING_MIN_MS - now;
                if (pacingWait > 0) {
                    delay = Math.min(delay, pacingWait);
                } else if (sinkRefusedThisPass) {
                    delay = Math.min(delay, Mctak.PACING_MIN_MS); // transport retry
                } else {
                    if (head != null)
                        delay = Math.min(delay,
                                mainAffordWait(airtimeMillis(head.datagram.length)));
                    if (transferWork)
                        delay = Math.min(delay, transferAffordWait(head != null));
                }
            }
            if (congested && head == null) // wake to clear the icon once refilled
                delay = Math.min(delay, mainAffordWait(airtimeMillis(Mctak.MAX_DATAGRAM)));
        }
        if (delay != Long.MAX_VALUE)
            scheduleDrain(delay, now);
    }

    private static long expiryDelay(OutboundDatagram d, long lifetimeMs, long now) {
        if (d == null)
            return Long.MAX_VALUE;
        return Math.max(0, d.enqueuedAtMillis + lifetimeMs - now);
    }

    /** Estimated wait until the main bucket can afford {@code cost}. */
    private long mainAffordWait(long cost) {
        double deficit = cost - tokens;
        if (deficit <= 0)
            return 0;
        boolean active = transferSource != null && transferSource.transferActive();
        double rate = dutyRate() * (active ? 1 - EngineParams.TRANSFER_REFILL_FLOOR : 1);
        if (rate <= 0)
            return Long.MAX_VALUE;
        return (long) Math.ceil(deficit / rate);
    }

    /** Estimated wait until the transfer share can afford its next frame. */
    private long transferAffordWait(boolean headPresent) {
        long cost = pendingTransferFrame != null
                ? airtimeMillis(pendingTransferFrame.datagram.length)
                : airtimeMillis(Mctak.MAX_DATAGRAM);
        double avail = reserveTokens + (headPresent ? 0 : tokens);
        double deficit = cost - avail;
        if (deficit <= 0)
            return 0;
        boolean active = transferSource != null && transferSource.transferActive();
        double r = dutyRate();
        double rate;
        if (active)
            rate = EngineParams.TRANSFER_REFILL_FLOOR * r
                    + (headPresent ? 0 : (1 - EngineParams.TRANSFER_REFILL_FLOOR) * r);
        else
            rate = headPresent ? 0 : r;
        if (rate <= 0)
            return Long.MAX_VALUE;
        return (long) Math.ceil(deficit / rate);
    }

    /** Single pending timer; an earlier request replaces a later one. */
    private void scheduleDrain(long delayMillis, long now) {
        if (shutdown)
            return;
        long delay = Math.max(delayMillis, MIN_TICK_MS);
        long deadline = now + delay;
        if (drainTimer != null && drainDeadline <= deadline)
            return;
        if (drainTimer != null)
            drainTimer.cancel();
        drainDeadline = deadline;
        drainTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                drainTimer = null;
                drain();
            }
        }, delay);
    }
}
