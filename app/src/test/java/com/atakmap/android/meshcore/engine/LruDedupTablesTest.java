// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.Before;
import org.junit.Test;

import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.Who;

/**
 * {@link LruDedupTables} against the spec: §9.1/§9.3 LRU + TTL behavior (flood collapse
 * vs deliberate re-send), the §5.1 window rules verbatim (reorder drop, 3-drop resync,
 * 3600-s idle forget), §5.4 IDENT caching and atak_uid re-keying, §5.5 establishment,
 * WHO requester limits and responder reply policy, and the §5.3 once-gate. Time is a
 * plain long the test advances; jitter comes from a scripted {@link Random}.
 */
public class LruDedupTablesTest {

    /** Records every counter increment. */
    static class CounterRecorder implements EngineCounter.Sink {
        final List<EngineCounter> counters = new ArrayList<EngineCounter>();

        @Override
        public void increment(EngineCounter counter, int detail) {
            counters.add(counter);
        }

        int count(EngineCounter c) {
            int n = 0;
            for (EngineCounter e : counters)
                if (e == c)
                    n++;
            return n;
        }
    }

    /** {@code nextDouble()} replays a script (last value repeats). */
    static class ScriptedRandom extends Random {
        private final double[] values;
        private int i;

        ScriptedRandom(double... values) {
            this.values = values;
        }

        @Override
        public double nextDouble() {
            return values[Math.min(i++, values.length - 1)];
        }
    }

    private static final int SENDER_A = 0xDEADBEEF;
    private static final int SENDER_B = 0x12345678;
    private static final long T0 = 1000000L;

    private CounterRecorder counters;
    private LruDedupTables tables;

    @Before
    public void setUp() {
        counters = new CounterRecorder();
        tables = new LruDedupTables(new ScriptedRandom(0.5));
        tables.init(counters);
    }

    // ---- §9.1 seen-cache ----

