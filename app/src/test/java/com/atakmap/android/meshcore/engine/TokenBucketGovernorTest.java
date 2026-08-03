// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.atakmap.android.meshcore.companion.CompanionClient.Scheduler;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.Wire;

/**
 * {@link TokenBucketGovernor} against spec §8 under a fake clock/scheduler: the §8.1
 * reference-table costs (±1 ms), §8.2 duty-band selection and bucket
 * exhaustion/refill, and the §8.3 policies — strict priority, PLI skip-not-queue,
 * IDENT/WHO one-slot supersede, queue lifetimes with expiry callbacks, the 20%
 * transfer floor under P0 contention, pull-model transfer pacing, the P4 start gate,
 * and no-debit on sink refusal.
 */
public class TokenBucketGovernorTest {

    // §8.1 reference presets (both have T_sym = 4.096 ms; CR 4/5, N_PRE 8).
    private static final long BW_SF8 = 62500;
    private static final long BW_SF10 = 250000;
    private static final long FREQ_EU_G3 = 869525;  // 10% duty
    private static final long FREQ_EU_1PCT = 868500; // 1% duty

    // §8.1 table costs at SF10/250 kHz used all over: PLI 267, RECEIPT 226, FRAG 841.

    static class FakeClock implements EngineClock {
        long now = 1000;

        @Override
        public long nowMillis() {
            return now;
        }

        @Override
        public long epochSeconds() {
            return now / 1000;
        }
    }

    /** Deadline-ordered scheduler driven by {@link #advance}; advances the clock. */
    static class FakeScheduler implements Scheduler {
        class Task implements Pending {
            final Runnable runnable;
            final long deadline;
            boolean cancelled;

            Task(Runnable runnable, long deadline) {
                this.runnable = runnable;
                this.deadline = deadline;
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

        void advance(long deltaMillis) {
            long until = clock.now + deltaMillis;
            while (true) {
                Task next = null;
                for (Task t : tasks)
                    if (!t.cancelled && t.deadline <= until
                            && (next == null || t.deadline < next.deadline))
                        next = t;
                if (next == null)
                    break;
                tasks.remove(next);
                if (next.deadline > clock.now)
                    clock.now = next.deadline;
                next.runnable.run();
            }
            clock.now = until;
        }
    }

    static class FakeSink implements DatagramSink {
        boolean accept = true;
        final List<byte[]> accepted = new ArrayList<byte[]>();
        final List<Integer> channels = new ArrayList<Integer>();
        int refused;

        @Override
        public boolean send(int channelIdx, byte[] datagram) {
            if (!accept) {
                refused++;
                return false;
            }
            accepted.add(datagram);
            channels.add(channelIdx);
            return true;
        }

        int acceptedOfLength(int len) {
            int n = 0;
            for (byte[] d : accepted)
                if (d.length == len)
                    n++;
            return n;
        }
    }

    static class RecordingListener implements AirtimeGovernor.Listener {
        final List<OutboundDatagram> expired = new ArrayList<OutboundDatagram>();
        final List<Boolean> congestion = new ArrayList<Boolean>();

        @Override
        public void onExpired(OutboundDatagram d) {
            expired.add(d);
        }

        @Override
        public void onCongestion(boolean active) {
            congestion.add(Boolean.valueOf(active));
        }
    }

    static class RecordingCounters implements EngineCounter.Sink {
        final List<EngineCounter> increments = new ArrayList<EngineCounter>();

        @Override
        public void increment(EngineCounter counter, int detail) {
            increments.add(counter);
        }
    }

    static class FakeSource implements AirtimeGovernor.TransferSource {
        boolean active;
        final ArrayDeque<OutboundDatagram> frames = new ArrayDeque<OutboundDatagram>();
        final List<OutboundDatagram> sent = new ArrayList<OutboundDatagram>();
        int polls;

        @Override
        public OutboundDatagram pollFrame(long nowMillis) {
            polls++;
            return frames.pollFirst();
        }

        @Override
        public boolean transferActive() {
            return active;
        }

        @Override
        public void frameSent(OutboundDatagram d) {
            sent.add(d);
        }
    }

    private FakeClock clock;
    private FakeScheduler scheduler;
    private FakeSink sink;
    private RecordingListener listener;
    private RecordingCounters counters;
    private FakeSource source;
    private TokenBucketGovernor gov;

    @Before
    public void setUp() {
        clock = new FakeClock();
        scheduler = new FakeScheduler(clock);
        sink = new FakeSink();
        listener = new RecordingListener();
        counters = new RecordingCounters();
        source = new FakeSource();
        gov = new TokenBucketGovernor();
        gov.init(clock, scheduler, sink, listener, counters);
        gov.setChannel(3);
        gov.setTransferSource(source);
    }

