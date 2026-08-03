// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Before;
import org.junit.Test;

import com.atakmap.android.meshcore.companion.CompanionClient;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.mctak.FountainEncoder;
import com.atakmap.android.meshcore.mctak.FountainMath;
import com.atakmap.android.meshcore.mctak.Frag;
import com.atakmap.android.meshcore.mctak.Header;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.MctakObject;
import com.atakmap.android.meshcore.mctak.MctakParseException;
import com.atakmap.android.meshcore.mctak.XferStatus;

/**
 * {@link FountainTransferEngine}: the §6.4 sender FSM and the §6.2/§6.5/§6.7 receiver,
 * including a full sender↔receiver loop over a deterministic lossy channel at 0/30/50%
 * loss, the K=1 tiny-object path, tombstone/delivered-set dedup, cap rejection and
 * progress-aware eviction, CRC-poisoning recovery, schedule exhaustion with the late
 * COMPLETE flip, manual re-send, and the starvation guard.
 */
public class FountainTransferEngineTest {

    private static final int SENDER_A = 0xAAAA5555;
    private static final int SENDER_B = 0xBBBB7777;
    private static final int SENDER_C = 0xCCCC9999;
    private static final int CONTENT = Mctak.CONTENT_COT_XML;

    // ---- fakes ----

    static class FakeClock implements EngineClock {
        long now = 1_000_000;

        @Override
        public long nowMillis() {
            return now;
        }

        @Override
        public long epochSeconds() {
            return 1_800_000_000L;
        }
    }

    /** Time-ordered task queue driven by the tests. */
    static class FakeScheduler implements CompanionClient.Scheduler {
        class Task implements Pending {
            final Runnable runnable;
            final long dueAt;
            boolean cancelled;

            Task(Runnable runnable, long dueAt) {
                this.runnable = runnable;
                this.dueAt = dueAt;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        }

        final FakeClock clock;
        final List<Task> tasks = new ArrayList<Task>();

        FakeScheduler(FakeClock clock) {
            this.clock = clock;
        }

        @Override
        public Pending schedule(Runnable task, long delayMillis) {
            Task t = new Task(task, clock.now + delayMillis);
            tasks.add(t);
            return t;
        }

        Task popNextDue(long upTo) {
            Task best = null;
            for (Task t : tasks)
                if (!t.cancelled && t.dueAt <= upTo && (best == null || t.dueAt < best.dueAt))
                    best = t;
            if (best != null)
                tasks.remove(best);
            return best;
        }

        /** Advance the clock to {@code target}, firing every due task in time order. */
        void runUntil(long target) {
            for (Task t = popNextDue(target); t != null; t = popNextDue(target)) {
                clock.now = Math.max(clock.now, t.dueAt);
                t.runnable.run();
            }
            clock.now = target;
        }
    }

    /** Records enqueued P0 datagrams; never paces; configurable ETA basis and P4 gate. */
    static class FakeGovernor implements AirtimeGovernor {
        final List<OutboundDatagram> enqueued = new ArrayList<OutboundDatagram>();
        long etaPerSymbolMs = 1000;
        boolean p4Allowed = true;
        boolean refuseEnqueue;

        List<OutboundDatagram> drain() {
            List<OutboundDatagram> out = new ArrayList<OutboundDatagram>(enqueued);
            enqueued.clear();
            return out;
        }

        @Override
        public void init(EngineClock clock, CompanionClient.Scheduler scheduler,
                DatagramSink sink, Listener listener, EngineCounter.Sink counters) {
        }

        @Override
        public void setTransferSource(TransferSource source) {
        }

        @Override
        public void setChannel(int channelIdx) {
        }

        @Override
        public void onRadioParams(SelfInfo self) {
        }

        @Override
        public void setDutyOverride(double dutyFraction) {
        }

        @Override
        public boolean enqueue(OutboundDatagram d) {
            if (refuseEnqueue)
                return false;
            enqueued.add(d);
            return true;
        }

        @Override
        public void notifyTransferWork() {
        }