    @Test
    public void seenCacheCollapsesFloodCopiesButPassesFreshSeq() {
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 100, T0));
        // Mesh flood copies carry the same seq → collapse.
        assertTrue(tables.checkAndMarkSeen(SENDER_A, 100, T0 + 1000));
        assertTrue(tables.checkAndMarkSeen(SENDER_A, 100, T0 + 2000));
        // A deliberate re-send carries a fresh seq → passes (§9.1).
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 101, T0 + 3000));
        // Same seq from a different sender is a different key.
        assertFalse(tables.checkAndMarkSeen(SENDER_B, 100, T0 + 4000));
    }

    @Test
    public void seenCacheEntryExpiresAfterTtl() {
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 100, T0));
        long justBefore = T0 + EngineParams.SEEN_CACHE_TTL_MS - 1;
        assertTrue(tables.checkAndMarkSeen(SENDER_A, 100, justBefore));
        long atTtl = T0 + EngineParams.SEEN_CACHE_TTL_MS;
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 100, atTtl));
    }

    @Test
    public void seenCacheEvictsLruBeyondCap() {
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 0, T0));
        // Fill the cache with SEEN_CACHE_MAX more distinct keys → seq 0 is the eldest, out.
        for (int i = 1; i <= EngineParams.SEEN_CACHE_MAX; i++)
            assertFalse(tables.checkAndMarkSeen(SENDER_A, i, T0));
        assertFalse("evicted entry must read as fresh",
                tables.checkAndMarkSeen(SENDER_A, 0, T0));
        // A recently re-checked key survived (LRU, not FIFO): seq SEEN_CACHE_MAX is still in.
        assertTrue(tables.checkAndMarkSeen(SENDER_A, EngineParams.SEEN_CACHE_MAX, T0));
    }

    // ---- §5.5 establishment ----

    @Test
    public void establishmentNeedsTwoDistinctDatagrams() {
        assertFalse(tables.senderEstablished(SENDER_A, T0));
        tables.checkAndMarkSeen(SENDER_A, 1, T0);
        tables.noteTraffic(SENDER_A, T0);
        assertFalse("one datagram must not establish", tables.senderEstablished(SENDER_A, T0));
        // A flood copy of the same datagram does not advance establishment.
        tables.checkAndMarkSeen(SENDER_A, 1, T0 + 100);
        assertFalse(tables.senderEstablished(SENDER_A, T0 + 100));
        tables.checkAndMarkSeen(SENDER_A, 2, T0 + 200);
        tables.noteTraffic(SENDER_A, T0 + 200);
        assertTrue(tables.senderEstablished(SENDER_A, T0 + 200));
    }

    @Test
    public void validIdentEstablishesImmediately() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", ""), T0);
        assertTrue(tables.senderEstablished(SENDER_A, T0));
    }

    @Test
    public void establishmentForgottenAfterIdleTtl() {
        tables.checkAndMarkSeen(SENDER_A, 1, T0);
        tables.checkAndMarkSeen(SENDER_A, 2, T0);
        tables.noteTraffic(SENDER_A, T0);
        assertTrue(tables.senderEstablished(SENDER_A, T0));
        assertFalse(tables.senderEstablished(SENDER_A, T0 + EngineParams.IDENT_CACHE_TTL_MS));
    }

    // ---- §5.1 PLI window ----

    @Test
    public void pliWindowAcceptsForwardMotionAndSameSeq() {
        assertTrue(tables.acceptPli(SENDER_A, 100, T0));
        assertTrue(tables.acceptPli(SENDER_A, 101, T0));
        assertTrue(tables.acceptPli(SENDER_A, 150, T0));
        assertTrue("diff 0 is in-window", tables.acceptPli(SENDER_A, 150, T0));
        // Largest in-window jump: diff = 32767.
        assertTrue(tables.acceptPli(SENDER_A, (150 + 32767) & 0xFFFF, T0));
    }

    @Test
    public void pliWindowDropsReorderedFloodCopies() {
        assertTrue(tables.acceptPli(SENDER_A, 100, T0));
        // An older seq: diff = (99 − 100) mod 2^16 = 65535 ≥ 32768 → drop.
        assertFalse(tables.acceptPli(SENDER_A, 99, T0));
        // Exactly the half-window boundary drops too.
        assertFalse(tables.acceptPli(SENDER_A, (100 + 32768) & 0xFFFF, T0));
        // The drops did not move the window: forward motion still accepted.
        assertTrue(tables.acceptPli(SENDER_A, 101, T0));
    }

    @Test
    public void pliWindowWrapsModulo65536() {
        assertTrue(tables.acceptPli(SENDER_A, 65530, T0));
        assertTrue("wrap-around forward step", tables.acceptPli(SENDER_A, 2, T0));
        assertFalse("pre-wrap seq is now behind", tables.acceptPli(SENDER_A, 65529, T0));
    }

    @Test
    public void pliWindowResyncsAfterThreeConsecutiveDrops() {
        assertTrue(tables.acceptPli(SENDER_A, 100, T0));
        int reseeded = (100 + 40000) & 0xFFFF; // a re-seeded sender, far out the window
        assertFalse(tables.acceptPli(SENDER_A, reseeded, T0));
        assertFalse(tables.acceptPli(SENDER_A, reseeded + 1, T0));
        assertEquals(0, counters.count(EngineCounter.RX_PLI_WINDOW_RESYNC));
        // Third consecutive drop → reset to the received seq and ACCEPT (§5.1).
        assertTrue(tables.acceptPli(SENDER_A, reseeded + 2, T0));
        assertEquals(1, counters.count(EngineCounter.RX_PLI_WINDOW_RESYNC));
        // The window now runs from the re-seeded position.
        assertTrue(tables.acceptPli(SENDER_A, reseeded + 3, T0));
        assertFalse("behind the re-seeded position is out-of-window",
                tables.acceptPli(SENDER_A, (reseeded + 3 + 32768) & 0xFFFF, T0));
    }

    @Test
    public void pliWindowResyncNeedsConsecutiveDrops() {
        assertTrue(tables.acceptPli(SENDER_A, 100, T0));
        assertFalse(tables.acceptPli(SENDER_A, 50000, T0));
        assertFalse(tables.acceptPli(SENDER_A, 50001, T0));
        // An accepted PLI resets the consecutive-drop counter.
        assertTrue(tables.acceptPli(SENDER_A, 101, T0));
        assertFalse(tables.acceptPli(SENDER_A, 50002, T0));
        assertFalse(tables.acceptPli(SENDER_A, 50003, T0));
        assertEquals("2+2 non-consecutive drops must not resync",
                0, counters.count(EngineCounter.RX_PLI_WINDOW_RESYNC));
    }

    @Test
    public void pliWindowForgottenAfterIdle() {
        assertTrue(tables.acceptPli(SENDER_A, 100, T0));
        long idle = T0 + EngineParams.SEQ_WINDOW_FORGET_MS;
        // Would be a window drop, but the window was forgotten → accepted as first PLI.
        assertTrue(tables.acceptPli(SENDER_A, 99, idle));
        assertEquals("forget is not a resync", 0,
                counters.count(EngineCounter.RX_PLI_WINDOW_RESYNC));
        // And the window restarts from the new seq.
        assertFalse(tables.acceptPli(SENDER_A, 98, idle));
    }

    @Test
    public void pliWindowIdleRunsFromLastAcceptedNotLastDrop() {
        assertTrue(tables.acceptPli(SENDER_A, 100, T0));
        // A drop just before the forget deadline does not refresh the window.
        assertFalse(tables.acceptPli(SENDER_A, 50000, T0 + EngineParams.SEQ_WINDOW_FORGET_MS - 1));
        assertTrue("forget measured from last ACCEPT",
                tables.acceptPli(SENDER_A, 99, T0 + EngineParams.SEQ_WINDOW_FORGET_MS));
    }

    // ---- §9.3 content dedup + §5.3 once-gate ----

    @Test
    public void chatDedupCatchesResendWithFreshSeq() {
        // The datagrams differ in seq (pass the seen-cache) but carry the same msg_id.
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 10, T0));
        assertFalse(tables.checkAndMarkSeen(SENDER_A, 11, T0));
        assertTrue(tables.acceptChat(SENDER_A, 777, T0));
        assertFalse("app-level re-send collapses on (sender, msg_id)",
                tables.acceptChat(SENDER_A, 777, T0 + 1000));
        assertTrue("same msg_id from another sender is fresh",
                tables.acceptChat(SENDER_B, 777, T0));
        assertTrue("fresh after TTL",
                tables.acceptChat(SENDER_A, 777, T0 + EngineParams.CONTENT_DEDUP_TTL_MS));
    }

    @Test
    public void chatDedupEvictsLruBeyondCap() {
        assertTrue(tables.acceptChat(SENDER_A, 0, T0));
        for (int i = 1; i <= EngineParams.CONTENT_DEDUP_MAX; i++)
            assertTrue(tables.acceptChat(SENDER_A, i, T0));
        assertTrue("evicted msg_id reads fresh", tables.acceptChat(SENDER_A, 0, T0));
    }

    @Test
    public void receiptDedupKeyedByRtype() {
        assertTrue(tables.acceptReceipt(SENDER_A, 777, 1, T0));
        assertFalse(tables.acceptReceipt(SENDER_A, 777, 1, T0));
        assertTrue("read receipt is a distinct key from delivered",
                tables.acceptReceipt(SENDER_A, 777, 2, T0));
        assertFalse(tables.acceptReceipt(SENDER_A, 777, 2, T0));
    }

    @Test
    public void deliveredReceiptOnceGate() {
        assertTrue(tables.shouldSendDeliveredReceipt(SENDER_A, 777, T0));
        assertFalse("once per (sender, msg_id)",
                tables.shouldSendDeliveredReceipt(SENDER_A, 777, T0 + 1000));
        assertTrue(tables.shouldSendDeliveredReceipt(SENDER_A, 778, T0));
        assertTrue("re-armed after the dedup TTL",
                tables.shouldSendDeliveredReceipt(SENDER_A, 777,
                        T0 + EngineParams.CONTENT_DEDUP_TTL_MS));
    }

    // ---- §5.4 IDENT cache / re-keying ----

    @Test
    public void identCachedAndDerivedUidWithoutAtakUid() {
        DedupTables.IdentUpdate upd = tables.acceptIdent(SENDER_A, ident("ALPHA", ""), T0);
        assertEquals(Mctak.derivedUid(SENDER_A), upd.resolvedUid);
        assertNull(upd.replacedUid);
        assertFalse(upd.uidConflict);
        assertNotNull(tables.identFor(SENDER_A, T0));
        assertEquals("ALPHA", tables.identFor(SENDER_A, T0).callsign);
        assertEquals(Mctak.derivedUid(SENDER_A), tables.uidFor(SENDER_A, T0));
    }

    @Test
    public void atakUidRekeysAndReportsReplacedDerivedUid() {
        DedupTables.IdentUpdate upd =
                tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0);
        assertEquals("ANDROID-1", upd.resolvedUid);
        assertEquals(Mctak.derivedUid(SENDER_A), upd.replacedUid);
        assertFalse(upd.uidConflict);
        assertEquals("ANDROID-1", tables.uidFor(SENDER_A, T0));
        assertEquals(Integer.valueOf(SENDER_A), tables.senderForUid("ANDROID-1", T0));
    }

    @Test
    public void uidLenZeroNeverRevertsEstablishedUid() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0);
        DedupTables.IdentUpdate upd = tables.acceptIdent(SENDER_A, ident("ALPHA", ""), T0 + 1000);
        assertEquals("ANDROID-1", upd.resolvedUid);
        assertNull("no re-key happened", upd.replacedUid);
        assertEquals("ANDROID-1", tables.uidFor(SENDER_A, T0 + 1000));
    }

    @Test
    public void newAtakUidRekeysAgainAndMovesBinding() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0);
        DedupTables.IdentUpdate upd =
                tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-2"), T0 + 1000);
        assertEquals("ANDROID-2", upd.resolvedUid);
        assertEquals("ANDROID-1", upd.replacedUid);
        assertEquals(Integer.valueOf(SENDER_A), tables.senderForUid("ANDROID-2", T0 + 1000));
        assertNull("old binding released", tables.senderForUid("ANDROID-1", T0 + 1000));
    }

    @Test
    public void repeatedSameAtakUidIsNotARekey() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0);
        DedupTables.IdentUpdate upd =
                tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0 + 1000);
        assertEquals("ANDROID-1", upd.resolvedUid);
        assertNull(upd.replacedUid);
    }

    @Test
    public void crossSenderUidConflictRejected() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0);
        DedupTables.IdentUpdate upd =
                tables.acceptIdent(SENDER_B, ident("BRAVO", "ANDROID-1"), T0 + 1000);
        assertTrue(upd.uidConflict);
        assertEquals("newcomer keeps the derived uid (§5.4)",
                Mctak.derivedUid(SENDER_B), upd.resolvedUid);
        assertNull(upd.replacedUid);
        assertEquals("binding stays with the original sender",
                Integer.valueOf(SENDER_A), tables.senderForUid("ANDROID-1", T0 + 1000));
        // The conflicting IDENT's other fields are still cached.
        assertEquals("BRAVO", tables.identFor(SENDER_B, T0 + 1000).callsign);
    }

    @Test
    public void identExpiresFromLastTrafficAndFreesBinding() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", "ANDROID-1"), T0);
        long fresh = T0 + EngineParams.IDENT_CACHE_TTL_MS - 1;
        assertNotNull(tables.identFor(SENDER_A, fresh));
        long expired = T0 + EngineParams.IDENT_CACHE_TTL_MS;
        assertNull(tables.identFor(SENDER_A, expired));
        assertEquals(Mctak.derivedUid(SENDER_A), tables.uidFor(SENDER_A, expired));
        assertNull(tables.senderForUid("ANDROID-1", expired));
        // The lapsed uid can now be claimed by another sender without conflict.
        DedupTables.IdentUpdate upd =
                tables.acceptIdent(SENDER_B, ident("BRAVO", "ANDROID-1"), expired);
        assertFalse(upd.uidConflict);
        assertEquals("ANDROID-1", upd.resolvedUid);
    }

    @Test
    public void identTtlRunsFromLastTrafficNotLastIdent() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", ""), T0);
        // Any traffic keeps the cache alive (§5.4: TTL since the sender's last traffic).
        long later = T0 + EngineParams.IDENT_CACHE_TTL_MS - 1000;
        tables.noteTraffic(SENDER_A, later);
        assertNotNull(tables.identFor(SENDER_A, later + EngineParams.IDENT_CACHE_TTL_MS - 1));
        assertNull(tables.identFor(SENDER_A, later + EngineParams.IDENT_CACHE_TTL_MS));
    }

    @Test
    public void identCacheEvictsLruBeyond256() {
        tables.acceptIdent(0, ident("N0", ""), T0);
        for (int s = 1; s <= EngineParams.IDENT_CACHE_MAX; s++)
            tables.acceptIdent(s, ident("N" + s, ""), T0);
        assertNull("eldest evicted at cap", tables.identFor(0, T0));
        assertNotNull(tables.identFor(EngineParams.IDENT_CACHE_MAX, T0));
        assertEquals(EngineParams.IDENT_CACHE_MAX, tables.knownPeerCount(T0));
    }

    @Test
    public void knownPeerCountCountsUnexpiredIdentsOnly() {
        assertEquals(0, tables.knownPeerCount(T0));
        tables.acceptIdent(SENDER_A, ident("ALPHA", ""), T0);
        tables.acceptIdent(SENDER_B, ident("BRAVO", ""), T0);
        tables.noteTraffic(0x42, T0); // traffic without IDENT is not a known peer
        assertEquals(2, tables.knownPeerCount(T0));
        assertEquals(0, tables.knownPeerCount(T0 + EngineParams.IDENT_CACHE_TTL_MS));
    }

    // ---- §5.5 WHO requester limits ----

    @Test
    public void whoAggregateLimitAppliesAcrossTargets() {
        assertTrue(tables.allowWhoRequest(SENDER_A, T0));
        assertFalse("aggregate 30 s cap", tables.allowWhoRequest(SENDER_B, T0 + 1000));
        assertTrue(tables.allowWhoRequest(SENDER_B, T0 + EngineParams.WHO_AGGREGATE_MS));
    }

    @Test
    public void whoPerTargetLimit() {
        assertTrue(tables.allowWhoRequest(SENDER_A, T0));
        long t1 = T0 + EngineParams.WHO_AGGREGATE_MS;
        assertFalse("same target inside 120 s", tables.allowWhoRequest(SENDER_A, t1));
        long t2 = T0 + EngineParams.WHO_PER_TARGET_MS;
        assertTrue(tables.allowWhoRequest(SENDER_A, t2));
    }

    @Test
    public void whoBroadcastLimit() {
        assertTrue(tables.allowWhoRequest(Who.TARGET_ALL, T0));
        long t1 = T0 + EngineParams.WHO_AGGREGATE_MS;
        assertFalse("broadcast inside 600 s", tables.allowWhoRequest(Who.TARGET_ALL, t1));
        assertTrue("targeted WHO unaffected by the broadcast limit",
                tables.allowWhoRequest(SENDER_A, t1));
        assertTrue(tables.allowWhoRequest(Who.TARGET_ALL,
                T0 + EngineParams.WHO_BROADCAST_MS));
    }

    @Test
    public void whoRefusalDoesNotMarkTheLimiters() {
        assertTrue(tables.allowWhoRequest(SENDER_A, T0));
        // Refused by the aggregate limit — must not restart the per-target window.
        assertFalse(tables.allowWhoRequest(SENDER_B, T0 + 1000));
        assertTrue("SENDER_B was never actually asked",
                tables.allowWhoRequest(SENDER_B, T0 + EngineParams.WHO_AGGREGATE_MS));
    }

    @Test
    public void unknownSenderWhoFiresOnSecondDatagram() {
        tables.checkAndMarkSeen(SENDER_A, 1, T0);
        tables.noteTraffic(SENDER_A, T0);
        assertFalse("first datagram: no WHO (§5.5)", tables.shouldWhoUnknownSender(SENDER_A, T0));
        tables.checkAndMarkSeen(SENDER_A, 2, T0 + 1000);
        tables.noteTraffic(SENDER_A, T0 + 1000);
        assertTrue("second datagram triggers a targeted WHO",
                tables.shouldWhoUnknownSender(SENDER_A, T0 + 1000));
        // The trigger consumed the limits: not again inside 120 s…
        assertFalse(tables.shouldWhoUnknownSender(SENDER_A, T0 + 2000));
        // …and it counted against the aggregate WHO budget.
        assertFalse(tables.allowWhoRequest(SENDER_B, T0 + 2000));
        // Still unknown after 120 s → may ask once more.
        assertTrue(tables.shouldWhoUnknownSender(SENDER_A,
                T0 + 1000 + EngineParams.WHO_PER_TARGET_MS));
    }

    @Test
    public void noWhoForSenderWithCachedIdent() {
        tables.acceptIdent(SENDER_A, ident("ALPHA", ""), T0);
        tables.checkAndMarkSeen(SENDER_A, 1, T0);
        tables.checkAndMarkSeen(SENDER_A, 2, T0);
        assertFalse(tables.shouldWhoUnknownSender(SENDER_A, T0));
    }

    // ---- §5.5 WHO responder ----

    @Test
    public void targetedReplyJitterIsUniformOverFiveSeconds() {
        LruDedupTables t = new LruDedupTables(new ScriptedRandom(0.5));
        t.init(counters);
        assertEquals(EngineParams.WHO_REPLY_JITTER_TARGETED_MS / 2,
                t.whoReplyDelayMillis(false, T0));
    }

    @Test
    public void broadcastReplyJitterScalesWithPeerCount() {
        LruDedupTables t = new LruDedupTables(new ScriptedRandom(0.5));
        t.init(counters);
        // No peers: bound = max(30 s, 0) = 30 s.
        assertEquals(EngineParams.WHO_REPLY_JITTER_BCAST_MIN_MS / 2,
                t.whoReplyDelayMillis(true, T0));
        t.noteIdentSent(T0); // clear pending for a clean second draw
        long t1 = T0 + EngineParams.IDENT_REPLY_MIN_SPACING_MS;
        // 20 peers: bound = max(30 s, 2 s × 20) = 40 s.
        for (int s = 1; s <= 20; s++)
            t.acceptIdent(s, ident("N" + s, ""), t1);
        assertEquals(20000L, t.whoReplyDelayMillis(true, t1));
    }

    @Test
    public void replySuppressedWithinSixtySecondsOfIdent() {
        tables.noteIdentSent(T0);
        assertEquals(-1, tables.whoReplyDelayMillis(false, T0 + 1000));
        assertEquals(-1, tables.whoReplyDelayMillis(true,
                T0 + EngineParams.IDENT_REPLY_MIN_SPACING_MS - 1));
        assertTrue(tables.whoReplyDelayMillis(false,
                T0 + EngineParams.IDENT_REPLY_MIN_SPACING_MS) >= 0);
    }

    @Test
    public void gateSendsWhenNothingIntervened() {
        long delay = tables.whoReplyDelayMillis(false, T0);
        assertTrue(delay >= 0);
        assertEquals("fire → send now", 0, tables.whoReplyGate(T0 + delay));
    }

    @Test
    public void gateSuppressesIfIdentSentDuringJitter() {
        long delay = tables.whoReplyDelayMillis(false, T0);
        tables.noteIdentSent(T0 + 100); // e.g. a periodic IDENT went out meanwhile
        assertEquals(-1, tables.whoReplyGate(T0 + delay));
    }

    @Test
    public void gateWithoutPendingReplyIsSuppressed() {
        assertEquals("stale fire with nothing pending", -1, tables.whoReplyGate(T0));
    }

    @Test
    public void broadcastReplyDefersOnceAfterThreeOverheardIdents() {
        long delay = tables.whoReplyDelayMillis(true, T0);
        assertTrue(delay >= 0);
        // Three IDENT replies overheard during the jitter window (§5.5).
        tables.acceptIdent(1, ident("N1", ""), T0 + 1);
        tables.acceptIdent(2, ident("N2", ""), T0 + 2);
        tables.acceptIdent(3, ident("N3", ""), T0 + 3);
        long defer = tables.whoReplyGate(T0 + delay);
        assertTrue("defer, not send", defer > 0);
        assertTrue("further U(0, 120 s)", defer <= EngineParams.WHO_REPLY_DEFER_MS);
        // More overheard replies during the deferral do not defer a second time.
        tables.acceptIdent(4, ident("N4", ""), T0 + delay + 1);
        tables.acceptIdent(5, ident("N5", ""), T0 + delay + 2);
        tables.acceptIdent(6, ident("N6", ""), T0 + delay + 3);
        assertEquals(0, tables.whoReplyGate(T0 + delay + defer));
    }

    @Test
    public void broadcastReplyWithTwoOverheardIdentsSends() {
        long delay = tables.whoReplyDelayMillis(true, T0);
        tables.acceptIdent(1, ident("N1", ""), T0 + 1);
        tables.acceptIdent(2, ident("N2", ""), T0 + 2);
        assertEquals(0, tables.whoReplyGate(T0 + delay));
    }

    @Test
    public void targetedReplyNeverDefers() {
        long delay = tables.whoReplyDelayMillis(false, T0);
        tables.acceptIdent(1, ident("N1", ""), T0 + 1);
        tables.acceptIdent(2, ident("N2", ""), T0 + 2);
        tables.acceptIdent(3, ident("N3", ""), T0 + 3);
        assertEquals("targeted replies do not implode; no defer rule", 0,
                tables.whoReplyGate(T0 + delay));
    }

    @Test
    public void noteIdentSentClearsPendingReply() {
        tables.whoReplyDelayMillis(true, T0);
        tables.noteIdentSent(T0 + 100);
        assertEquals(-1, tables.whoReplyGate(T0 + 200));
    }

    private static Ident ident(String callsign, String atakUid) {
        return new Ident(1800000000L, Ident.CAP_FRAG_RX, 0x10, 0x90, callsign, atakUid);
    }
}
