// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.mctak.Ident;

/**
 * All bounded per-sender receiver state outside the transfer path: the §9 dedup tables,
 * the §5.1 PLI seq window, the §5.4 IDENT cache / peer directory / re-keying rules, the
 * §5.5 WHO limiters and reply-jitter policy, and the §5.3 delivered-receipt once-gate.
 * Transfer-path state (§6.7 bitmaps, tombstones, delivered set) belongs to
 * {@link TransferEngine}, not here.
 *
 * Implementation: {@code LruDedupTables} (agent "dedup"). Every table is bounded exactly
 * as §12 dictates ({@link EngineParams}); {@code sender} is unauthenticated (§11.1), so
 * no unbounded per-sender structure is permitted.
 *
 * Design rule: methods take {@code nowMillis} ({@link EngineClock#nowMillis()} monotonic
 * base) explicitly and never schedule anything — this component is a pure state machine,
 * trivially testable without a clock or scheduler. TTL expiry is lazy, on access.
 * Randomness for the WHO jitter draws is the implementation's own (seedable for tests).
 *
 * Threading: called only under the engine lock; no internal locking; never blocks.
 * Counters that are semantically internal to a decision (PLI window resync, §5.1) are
 * reported through the {@link EngineCounter.Sink} given in {@link #init}; the drop
 * implied by a false return is counted by the facade.
 */
public interface DedupTables {

    /** Outcome of {@link #acceptIdent} — what the facade forwards to the glue (§5.4). */
    final class IdentUpdate {
        /**
         * The contact's CoT uid after re-keying rules: the established atak_uid, or the
         * derived "MCTAK-" uid. Applies to all kinds' CoT mappings; GeoChat message uids
         * keep hex8(sender) regardless.
         */
        public final String resolvedUid;
        /** Non-null iff this IDENT re-keyed the contact: the old uid to stale/remove first. */
        public final String replacedUid;
        /** True iff the carried atak_uid was rejected because it is bound to another sender. */
        public final boolean uidConflict;

        public IdentUpdate(String resolvedUid, String replacedUid, boolean uidConflict) {
            this.resolvedUid = resolvedUid;
            this.replacedUid = replacedUid;
            this.uidConflict = uidConflict;
        }
    }

    /** Wire-up, called once by the facade. */
    void init(EngineCounter.Sink counters);

    // ---- §9.1 seen-cache + §5.5 establishment ----

    /**
     * §9.1 seen-cache, checked after header sanity and self-echo, before kind dispatch:
     * key (sender, seq), LRU {@link EngineParams#SEEN_CACHE_MAX}, TTL
     * {@link EngineParams#SEEN_CACHE_TTL_MS}. Inserts the key when absent.
     * This call also counts toward sender establishment (§5.5 second-datagram rule).
     *
     * @return true = duplicate (mesh flood copy) → the caller drops the datagram.
     */
    boolean checkAndMarkSeen(int sender, int seq, long nowMillis);

    /**
     * Refresh the sender's last-traffic time (feeds the §5.4 IDENT-cache TTL, which runs
     * from the sender's last traffic, and the §5.1 window idle-forget). Called once per
     * accepted (non-duplicate) datagram.
     */
    void noteTraffic(int sender, long nowMillis);

    /**
     * §5.5: true once the sender has produced ≥ 2 datagrams or a valid IDENT — before
     * that, no map marker (the facade withholds {@link EngineListener#onInboundPli}) and
     * no WHO. Resists fabricated-sender floods.
     */
    boolean senderEstablished(int sender, long nowMillis);

    // ---- §5.1 PLI window ----

    /**
     * The §5.1 ordering window, exactly: drop if (seq − last_accepted_seq) mod 2¹⁶ ≥
     * {@link EngineParams#SEQ_WINDOW_HALF}; last_accepted_seq is per-sender, updated only
     * by accepted PLIs, forgotten after {@link EngineParams#SEQ_WINDOW_FORGET_MS} without
     * one; after {@link EngineParams#SEQ_WINDOW_RESYNC_DROPS} consecutive window-drops,
     * reset last_accepted_seq to the received seq, count RX_PLI_WINDOW_RESYNC, and accept.
     * {@code ts} is never consulted (§3).
     *
     * @return true = accept; false = window drop (caller counts RX_PLI_WINDOW_DROP).
     */
    boolean acceptPli(int sender, int seq, long nowMillis);

    // ---- §9.3 second-stage content dedup ----