        @Override
        public boolean mayStartP4() {
            return p4Allowed;
        }

        @Override
        public long etaMillisForSymbols(int symbolCount) {
            return symbolCount * etaPerSymbolMs;
        }

        @Override
        public long airtimeMillis(int datagramBytes) {
            return etaPerSymbolMs;
        }

        @Override
        public double bucketFraction() {
            return 1.0;
        }

        @Override
        public void shutdown() {
        }
    }

    static class FakeHeaders implements HeaderSource {
        final int sender;
        int seq;

        FakeHeaders(int sender) {
            this.sender = sender;
        }

        @Override
        public Header nextHeader(int kind) {
            return new Header(kind, sender, seq++);
        }
    }

    static class RecordingEvents implements TransferEngine.Events {
        final List<byte[]> objects = new ArrayList<byte[]>();
        final List<Integer> objectSenders = new ArrayList<Integer>();
        final List<Integer> objectTransferIds = new ArrayList<Integer>();
        final List<Integer> objectContents = new ArrayList<Integer>();
        final List<Integer> outDelivered = new ArrayList<Integer>();
        final List<Object> outDeliveredTags = new ArrayList<Object>();
        final List<String> outFailed = new ArrayList<String>();
        final List<String> inFailed = new ArrayList<String>();
        int progressEvents;

        @Override
        public void onObjectComplete(int sender, int transferId, int content, byte[] object) {
            objects.add(object);
            objectSenders.add(sender);
            objectTransferIds.add(transferId);
            objectContents.add(content);
        }

        @Override
        public void onOutboundDelivered(int transferId, Object tag) {
            outDelivered.add(transferId);
            outDeliveredTags.add(tag);
        }

        @Override
        public void onOutboundFailed(int transferId, Object tag, String reason) {
            outFailed.add(reason);
        }

        @Override
        public void onInboundFailed(int sender, int transferId, String reason) {
            inFailed.add(reason);
        }

        @Override
        public void onProgress(boolean outbound, int sender, int transferId, int have,
                int goal, long etaMillis) {
            progressEvents++;
        }
    }

    static class Counters implements EngineCounter.Sink {
        final Map<EngineCounter, Integer> counts = new HashMap<EngineCounter, Integer>();

        @Override
        public void increment(EngineCounter counter, int detail) {
            Integer n = counts.get(counter);
            counts.put(counter, n == null ? 1 : n + 1);
        }

        int of(EngineCounter c) {
            Integer n = counts.get(c);
            return n == null ? 0 : n;
        }
    }

    // ---- shared fixture ----

    private FakeClock clock;
    private FakeScheduler scheduler;
    private FakeGovernor govA, govB;
    private RecordingEvents eventsA, eventsB;
    private Counters countersA, countersB;
    private FountainTransferEngine sender, receiver;

    @Before
    public void setUp() {
        clock = new FakeClock();
        scheduler = new FakeScheduler(clock);
        govA = new FakeGovernor();
        govB = new FakeGovernor();
        // Governor-paced ETA far above T_ROUND (like real duty-cycle pacing) so the
        // starvation guard does not race the round timers.
        govA.etaPerSymbolMs = 30_000;
        govB.etaPerSymbolMs = 30_000;
        eventsA = new RecordingEvents();
        eventsB = new RecordingEvents();
        countersA = new Counters();
        countersB = new Counters();
        sender = new FountainTransferEngine(new Random(11));
        sender.init(clock, scheduler, govA, new FakeHeaders(SENDER_A), eventsA, countersA);
        receiver = new FountainTransferEngine(new Random(22));
        receiver.init(clock, scheduler, govB, new FakeHeaders(SENDER_B), eventsB, countersB);
    }

    private static byte[] payload(int len, int seed) {
        byte[] p = new byte[len];
        new Random(seed).nextBytes(p);
        return p;
    }

    private static byte[] object(int payloadLen, int seed) {
        return MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, payload(payloadLen, seed));
    }