    /** SELF_INFO frame with just the radio params filled in (rest zero). */
    private static SelfInfo self(long freqKhz, long bwHz, int sf, int cr) throws Exception {
        byte[] f = new byte[SelfInfo.MIN_LEN];
        f[0] = 5; // RESP_CODE_SELF_INFO
        Wire.putU32(f, 48, freqKhz);
        Wire.putU32(f, 52, bwHz);
        f[56] = (byte) sf;
        f[57] = (byte) cr;
        return SelfInfo.parse(f);
    }

    private OutboundDatagram dg(PriorityClass p, int kind, int len) {
        return new OutboundDatagram(p, kind, new byte[len], clock.now, null);
    }

    private OutboundDatagram pli() {
        return dg(PriorityClass.P2, Mctak.KIND_PLI, 28);
    }

    private OutboundDatagram receipt() {
        return dg(PriorityClass.P0, Mctak.KIND_RECEIPT, 19);
    }

    private OutboundDatagram chat() {
        return dg(PriorityClass.P1, Mctak.KIND_GEOCHAT, 60);
    }

    private void ready1pct() throws Exception {
        gov.onRadioParams(self(FREQ_EU_1PCT, BW_SF10, 10, 5)); // 1%, capacity 6000 ms
    }

    private void ready10pct() throws Exception {
        gov.onRadioParams(self(FREQ_EU_G3, BW_SF10, 10, 5)); // 10%, capacity 60000 ms
    }

    // ---- §8.1 cost model ----

    /** The six normative reference-table rows, both presets, within ±1 ms. */
    @Test
    public void referenceTableCosts() throws Exception {
        int[] bytes = { 28, 28, 60, 19, 23, 167 }; // PLI, IDENT, GEOCHAT, RECEIPT, STATUS, FRAG
        long[] sf8 = { 308, 308, 472, 267, 288, 1025 };
        long[] sf10 = { 267, 267, 390, 226, 247, 841 };
        gov.onRadioParams(self(FREQ_EU_G3, BW_SF8, 8, 5));
        for (int i = 0; i < bytes.length; i++)
            assertTrue("SF8 row " + i + ": " + gov.airtimeMillis(bytes[i]),
                    Math.abs(gov.airtimeMillis(bytes[i]) - sf8[i]) <= 1);
        gov.onRadioParams(self(FREQ_EU_G3, BW_SF10, 10, 5));
        for (int i = 0; i < bytes.length; i++)
            assertTrue("SF10 row " + i + ": " + gov.airtimeMillis(bytes[i]),
                    Math.abs(gov.airtimeMillis(bytes[i]) - sf10[i]) <= 1);
    }

    // ---- §8.2 duty bands + ETA ----

    /** Duty rate by frequency band, observed through the governor-paced ETA. */
    @Test
    public void dutyBandSelection() throws Exception {
        // FRAG = 841 ms at SF10/250 kHz; eta(1) = 841 / r.
        gov.onRadioParams(self(FREQ_EU_G3, BW_SF10, 10, 5)); // EU g3 → 10%
        assertEquals(8410, gov.etaMillisForSymbols(1));
        gov.onRadioParams(self(FREQ_EU_1PCT, BW_SF10, 10, 5)); // other 868–870 → 1%
        assertEquals(84100, gov.etaMillisForSymbols(1));
        gov.onRadioParams(self(915000, BW_SF10, 10, 5)); // US915 self-cap → 10%
        assertEquals(8410, gov.etaMillisForSymbols(1));
        gov.onRadioParams(self(433000, BW_SF10, 10, 5)); // default → 1%
        assertEquals(84100, gov.etaMillisForSymbols(1));
    }

    /** §8.3 worked example: 4 KiB CoT, R1 = 48 symbols, 1% duty → ≈ 67 min. */
    @Test
    public void etaWorkedExample() throws Exception {
        ready1pct();
        assertEquals(48 * 841 * 100, gov.etaMillisForSymbols(48)); // 4 036 800 ms ≈ 67.3 min
    }

    @Test
    public void dutyOverride() throws Exception {
        ready1pct();
        assertEquals(84100, gov.etaMillisForSymbols(1));
        gov.setDutyOverride(0.10);
        assertEquals(8410, gov.etaMillisForSymbols(1));
        gov.setDutyOverride(0); // ≤ 0 restores automatic
        assertEquals(84100, gov.etaMillisForSymbols(1));
    }

