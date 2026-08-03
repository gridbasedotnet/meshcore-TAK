// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.Who;

/**
 * {@link DedupTables} over access-ordered, LRU-bounded, lazily-expired tables — the §9
 * seen-cache and content dedup, the §5.1 PLI seq window (including the 3-drop resync and
 * 3600-s idle forget), the §5.4 IDENT cache / peer directory / atak_uid re-keying, the
 * §5.5 WHO requester limits and responder reply policy, and the §5.3 delivered-receipt
 * once-gate. Every table's bound and TTL comes from {@link EngineParams}; {@code sender}
 * is unauthenticated (§11.1) so nothing here grows with traffic.
 *
 * Pure state machine: {@code nowMillis} (the {@link EngineClock#nowMillis()} monotonic
 * base) is passed into every method, expiry is lazy on access, and nothing is scheduled —
 * the facade owns timers. The only counter reported from inside is
 * {@link EngineCounter#RX_PLI_WINDOW_RESYNC} (§5.1 — the accept it returns would
 * otherwise hide the resync); every other drop is counted by the caller off the return
 * value.
 *
 * Reading of the §5.5 second-datagram rule: mesh-flood copies of one datagram collapse in
 * the seen-cache (§9.1) and therefore do NOT advance establishment — "second datagram"
 * means a second distinct datagram, or a valid IDENT.
 *
 * Threading: called only under the engine lock; no internal locking; never blocks.
 * Jitter randomness is injectable for tests (seed or fake {@link Random}).
 */
public final class LruDedupTables implements DedupTables {

    /** Access-ordered LRU with a hard entry cap; TTL is checked lazily by the callers. */
    private static final class LruMap<K, V> extends LinkedHashMap<K, V> {
        private final int maxEntries;

        LruMap(int maxEntries) {
            super(16, 0.75f, true);
            this.maxEntries = maxEntries;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > maxEntries;
        }
    }

    /** All per-sender state outside the PLI window: one bounded table (§5.4/§5.5). */
    private static final class SenderState {
        long lastTraffic;
        /** Distinct datagrams seen, capped at the establishment threshold. */
        int datagrams;
        /** True once ≥ 2 distinct datagrams or a valid IDENT arrived (§5.5). */
        boolean established;
        /** Cached IDENT (§5.4), or null. */
        Ident ident;
        /** Established atak_uid after re-keying, or null ⇒ derived §3 uid. */
        String resolvedUid;

        SenderState(long nowMillis) {
            this.lastTraffic = nowMillis;
        }
    }

    /** §5.1 window state; forgotten {@link EngineParams#SEQ_WINDOW_FORGET_MS} after the last accept. */
    private static final class PliWindow {
        int lastAcceptedSeq;
        long lastAcceptedAt;
        int consecutiveDrops;

        PliWindow(int seq, long nowMillis) {
            this.lastAcceptedSeq = seq;
            this.lastAcceptedAt = nowMillis;
        }
    }

    /** (sender, msg_id, rtype) — receipts dedup key (§9.3). */
    private static final class ReceiptKey {
        final int sender;
        final int msgId;
        final int rtype;