    /** Route one pulled FRAG datagram into the receiver like the facade would. */
    private void fragToReceiver(OutboundDatagram d) throws MctakParseException {
        Header h = Header.parse(d.datagram);
        assertEquals(Mctak.KIND_FRAG, h.kind);
        Frag f = Frag.decodeBody(Header.body(d.datagram));
        f.validate(h.enc());
        receiver.onFrag(h.sender, f, clock.now);
    }

    /** Route one receiver-enqueued XFER_STATUS back into the sender. */
    private void statusToSender(OutboundDatagram d) throws MctakParseException {
        Header h = Header.parse(d.datagram);
        assertEquals(Mctak.KIND_XFER_STATUS, h.kind);
        XferStatus st = XferStatus.decodeBody(Header.body(d.datagram));
        if (st.origSender == SENDER_A)
            sender.onFeedback(h.sender, st, clock.now);
        else
            sender.onOverheard(h.sender, st, clock.now);
    }

    /** Lossy channel loop: pull frames, exchange datagrams, fire timers in time order. */
    private int runLoop(double lossRate, long lossSeed, long maxSimMillis) throws Exception {
        Random loss = new Random(lossSeed);
        int polled = 0;
        long deadline = clock.now + maxSimMillis;
        polled += exchange(loss, lossRate);
        while (sender.outboundCount() > 0) {
            FakeScheduler.Task t = scheduler.popNextDue(deadline);
            if (t == null)
                break;
            clock.now = Math.max(clock.now, t.dueAt);
            t.runnable.run();
            polled += exchange(loss, lossRate);
        }
        return polled;
    }

    private int exchange(Random loss, double lossRate) throws Exception {
        int polled = 0;
        boolean moved = true;
        while (moved) {
            moved = false;
            OutboundDatagram d;
            while ((d = sender.pollFrame(clock.now)) != null) {
                moved = true;
                polled++;
                sender.frameSent(d);
                if (loss.nextDouble() >= lossRate)
                    fragToReceiver(d);
            }
            for (OutboundDatagram s : govB.drain()) {
                moved = true;
                if (loss.nextDouble() >= lossRate)
                    statusToSender(s);
            }
        }
        return polled;
    }

    private int startTransfer(byte[] object) {
        int id = sender.allocateTransferId(clock.now);
        sender.startOutbound(id, CONTENT, object, PriorityClass.P3, 0, "tag-" + id, clock.now);
        return id;
    }

    // ---- sender↔receiver loop ----

    @Test
    public void loopDeliversAtZeroLoss() throws Exception {
        byte[] obj = object(2000, 1); // K = 14
        int k = FountainMath.kFor(obj.length);
        int id = startTransfer(obj);
        int polled = runLoop(0.0, 1, 600_000);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(obj, eventsB.objects.get(0));
        assertEquals(SENDER_A, (int) eventsB.objectSenders.get(0));
        assertEquals(id, (int) eventsB.objectTransferIds.get(0));
        assertEquals(CONTENT, (int) eventsB.objectContents.get(0));
        assertEquals(1, eventsA.outDelivered.size());
        assertEquals(id, (int) eventsA.outDelivered.get(0));
        assertEquals("tag-" + id, eventsA.outDeliveredTags.get(0));
        assertTrue(eventsA.outFailed.isEmpty());
        // At zero loss the whole of round 1 goes out, nothing more.
        assertEquals(FountainMath.r1(k), polled);
        assertEquals(0, sender.outboundCount());
        assertEquals(0, receiver.inboundCount());
    }

    @Test
    public void loopDeliversAt30PercentLoss() throws Exception {
        byte[] obj = object(4096, 2); // K = 28, m* = 38, R1/R2/R3 = 48/80/114
        int k = FountainMath.kFor(obj.length);
        startTransfer(obj);
        int polled = runLoop(0.30, 2, 3_600_000);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(obj, eventsB.objects.get(0));
        assertEquals(1, eventsA.outDelivered.size());
        assertTrue("expected within R2, polled " + polled, polled <= FountainMath.r2(k));
    }