    /**
     * Chat dedup by (sender, msg_id): LRU {@link EngineParams#CONTENT_DEDUP_MAX}, TTL
     * {@link EngineParams#CONTENT_DEDUP_TTL_MS}. Catches app-level resends where seq
     * differs — including the same chat arriving once as a datagram and once as a
     * content-type-3 transfer. Inserts when absent.
     *
     * @return true = fresh, deliver; false = duplicate.
     */
    boolean acceptChat(int sender, int msgId, long nowMillis);

    /** Receipt dedup by (sender, msg_id, rtype), same bounds. @return true = fresh. */
    boolean acceptReceipt(int sender, int msgId, int rtype, long nowMillis);

    /**
     * §5.3 once-gate for the delivered receipt we generate as addressed recipient of a
     * scope-1 chat: true exactly once per (chat sender, msg_id) within the dedup TTL.
     * The caller has already verified scope and addressee.
     */
    boolean shouldSendDeliveredReceipt(int sender, int msgId, long nowMillis);

    // ---- §5.4 IDENT cache / peer directory ----

    /**
     * Cache an inbound IDENT (LRU {@link EngineParams#IDENT_CACHE_MAX}, TTL
     * {@link EngineParams#IDENT_CACHE_TTL_MS} from last traffic) and apply the §5.4
     * re-keying rules: a present atak_uid re-keys the contact (report the replaced uid);
     * uid_len 0 never reverts an established uid; an atak_uid bound to a different
     * sender is rejected (uidConflict = true, the sender keeps its current resolved
     * uid). A valid IDENT also establishes the sender (§5.5) and counts as an overheard
     * IDENT reply for {@link #whoReplyGate}. Never returns null.
     */
    IdentUpdate acceptIdent(int sender, Ident ident, long nowMillis);

    /** The cached IDENT for a sender, or null if unknown/expired. */
    Ident identFor(int sender, long nowMillis);

    /** The sender's resolved CoT uid (atak_uid or derived §3 uid — never null). */
    String uidFor(int sender, long nowMillis);

    /** Reverse lookup for direct-chat addressing: sender bound to this atak_uid, or null. */
    Integer senderForUid(String atakUid, long nowMillis);

    /** Count of currently-cached (unexpired) peers — sizes the broadcast WHO-reply jitter. */
    int knownPeerCount(long nowMillis);

    // ---- §5.5 WHO ----

    /**
     * Requester-side limits for an outbound WHO (target 0 = broadcast): ≤ 1 per unknown
     * target per {@link EngineParams#WHO_PER_TARGET_MS} (limiter LRU
     * {@link EngineParams#WHO_LIMITER_MAX}); ≤ 1 WHO of any kind per
     * {@link EngineParams#WHO_AGGREGATE_MS}; ≤ 1 broadcast per
     * {@link EngineParams#WHO_BROADCAST_MS}. True marks the attempt (the caller will
     * send it); false = rate-limited.
     */
    boolean allowWhoRequest(int target, long nowMillis);

    /**
     * §5.5 late-joiner trigger, evaluated by the facade after each processed datagram:
     * true iff this sender just became eligible for a targeted WHO (second datagram from
     * a sender with no cached IDENT) and every {@link #allowWhoRequest} limit passes —
     * this method applies (and marks) those limits itself. At most one true per sender
     * per {@link EngineParams#WHO_PER_TARGET_MS}.
     */
    boolean shouldWhoUnknownSender(int sender, long nowMillis);

    /**
     * Responder-side scheduling for an inbound WHO aimed at us (§5.5): the jitter delay
     * in ms — targeted U(0, 5 s); broadcast U(0, max(30 s, 2 s × known peers)) — or −1
     * if suppressed outright (we already sent IDENT within
     * {@link EngineParams#IDENT_REPLY_MIN_SPACING_MS}). Marks the pending-reply state
     * used by {@link #whoReplyGate}.
     */
    long whoReplyDelayMillis(boolean broadcast, long nowMillis);

    /**
     * Called when the scheduled WHO-reply jitter fires: 0 = send the IDENT now; a
     * positive value = defer, reschedule after that many ms (broadcast reply with ≥
     * {@link EngineParams#WHO_REPLY_DEFER_OVERHEARD} IDENT replies overheard during the
     * jitter window → a further U(0, 120 s)); −1 = suppress (IDENT sent meanwhile).
     */
    long whoReplyGate(long nowMillis);

    /**
     * We handed an IDENT to the governor (any trigger). Starts the §5.5 60-s reply
     * suppression and the WHO-reply spacing.
     */
    void noteIdentSent(long nowMillis);
}