    // ---- refuse-before-params ----

    @Test
    public void closedBeforeRadioParams() {
        assertFalse(gov.enqueue(receipt()));
        assertFalse(gov.enqueue(pli()));
        assertEquals(0, gov.airtimeMillis(167));
        assertEquals(0, gov.etaMillisForSymbols(10));
        assertEquals(0.0, gov.bucketFraction(), 1e-9);
        assertFalse(gov.mayStartP4());
        assertTrue(sink.accepted.isEmpty());
    }

    // ---- §8.2 bucket exhaustion + refill, §8.3 PLI skip ----

    /**
     * PLI is sent immediately while affordable, skipped (never queued) once the bucket
     * is exhausted, and sendable again after refill. Congestion raises once on the
     * first skip and clears once refill would afford the largest datagram.
     */
    @Test
    public void bucketExhaustionPliSkipAndRefill() throws Exception {
        ready1pct(); // capacity 6000, PLI cost 267, refill 10 ms/s
        int sends = 0;
        while (gov.enqueue(pli())) {
            sends++;
            scheduler.advance(250);
            assertTrue("runaway", sends < 100);
        }
        // 6000 / (267 − 2.5 refill per iteration) → 22 sends, then a skip.
        assertEquals(22, sends);
        assertEquals(22, sink.accepted.size()); // the skipped one never reached the sink
        assertEquals(1, listener.congestion.size());
        assertEquals(Boolean.TRUE, listener.congestion.get(0));
        // More skips do not chatter the congestion edge.
        assertFalse(gov.enqueue(pli()));
        assertEquals(1, listener.congestion.size());
        // Refill until the bucket could afford a full FRAG (841): congestion clears.
        scheduler.advance(90000); // +900 ms of tokens
        assertEquals(2, listener.congestion.size());
        assertEquals(Boolean.FALSE, listener.congestion.get(1));
        assertTrue(gov.enqueue(pli()));
        assertEquals(23, sink.accepted.size());
        // The governor itself never increments counters (facade counts from returns).
        assertTrue(counters.increments.isEmpty());
    }

    /** PLI is refused outright when a higher class is backlogged (§8.2 send rule). */
    @Test
    public void pliSkippedBehindBacklog() throws Exception {
        ready10pct();
        sink.accept = false; // hold a chat in the P1 queue
        assertTrue(gov.enqueue(chat()));
        assertFalse(gov.enqueue(pli()));
        assertEquals(0, sink.accepted.size());
        assertEquals(1, listener.congestion.size()); // raised: traffic being skipped
    }

    // ---- §8.3 strict priority + pacing ----

    /** P0 drains before an earlier-enqueued P1; sink refusal debits nothing. */
    @Test
    public void strictPriorityAndNoDebitOnSinkRefusal() throws Exception {
        ready10pct();
        sink.accept = false;
        assertTrue(gov.enqueue(chat()));    // 60 B — queued first
        assertTrue(gov.enqueue(receipt())); // 19 B — higher class
        scheduler.advance(1000);
        assertEquals(0, sink.accepted.size());
        assertEquals(1.0, gov.bucketFraction(), 1e-9); // refused attempts cost nothing
        sink.accept = true;
        scheduler.advance(250);
        assertEquals(1, sink.accepted.size());
        assertEquals(19, sink.accepted.get(0).length); // P0 first despite arriving later
        scheduler.advance(250);
        assertEquals(2, sink.accepted.size());
        assertEquals(60, sink.accepted.get(1).length);
        assertEquals(3, (int) sink.channels.get(0)); // setChannel honored
    }

    /** ≥ 250 ms between frames even with tokens to burn. */
    @Test
    public void interFramePacing() throws Exception {
        ready10pct();
        assertTrue(gov.enqueue(receipt())); // sent inline at t0
        assertTrue(gov.enqueue(receipt()));
        assertTrue(gov.enqueue(receipt()));
        assertEquals(1, sink.accepted.size());
        scheduler.advance(249);
        assertEquals(1, sink.accepted.size());
        scheduler.advance(1); // t0 + 250
        assertEquals(2, sink.accepted.size());
        scheduler.advance(249);
        assertEquals(2, sink.accepted.size());
        scheduler.advance(1); // t0 + 500
        assertEquals(3, sink.accepted.size());
    }

    // ---- §8.3 queue depth + lifetimes ----