    @Test
    public void loopDeliversAt50PercentLoss() throws Exception {
        byte[] obj = object(4096, 3);
        int k = FountainMath.kFor(obj.length);
        startTransfer(obj);
        // Loss seed chosen so the §13.3 expectation (completion inside R2) holds AND the
        // §6.4 step-4 path runs: the round-1 progress report (received 30) tunes the
        // round-2 batch down to 13 symbols instead of the silent 32.
        int polled = runLoop(0.50, 4, 3_600_000);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(obj, eventsB.objects.get(0));
        assertEquals(1, eventsA.outDelivered.size());
        // §13.3 expectation: completion inside R2 at 50% symbol loss.
        assertTrue("expected within R2, polled " + polled, polled <= FountainMath.r2(k));
        // Hard bound regardless of anything: R3 + ceil(0.5 m*).
        assertTrue(polled <= FountainMath.symIdxBound(k));
    }

    // ---- K = 1 tiny-object path (§13.1 / §6.3 K=1 rules) ----

    @Test
    public void k1DeliversFromSingleCodedSymbol() throws Exception {
        byte[] obj = object(40, 4); // objLen 45, K = 1, R1 = 3
        FountainEncoder enc = new FountainEncoder(0x0101, obj);
        // Drop the systematic symbol and the first repeat; only sym_idx 2 arrives.
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 2), clock.now);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(obj, eventsB.objects.get(0));
        assertEquals(0, receiver.inboundCount()); // committed and completed immediately
    }

    @Test
    public void k1FullLoopSendsR1EqualsThree() throws Exception {
        byte[] obj = object(40, 5);
        int id = startTransfer(obj);
        int polled = runLoop(0.0, 5, 600_000);
        assertEquals(3, polled); // K=1: m*=2, R1=3 — the §6 loss-protection repeats
        assertEquals(1, eventsB.objects.size());
        assertEquals(1, eventsA.outDelivered.size());
        assertEquals(id, (int) eventsA.outDelivered.get(0));
    }

    // ---- tombstones, COMPLETE dedup, delivered set ----

    @Test
    public void tombstoneAbsorbsLateSymbolsAndReanswersComplete() throws Exception {
        byte[] obj = object(200, 6); // K = 2
        FountainEncoder enc = new FountainEncoder(0x0202, obj);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 1), clock.now);
        assertEquals(1, eventsB.objects.size());
        assertEquals(0, receiver.inboundCount());
        // Both COMPLETE copies fire (second never suppressed).
        scheduler.runUntil(clock.now + 10_000);
        assertEquals(2, govB.enqueued.size());
        for (OutboundDatagram d : govB.enqueued) {
            XferStatus st = XferStatus.decodeBody(Header.body(d.datagram));
            assertTrue(st.complete());
            assertEquals(MctakObject.trailingCrc(obj), st.crcEcho);
            assertEquals(SENDER_A, st.origSender);
        }
        govB.drain();
        // A late symbol inside the re-answer dead time: absorbed, no COMPLETE.
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 2), clock.now);
        assertEquals(1, countersB.of(EngineCounter.RX_TOMBSTONE_HIT));
        assertEquals(0, govB.enqueued.size());
        // After the 10-s dead time a late symbol earns one re-answer.
        scheduler.runUntil(clock.now + EngineParams.TOMBSTONE_REANSWER_MIN_MS);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 3), clock.now);
        assertEquals(1, govB.enqueued.size());
        assertTrue(XferStatus.decodeBody(Header.body(govB.enqueued.get(0).datagram)).complete());
        // And immediately after: rate-limited again.
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 4), clock.now);
        assertEquals(1, govB.enqueued.size());
        // No duplicate delivery happened anywhere along the way.
        assertEquals(1, eventsB.objects.size());
    }

    @Test
    public void deliveredSetBlocksRedispatchUnderFreshTransferId() throws Exception {
        byte[] obj = object(200, 7); // K = 2
        FountainEncoder enc1 = new FountainEncoder(0x0303, obj);
        receiver.onFrag(SENDER_A, enc1.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, enc1.frag(CONTENT, 1), clock.now);
        assertEquals(1, eventsB.objects.size());
        // Same object, new transfer_id (fresh transfer, tombstone does not match).
        FountainEncoder enc2 = new FountainEncoder(0x0404, obj);
        receiver.onFrag(SENDER_A, enc2.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, enc2.frag(CONTENT, 1), clock.now);
        assertEquals(1, eventsB.objects.size()); // never dispatched twice (§6.7)
        assertEquals(1, countersB.of(EngineCounter.RX_DELIVERED_DUP));
        // But the duplicate still answers COMPLETE.
        scheduler.runUntil(clock.now + 10_000);
        int completes = 0;
        for (OutboundDatagram d : govB.drain())
            if (XferStatus.decodeBody(Header.body(d.datagram)).complete())
                completes++;
        assertEquals(4, completes); // two per delivery
    }

    // ---- §6.7 caps: reject-not-evict + progress-aware eviction ----

    @Test
    public void globalCapRejectsEqualProgressNewcomer() throws Exception {
        byte[] obj = object(512, 8); // K = 4: no transfer completes from one symbol
        for (int i = 0; i < EngineParams.REASSEMBLY_MAX_GLOBAL; i++) {
            FountainEncoder enc = new FountainEncoder(0x1000 + i, obj);
            receiver.onFrag(0x01000000 + i, enc.frag(CONTENT, 0), clock.now);
        }
        assertEquals(8, receiver.inboundCount());
        // Ninth sender, same K: newcomer progress equals the field — reject, not evict.
        receiver.onFrag(SENDER_C, new FountainEncoder(0x2000, obj).frag(CONTENT, 0), clock.now);
        assertEquals(8, receiver.inboundCount());
        assertEquals(1, countersB.of(EngineCounter.RX_TRANSFER_REJECTED_CAP));
    }

    @Test
    public void globalCapEvictsStrictlyLowerProgressForNewcomer() throws Exception {
        byte[] big = object(512, 9); // K = 4, m* = 6: progress 1/6 with one symbol
        for (int i = 0; i < EngineParams.REASSEMBLY_MAX_GLOBAL; i++) {
            FountainEncoder enc = new FountainEncoder(0x1100 + i, big);
            receiver.onFrag(0x02000000 + i, enc.frag(CONTENT, 0), clock.now);
        }
        // K=1 newcomer: progress 1/2 > 1/6 — evicts one victim, then decodes instantly.
        byte[] tiny = object(40, 10);
        receiver.onFrag(SENDER_C, new FountainEncoder(0x2100, tiny).frag(CONTENT, 0), clock.now);
        assertEquals(7, receiver.inboundCount());
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(tiny, eventsB.objects.get(0));
        assertEquals(0, countersB.of(EngineCounter.RX_TRANSFER_REJECTED_CAP));
    }

    @Test
    public void perSenderCapRejectsThirdTransfer() throws Exception {
        byte[] obj = object(512, 11); // K = 4
        receiver.onFrag(SENDER_A, new FountainEncoder(0x1201, obj).frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, new FountainEncoder(0x1202, obj).frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, new FountainEncoder(0x1203, obj).frag(CONTENT, 0), clock.now);
        assertEquals(2, receiver.inboundCount());
        assertEquals(1, countersB.of(EngineCounter.RX_TRANSFER_REJECTED_CAP));
    }

    // ---- §6.3 CRC-fail policy ----

    /** A coded sym_idx whose neighbor set contains block {@code target} (poison vector). */
    private static int forgeableIdx(int transferId, int k, int target, int skip) {
        for (int idx = k; idx < FountainMath.symIdxBound(k); idx++) {
            if (idx == skip)
                continue;
            boolean hasTarget = false;
            for (int n : FountainEncoder.neighbors(transferId, idx, k))
                hasTarget |= n == target;
            if (hasTarget)
                return idx;
        }
        throw new AssertionError("no forgeable coded symbol found");
    }

    @Test
    public void crcPoisonedSolveRecoversByExcludingSuspect() throws Exception {
        byte[] obj = object(512, 12); // K = 4
        int tid = 0x0505;
        FountainEncoder enc = new FountainEncoder(tid, obj);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 1), clock.now);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 2), clock.now);
        // Forged symbol reducing onto block 3: solves the decode with garbage.
        int forgedIdx = forgeableIdx(tid, 4, 3, -1);
        receiver.onFrag(SENDER_A,
                new Frag(tid, CONTENT, obj.length, 4, forgedIdx, payload(149, 99)), clock.now);
        assertEquals(1, countersB.of(EngineCounter.RX_CRC_FAIL));
        assertEquals(0, eventsB.objects.size()); // did not act on the forged solve
        assertEquals(1, receiver.inboundCount()); // did not tombstone, kept collecting
        // The genuine block 3 arrives; the suspect is excluded and the solve is clean.
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 3), clock.now);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(obj, eventsB.objects.get(0));
        assertEquals(0, countersB.of(EngineCounter.RX_CRC_PURGE));
    }

    @Test
    public void threeCrcFailuresPurgeThenReadmitFromScratch() throws Exception {
        byte[] obj = object(512, 13); // K = 4
        int tid = 0x0606;
        FountainEncoder enc = new FountainEncoder(tid, obj);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 1), clock.now);
        receiver.onFrag(SENDER_A, enc.frag(CONTENT, 2), clock.now);
        int f1 = forgeableIdx(tid, 4, 3, -1);
        int f2 = forgeableIdx(tid, 4, 3, f1);
        int f3 = -1;
        for (int idx = 4; idx < FountainMath.symIdxBound(4); idx++) {
            if (idx == f1 || idx == f2)
                continue;
            for (int n : FountainEncoder.neighbors(tid, idx, 4))
                if (n == 3)
                    f3 = f3 < 0 ? idx : f3;
        }
        assertTrue(f3 > 0);
        receiver.onFrag(SENDER_A, new Frag(tid, CONTENT, obj.length, 4, f1, payload(149, 91)),
                clock.now);
        receiver.onFrag(SENDER_A, new Frag(tid, CONTENT, obj.length, 4, f2, payload(149, 92)),
                clock.now);
        receiver.onFrag(SENDER_A, new Frag(tid, CONTENT, obj.length, 4, f3, payload(149, 93)),
                clock.now);
        assertEquals(3, countersB.of(EngineCounter.RX_CRC_FAIL));
        assertEquals(1, countersB.of(EngineCounter.RX_CRC_PURGE));
        assertEquals(0, receiver.inboundCount()); // purged
        assertEquals(0, eventsB.objects.size());
        // Re-admit from scratch: the genuine systematic prefix now decodes cleanly.
        for (int i = 0; i < 4; i++)
            receiver.onFrag(SENDER_A, enc.frag(CONTENT, i), clock.now);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(obj, eventsB.objects.get(0));
    }

    // ---- §6.2 param pinning / transfer_id reuse ----

    @Test
    public void threeConsistentMismatchesResetAsReuse() throws Exception {
        byte[] objOld = object(512, 14);  // K = 4
        byte[] objNew = object(700, 15);  // K = 5 — different pinned params
        int tid = 0x0707;
        FountainEncoder oldEnc = new FountainEncoder(tid, objOld);
        FountainEncoder newEnc = new FountainEncoder(tid, objNew);
        receiver.onFrag(SENDER_A, oldEnc.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 1), clock.now);
        assertEquals(2, countersB.of(EngineCounter.RX_FRAG_PARAM_MISMATCH));
        assertEquals(0, countersB.of(EngineCounter.RX_TRANSFER_REUSE_RESET));
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 2), clock.now);
        assertEquals(1, countersB.of(EngineCounter.RX_TRANSFER_REUSE_RESET));
        // The reused id was purged and re-admitted with the new params; finish it.
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 0), clock.now);
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 1), clock.now);
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 3), clock.now);
        receiver.onFrag(SENDER_A, newEnc.frag(CONTENT, 4), clock.now);
        assertEquals(1, eventsB.objects.size());
        assertArrayEquals(objNew, eventsB.objects.get(0));
    }

    // ---- §6.4 schedule exhaustion, late COMPLETE, re-send, starvation ----

    @Test
    public void silenceWalksFixedScheduleThenAbortsAtR3() throws Exception {
        byte[] obj = object(512, 16); // K = 4: R1/R2/R3 = 8/13/18
        int id = startTransfer(obj);
        int polled = runLoop(1.0, 16, 3_600_000); // 100% loss: pure silence
        assertEquals(FountainMath.r3(4), polled); // hard cap without the R4 gate
        assertEquals(1, eventsA.outFailed.size());
        assertTrue(eventsA.outFailed.get(0).contains("unconfirmed"));
        assertEquals(0, eventsA.outDelivered.size());
        assertEquals(0, sender.outboundCount());
        // §6.4 post-abort window: a matching late COMPLETE flips the UX to delivered.
        sender.onFeedback(SENDER_B, XferStatus.complete(SENDER_A, id,
                MctakObject.trailingCrc(obj), 6), clock.now);
        assertEquals(1, eventsA.outDelivered.size());
        assertEquals(1, countersA.of(EngineCounter.TX_LATE_COMPLETE));
        // A second COMPLETE is ignored.
        sender.onFeedback(SENDER_B, XferStatus.complete(SENDER_A, id,
                MctakObject.trailingCrc(obj), 6), clock.now);
        assertEquals(1, eventsA.outDelivered.size());
    }

    @Test
    public void progressDuringRound3EarnsR4Extra() throws Exception {
        byte[] obj = object(512, 17); // K = 4: m* = 6, R3 = 18, extra = 3, bound = 21
        int id = startTransfer(obj);
        Random loss = new Random(17);
        // Walk silently through R1 and R2 (drop everything on the floor).
        exchange(loss, 1.0);
        scheduler.runUntil(clock.now + EngineParams.T_ROUND_MS + 1);
        exchange(loss, 1.0);
        scheduler.runUntil(clock.now + EngineParams.T_ROUND_MS + 1);
        int polled = exchange(loss, 1.0); // round 3 batch
        assertEquals(FountainMath.r3(4) - FountainMath.r2(4), polled);
        // A progress report lands during round 3: earns the R4 gate.
        sender.onFeedback(SENDER_B, XferStatus.progress(SENDER_A, id, 3), clock.now);
        scheduler.runUntil(clock.now + EngineParams.T_ROUND_MS + 1);
        polled = exchange(loss, 1.0);
        assertEquals(FountainMath.r4Extra(4), polled); // the earned extra, and no more
        scheduler.runUntil(clock.now + EngineParams.T_ROUND_MS + 1);
        assertEquals(0, exchange(loss, 1.0));
        assertEquals(1, eventsA.outFailed.size()); // still unconfirmed → abort
    }

    @Test
    public void resendReusesTransferIdAndDelivers() throws Exception {
        byte[] obj = object(512, 18);
        int id = startTransfer(obj);
        runLoop(1.0, 18, 3_600_000); // exhaust: abort
        assertEquals(1, eventsA.outFailed.size());
        assertFalse(sender.resendOutbound(id + 1, clock.now)); // unknown id
        assertTrue(sender.resendOutbound(id, clock.now));
        runLoop(0.0, 18, 3_600_000);
        assertEquals(1, eventsA.outDelivered.size());
        assertEquals(id, (int) eventsA.outDelivered.get(0)); // same transfer_id (§6.4)
        assertEquals(1, eventsB.objects.size());
    }

    @Test
    public void starvationGuardAbortsAtTwiceStartEta() {
        byte[] obj = object(512, 19); // K = 4, R1 = 8 → start ETA 8 s at 1 s/symbol
        startTransfer(obj);
        // The governor never pulls a single frame; rounds never complete.
        long guard = EngineParams.STARVATION_ETA_MULTIPLE * 8 * govA.etaPerSymbolMs;
        scheduler.runUntil(clock.now + guard - 1);
        assertTrue(eventsA.outFailed.isEmpty());
        scheduler.runUntil(clock.now + 2);
        assertEquals(1, eventsA.outFailed.size());
        assertTrue(eventsA.outFailed.get(0).contains("starved"));
        assertEquals(0, sender.outboundCount());
    }

    // ---- §6.5 progress STATUS: coverage triggers and overhear suppression ----

    @Test
    public void coverageTriggerSendsProgressAndOverhearSuppresses() throws Exception {
        byte[] obj = object(4096, 20); // K = 28, m* = 38: first coverage point at 19
        int tid1 = 0x0808;
        FountainEncoder enc1 = new FountainEncoder(tid1, obj);
        for (int i = 0; i < 19; i++)
            receiver.onFrag(SENDER_A, enc1.frag(CONTENT, i), clock.now);
        assertEquals(0, govB.enqueued.size()); // still inside the jitter window
        scheduler.runUntil(clock.now + EngineParams.PROGRESS_JITTER_MS + 1);
        assertEquals(1, govB.enqueued.size());
        XferStatus st = XferStatus.decodeBody(Header.body(govB.enqueued.get(0).datagram));
        assertFalse(st.complete());
        assertEquals(19, st.received);
        assertEquals(SENDER_A, st.origSender);
        govB.drain();
        // Same coverage crossing on a second transfer, but an overheard XFER_STATUS for
        // that transfer lands inside the jitter window: our STATUS is suppressed (§6.5).
        int tid2 = 0x0909;
        FountainEncoder enc2 = new FountainEncoder(tid2, obj);
        for (int i = 0; i < 19; i++)
            receiver.onFrag(SENDER_A, enc2.frag(CONTENT, i), clock.now);
        receiver.onOverheard(SENDER_C, XferStatus.progress(SENDER_A, tid2, 12), clock.now);
        scheduler.runUntil(clock.now + EngineParams.PROGRESS_JITTER_MS + 1);
        assertEquals(0, govB.enqueued.size());
    }

    // ---- §6.7 idle eviction ----

    @Test
    public void idleEntryIsEvictedAfterTtl() throws Exception {
        byte[] obj = object(512, 21);
        receiver.onFrag(SENDER_A, new FountainEncoder(0x0909, obj).frag(CONTENT, 0), clock.now);
        assertEquals(1, receiver.inboundCount());
        scheduler.runUntil(clock.now + EngineParams.REASSEMBLY_IDLE_TTL_MS + 1);
        assertEquals(0, receiver.inboundCount());
        assertTrue(eventsB.inFailed.isEmpty()); // progress was never surfaced
    }

    // ---- transfer_id allocation ----

    @Test
    public void allocateTransferIdIsNonzeroAndFresh() {
        int a = sender.allocateTransferId(clock.now);
        int b = sender.allocateTransferId(clock.now);
        assertTrue(a >= 1 && a <= 0xFFFF);
        assertTrue(b >= 1 && b <= 0xFFFF);
        assertNotEquals(a, b); // both inside the §6.2 non-reuse window
    }

    // ---- shutdown ----

    @Test
    public void shutdownDropsAllStateAndStopsPolling() throws Exception {
        byte[] obj = object(512, 22);
        startTransfer(obj);
        receiver.onFrag(SENDER_A, new FountainEncoder(0x0A0A, obj).frag(CONTENT, 0), clock.now);
        sender.shutdown();
        receiver.shutdown();
        assertEquals(0, sender.outboundCount());
        assertEquals(0, receiver.inboundCount());
        assertNull(sender.pollFrame(clock.now));
        scheduler.runUntil(clock.now + 7_200_000); // no timer may fire into callbacks
        assertTrue(eventsA.outFailed.isEmpty());
        assertTrue(eventsB.inFailed.isEmpty());
    }
}