        ReceiptKey(int sender, int msgId, int rtype) {
            this.sender = sender;
            this.msgId = msgId;
            this.rtype = rtype;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ReceiptKey))
                return false;
            ReceiptKey k = (ReceiptKey) o;
            return k.sender == sender && k.msgId == msgId && k.rtype == rtype;
        }

        @Override
        public int hashCode() {
            return (sender * 31 + msgId) * 31 + rtype;
        }
    }

    private final Random random;
    private EngineCounter.Sink counters;

    /** §9.1 (sender, seq) → first-seen time. */
    private final LruMap<Long, Long> seen = new LruMap<Long, Long>(EngineParams.SEEN_CACHE_MAX);
    /** §9.3 (sender, msg_id) → first-seen time. */
    private final LruMap<Long, Long> chatSeen =
            new LruMap<Long, Long>(EngineParams.CONTENT_DEDUP_MAX);
    /** §9.3 (sender, msg_id, rtype) → first-seen time. */
    private final LruMap<ReceiptKey, Long> receiptSeen =
            new LruMap<ReceiptKey, Long>(EngineParams.CONTENT_DEDUP_MAX);
    /** §5.3 once-gate: (chat sender, msg_id) → receipt-generated time. */
    private final LruMap<Long, Long> deliveredOnce =
            new LruMap<Long, Long>(EngineParams.CONTENT_DEDUP_MAX);
    /** §5.1 per-sender window. */
    private final LruMap<Integer, PliWindow> pliWindows =
            new LruMap<Integer, PliWindow>(EngineParams.PLI_WINDOW_MAX);
    /** §5.4/§5.5 per-sender state; TTL {@link EngineParams#IDENT_CACHE_TTL_MS} from last traffic. */
    private final LruMap<Integer, SenderState> senders =
            new LruMap<Integer, SenderState>(EngineParams.IDENT_CACHE_MAX);
    /**
     * §5.4 peer directory: atak_uid → sender. Entries are validated against
     * {@link #senders} on read (a binding dies with its sender's state), so the cap only
     * bounds stale leftovers.
     */
    private final LruMap<String, Integer> uidToSender =
            new LruMap<String, Integer>(EngineParams.IDENT_CACHE_MAX);
    /** §5.5 requester per-target limiter: target → last WHO time. */
    private final LruMap<Integer, Long> whoPerTarget =
            new LruMap<Integer, Long>(EngineParams.WHO_LIMITER_MAX);

    // §5.5 requester aggregate limits (null = never).
    private Long lastWhoAnyAt;
    private Long lastWhoBroadcastAt;

    // §5.5 responder state (null = never).
    private Long lastIdentSentAt;
    private boolean replyPending;
    private boolean replyBroadcast;
    private int overheardIdentReplies;
    private boolean replyDeferredOnce;

    public LruDedupTables() {
        this(new Random());
    }

    /** Test constructor: jitter draws come from {@code random} ({@code nextDouble()} only). */
    public LruDedupTables(Random random) {
        this.random = random;
    }

    @Override
    public void init(EngineCounter.Sink counters) {
        this.counters = counters;
    }

    // ---- §9.1 seen-cache + §5.5 establishment ----

    @Override
    public boolean checkAndMarkSeen(int sender, int seq, long nowMillis) {
        Long key = seenKey(sender, seq);
        Long at = seen.get(key);
        if (at != null && nowMillis - at < EngineParams.SEEN_CACHE_TTL_MS)
            return true;
        seen.put(key, nowMillis);
        // A distinct datagram advances §5.5 establishment (flood copies collapsed above).
        SenderState st = stateFor(sender, nowMillis, true);
        if (st.datagrams < EngineParams.WHO_UNKNOWN_SENDER_MIN_DATAGRAMS)
            st.datagrams++;
        if (st.datagrams >= EngineParams.WHO_UNKNOWN_SENDER_MIN_DATAGRAMS)
            st.established = true;
        return false;
    }

    @Override
    public void noteTraffic(int sender, long nowMillis) {
        SenderState st = stateFor(sender, nowMillis, true);
        st.lastTraffic = nowMillis;
    }

    @Override
    public boolean senderEstablished(int sender, long nowMillis) {
        SenderState st = stateFor(sender, nowMillis, false);
        return st != null && st.established;
    }

    // ---- §5.1 PLI window ----

    @Override
    public boolean acceptPli(int sender, int seq, long nowMillis) {
        seq &= 0xFFFF;
        PliWindow w = pliWindows.get(sender);
        if (w != null && nowMillis - w.lastAcceptedAt >= EngineParams.SEQ_WINDOW_FORGET_MS) {
            pliWindows.remove(sender); // idle forget runs from the last ACCEPTED PLI (§5.1)
            w = null;
        }
        if (w == null) {
            pliWindows.put(sender, new PliWindow(seq, nowMillis));
            return true;
        }
        int diff = (seq - w.lastAcceptedSeq) & 0xFFFF;
        if (diff < EngineParams.SEQ_WINDOW_HALF) {
            accept(w, seq, nowMillis);
            return true;
        }
        if (++w.consecutiveDrops >= EngineParams.SEQ_WINDOW_RESYNC_DROPS) {
            // Re-seeded sender, not reorder: reset to the received seq and accept (§5.1).
            accept(w, seq, nowMillis);
            counters.increment(EngineCounter.RX_PLI_WINDOW_RESYNC, 0);
            return true;
        }
        return false;
    }

    private static void accept(PliWindow w, int seq, long nowMillis) {
        w.lastAcceptedSeq = seq;
        w.lastAcceptedAt = nowMillis;
        w.consecutiveDrops = 0;
    }

    // ---- §9.3 content dedup + §5.3 once-gate ----

    @Override
    public boolean acceptChat(int sender, int msgId, long nowMillis) {
        return checkFresh(chatSeen, chatKey(sender, msgId), nowMillis);
    }

    @Override
    public boolean acceptReceipt(int sender, int msgId, int rtype, long nowMillis) {
        return checkFresh(receiptSeen, new ReceiptKey(sender, msgId, rtype), nowMillis);
    }

    @Override
    public boolean shouldSendDeliveredReceipt(int sender, int msgId, long nowMillis) {
        return checkFresh(deliveredOnce, chatKey(sender, msgId), nowMillis);
    }

    /** True (and marks) iff {@code key} is absent or expired; TTL = content-dedup TTL. */
    private <K> boolean checkFresh(LruMap<K, Long> table, K key, long nowMillis) {
        Long at = table.get(key);
        if (at != null && nowMillis - at < EngineParams.CONTENT_DEDUP_TTL_MS)
            return false;
        table.put(key, nowMillis);
        return true;
    }

    // ---- §5.4 IDENT cache / peer directory ----

    @Override
    public IdentUpdate acceptIdent(int sender, Ident ident, long nowMillis) {
        if (replyPending)
            overheardIdentReplies++; // §5.5 broadcast-reply implosion suppression input
        SenderState st = stateFor(sender, nowMillis, true);
        st.lastTraffic = nowMillis;
        st.established = true; // a valid IDENT establishes on its own (§5.5)
        st.ident = ident;
        String derived = Mctak.derivedUid(sender);
        boolean conflict = false;
        String replaced = null;
        String uid = ident.atakUid;
        if (uid != null && !uid.isEmpty()) {
            Integer bound = validBoundSender(uid, nowMillis);
            if (bound != null && bound.intValue() != sender) {
                conflict = true; // §5.4: newcomer keeps its current (derived) uid
            } else if (!uid.equals(st.resolvedUid)) {
                replaced = st.resolvedUid != null ? st.resolvedUid : derived;
                if (st.resolvedUid != null)
                    uidToSender.remove(st.resolvedUid);
                st.resolvedUid = uid;
                uidToSender.put(uid, Integer.valueOf(sender));
            }
        }
        // uid_len 0 (or a conflict) never reverts an established uid (§5.4).
        String resolved = st.resolvedUid != null ? st.resolvedUid : derived;
        return new IdentUpdate(resolved, replaced, conflict);
    }

    @Override
    public Ident identFor(int sender, long nowMillis) {
        SenderState st = stateFor(sender, nowMillis, false);
        return st == null ? null : st.ident;
    }

    @Override
    public String uidFor(int sender, long nowMillis) {
        SenderState st = stateFor(sender, nowMillis, false);
        return st != null && st.resolvedUid != null ? st.resolvedUid : Mctak.derivedUid(sender);
    }

    @Override
    public Integer senderForUid(String atakUid, long nowMillis) {
        return atakUid == null ? null : validBoundSender(atakUid, nowMillis);
    }

    @Override
    public int knownPeerCount(long nowMillis) {
        int count = 0;
        Iterator<Map.Entry<Integer, SenderState>> it = senders.entrySet().iterator();
        while (it.hasNext()) {
            SenderState st = it.next().getValue();
            if (nowMillis - st.lastTraffic >= EngineParams.IDENT_CACHE_TTL_MS)
                it.remove();
            else if (st.ident != null)
                count++;
        }
        return count;
    }

    /** The sender bound to {@code uid}, dropping the binding if its state died (§5.4 TTL/LRU). */
    private Integer validBoundSender(String uid, long nowMillis) {
        Integer bound = uidToSender.get(uid);
        if (bound == null)
            return null;
        SenderState st = stateFor(bound.intValue(), nowMillis, false);
        if (st == null || !uid.equals(st.resolvedUid)) {
            uidToSender.remove(uid);
            return null;
        }
        return bound;
    }

    /** Per-sender state with lazy TTL (from last traffic); optionally (re)created. */
    private SenderState stateFor(int sender, long nowMillis, boolean create) {
        Integer key = Integer.valueOf(sender);
        SenderState st = senders.get(key);
        if (st != null && nowMillis - st.lastTraffic >= EngineParams.IDENT_CACHE_TTL_MS) {
            senders.remove(key);
            st = null;
        }
        if (st == null && create) {
            st = new SenderState(nowMillis);
            senders.put(key, st);
        }
        return st;
    }

    // ---- §5.5 WHO requester ----

    @Override
    public boolean allowWhoRequest(int target, long nowMillis) {
        if (lastWhoAnyAt != null && nowMillis - lastWhoAnyAt < EngineParams.WHO_AGGREGATE_MS)
            return false;
        if (target == Who.TARGET_ALL) {
            if (lastWhoBroadcastAt != null
                    && nowMillis - lastWhoBroadcastAt < EngineParams.WHO_BROADCAST_MS)
                return false;
            lastWhoBroadcastAt = nowMillis;
        } else {
            Long at = whoPerTarget.get(target);
            if (at != null && nowMillis - at < EngineParams.WHO_PER_TARGET_MS)
                return false;
            whoPerTarget.put(target, nowMillis);
        }
        lastWhoAnyAt = nowMillis;
        return true;
    }

    @Override
    public boolean shouldWhoUnknownSender(int sender, long nowMillis) {
        SenderState st = stateFor(sender, nowMillis, false);
        if (st == null || !st.established || st.ident != null)
            return false; // not yet second datagram, or already identified
        return allowWhoRequest(sender, nowMillis);
    }

    // ---- §5.5 WHO responder ----

    @Override
    public long whoReplyDelayMillis(boolean broadcast, long nowMillis) {
        if (lastIdentSentAt != null
                && nowMillis - lastIdentSentAt < EngineParams.IDENT_REPLY_MIN_SPACING_MS)
            return -1;
        if (!replyPending) {
            overheardIdentReplies = 0;
            replyDeferredOnce = false;
        }
        replyPending = true;
        replyBroadcast = broadcast; // latest trigger decides the defer rule at the gate
        long bound = broadcast
                ? Math.max(EngineParams.WHO_REPLY_JITTER_BCAST_MIN_MS,
                        EngineParams.WHO_REPLY_JITTER_BCAST_PER_PEER_MS
                                * knownPeerCount(nowMillis))
                : EngineParams.WHO_REPLY_JITTER_TARGETED_MS;
        return (long) (random.nextDouble() * bound);
    }

    @Override
    public long whoReplyGate(long nowMillis) {
        if (!replyPending)
            return -1; // stale fire — an earlier fire already resolved this reply
        if (lastIdentSentAt != null
                && nowMillis - lastIdentSentAt < EngineParams.IDENT_REPLY_MIN_SPACING_MS) {
            clearPendingReply();
            return -1;
        }
        if (replyBroadcast && !replyDeferredOnce
                && overheardIdentReplies >= EngineParams.WHO_REPLY_DEFER_OVERHEARD) {
            replyDeferredOnce = true;
            overheardIdentReplies = 0;
            return Math.max(1L, (long) (random.nextDouble() * EngineParams.WHO_REPLY_DEFER_MS));
        }
        clearPendingReply();
        return 0;
    }

    @Override
    public void noteIdentSent(long nowMillis) {
        lastIdentSentAt = nowMillis;
        clearPendingReply();
    }

    private void clearPendingReply() {
        replyPending = false;
        replyBroadcast = false;
        overheardIdentReplies = 0;
        replyDeferredOnce = false;
    }

    // ---- keys ----

    private static Long seenKey(int sender, int seq) {
        return Long.valueOf(((sender & 0xFFFFFFFFL) << 16) | (seq & 0xFFFF));
    }

    private static Long chatKey(int sender, int msgId) {
        return Long.valueOf(((sender & 0xFFFFFFFFL) << 32) | (msgId & 0xFFFFFFFFL));
    }
}