    @Test
    public void depthRefusal() throws Exception {
        ready10pct();
        sink.accept = false; // nothing drains
        for (int i = 0; i < EngineParams.QUEUE_DEPTH_P0; i++)
            assertTrue(gov.enqueue(receipt()));
        assertFalse(gov.enqueue(receipt())); // depth 8 → newcomer refused
        for (int i = 0; i < EngineParams.QUEUE_DEPTH_P1; i++)
            assertTrue(gov.enqueue(chat()));
        assertFalse(gov.enqueue(chat()));
        assertTrue(listener.congestion.contains(Boolean.TRUE));
    }

    /** P0 expires at 30 s, P1 at 60 s, each with an onExpired callback. */
    @Test
    public void queueLifetimeExpiry() throws Exception {
        ready10pct();
        sink.accept = false;
        OutboundDatagram r = receipt();
        OutboundDatagram c = chat();
        assertTrue(gov.enqueue(r));
        assertTrue(gov.enqueue(c));
        scheduler.advance(EngineParams.QUEUE_LIFETIME_P0_MS);
        assertEquals(1, listener.expired.size());
        assertSame(r, listener.expired.get(0));
        scheduler.advance(EngineParams.QUEUE_LIFETIME_P1_MS - EngineParams.QUEUE_LIFETIME_P0_MS);
        assertEquals(2, listener.expired.size());
        assertSame(c, listener.expired.get(1));
        assertEquals(0, sink.accepted.size());
        sink.accept = true;
        scheduler.advance(5000);
        assertEquals(0, sink.accepted.size()); // expired entries are gone, not resent
    }

    /** IDENT/WHO: one slot each, newer silently supersedes (no onExpired). */
    @Test
    public void identWhoSlotSupersede() throws Exception {
        ready10pct();
        sink.accept = false;
        OutboundDatagram ident1 = dg(PriorityClass.P2, Mctak.KIND_IDENT, 28);
        OutboundDatagram ident2 = dg(PriorityClass.P2, Mctak.KIND_IDENT, 30);
        OutboundDatagram who = dg(PriorityClass.P2, Mctak.KIND_WHO, 14);
        assertTrue(gov.enqueue(ident1));
        assertTrue(gov.enqueue(who));
        assertTrue(gov.enqueue(ident2)); // replaces ident1 silently
        assertTrue(listener.expired.isEmpty());
        sink.accept = true;
        scheduler.advance(600);
        assertEquals(2, sink.accepted.size());
        assertSame(ident2.datagram, sink.accepted.get(0)); // older slot (ident line) first
        assertSame(who.datagram, sink.accepted.get(1));
        // ident1 was superseded, never sent, never expired.
        for (byte[] d : sink.accepted)
            assertNotEquals(ident1.datagram, d);
    }

    @Test
    public void identWhoSlotExpiry() throws Exception {
        ready10pct();
        sink.accept = false;
        OutboundDatagram who = dg(PriorityClass.P2, Mctak.KIND_WHO, 14);
        assertTrue(gov.enqueue(who));
        scheduler.advance(EngineParams.QUEUE_LIFETIME_IDENT_WHO_MS);
        assertEquals(1, listener.expired.size());
        assertSame(who, listener.expired.get(0));
    }

    // ---- transfer pull model ----

    /** Frames are pulled while affordable, pause on exhaustion, resume on refill. */
    @Test
    public void transferPullPausesOnEmptyBucketAndResumes() throws Exception {
        ready1pct(); // capacity 6000, FRAG 841, refill 10 ms/s
        source.active = true;
        for (int i = 0; i < 10; i++)
            source.frames.add(dg(PriorityClass.P3, Mctak.KIND_FRAG, 167));
        gov.notifyTransferWork();
        scheduler.advance(2500);
        // Sends at 0, 250, …, 1500: 7 frames, then the pool (≈128 ms) is exhausted.
        assertEquals(7, source.sent.size());
        assertEquals(7, sink.acceptedOfLength(167));
        scheduler.advance(80000); // pool reaches 841 after ≈ 71 s → exactly one more
        assertEquals(8, source.sent.size());
        assertEquals(2, source.frames.size()); // pausing is free — frames stay unpulled
    }

    /** A sink-refused pulled frame is retained and re-offered, not re-polled or lost. */
    @Test
    public void pulledFrameRetainedAcrossSinkRefusal() throws Exception {
        ready10pct();
        source.active = true;
        source.frames.add(dg(PriorityClass.P3, Mctak.KIND_FRAG, 167));
        sink.accept = false;
        gov.notifyTransferWork();
        scheduler.advance(10);
        assertEquals(1, source.polls); // pulled once
        assertTrue(source.sent.isEmpty()); // not counted as sent
        assertTrue(sink.refused > 0);
        scheduler.advance(2000);
        assertEquals(1, source.polls); // retries re-offer the held frame, no re-poll
        double before = gov.bucketFraction();
        assertEquals(1.0, before, 1e-9); // nothing debited
        sink.accept = true;
        scheduler.advance(300);
        assertEquals(1, source.sent.size());
        assertEquals(1, sink.acceptedOfLength(167));
        assertTrue(gov.bucketFraction() < 1.0); // debited exactly on acceptance
    }

    /**
     * §8.3 transfer floor: with the bucket drained and a continuous P0 stream, FRAGs
     * still flow at ≈ 20% of the refill (reserve-funded) while P0 takes the rest —
     * pure strict priority would starve the transfer entirely.
     */
    @Test
    public void transferFloorUnderP0Contention() throws Exception {
        ready10pct(); // refill 100 ms/s; FRAG 841; RECEIPT 226
        source.active = true;
        for (int i = 0; i < 400; i++)
            source.frames.add(dg(PriorityClass.P3, Mctak.KIND_FRAG, 167));
        gov.notifyTransferWork();
        scheduler.advance(20000); // burn the initial 60 s bucket down (~73 frames)
        int fragsAfterBurn = sink.acceptedOfLength(167);
        int receiptsBefore = sink.acceptedOfLength(19);
        assertEquals(0, receiptsBefore);
        // 300 s of contention: keep the P0 queue fed every 250 ms.
        for (int t = 0; t < 1200; t++) {
            gov.enqueue(receipt()); // depth refusals are fine — queue stays full
            scheduler.advance(250);
        }
        int frags = sink.acceptedOfLength(167) - fragsAfterBurn;
        int receipts = sink.acceptedOfLength(19);
        // Reserve share: 300 s × 20 ms/s = 6000 ms → ≈ 7 FRAGs (841 each).
        assertTrue("frags=" + frags, frags >= 5 && frags <= 10);
        // Main share: 300 s × 80 ms/s = 24000 ms → ≈ 106 receipts (226 each).
        assertTrue("receipts=" + receipts, receipts >= 80);
        // Airtime split ≈ 20/80.
        double fragAir = frags * 841.0;
        double totalAir = fragAir + receipts * 226.0;
        assertTrue("floor share " + fragAir / totalAir,
                fragAir / totalAir > 0.10 && fragAir / totalAir < 0.40);
        // No receipt waited past its 30 s lifetime.
        assertTrue(listener.expired.isEmpty());
    }

    /** Idle transfer (pollFrame → null) arms no poll loop; notifyTransferWork resumes. */
    @Test
    public void idleTransferDoesNotPoll() throws Exception {
        ready10pct();
        source.active = true; // active but between rounds: no frames
        gov.notifyTransferWork();
        scheduler.advance(50);
        int pollsAfterFirst = source.polls;
        assertEquals(1, pollsAfterFirst);
        scheduler.advance(10000); // no timer-driven re-polling
        assertEquals(pollsAfterFirst, source.polls);
        source.frames.add(dg(PriorityClass.P3, Mctak.KIND_FRAG, 167));
        gov.notifyTransferWork();
        scheduler.advance(10);
        assertEquals(1, source.sent.size());
    }

    // ---- §8.3 P4 start gate ----

    @Test
    public void p4StartGate() throws Exception {
        ready1pct(); // capacity 6000
        assertTrue(gov.mayStartP4()); // full bucket
        source.active = true;
        for (int i = 0; i < 4; i++)
            source.frames.add(dg(PriorityClass.P3, Mctak.KIND_FRAG, 167));
        gov.notifyTransferWork();
        scheduler.advance(1200); // 4 × 841 spent → ≈ 2640 < 50% of 6000
        assertEquals(4, source.sent.size());
        assertFalse(gov.mayStartP4());
    }

    // ---- misc contract ----

    @Test(expected = IllegalArgumentException.class)
    public void transferPrioritiesAreNeverEnqueued() throws Exception {
        ready10pct();
        gov.enqueue(dg(PriorityClass.P3, Mctak.KIND_FRAG, 167));
    }

    @Test
    public void shutdownStopsEverything() throws Exception {
        ready10pct();
        sink.accept = false;
        assertTrue(gov.enqueue(receipt()));
        gov.shutdown();
        sink.accept = true;
        scheduler.advance(120000);
        assertEquals(0, sink.accepted.size());
        assertFalse(gov.enqueue(receipt()));
        assertTrue(listener.expired.isEmpty()); // dropped state, no late callbacks
    }
}
