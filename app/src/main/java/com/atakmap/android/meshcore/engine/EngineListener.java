// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Pli;
import com.atakmap.android.meshcore.mctak.Receipt;

/**
 * Events from the engine toward the future ATAK glue. Single listener, fixed at
 * construction; every callback is invoked on the engine's serialized execution context
 * while holding the engine lock — callbacks may re-enter the engine (the lock is
 * reentrant) but must not block (see {@link MctakEngine} threading javadoc).
 *
 * Everything delivered here has already passed header sanity, dedup (§9), and per-kind
 * gating; the glue's job is CoT mapping and UX, not protocol defence. CoT mapping rules
 * (derived uid, ts staleness rendering, team/role tables) live in spec §3/§5 and are the
 * glue's to apply. §9.4 loop-guard marker injection on inbound CoT, and well-formedness
 * checking of {@link #onInboundObject} XML, are also glue-side (they need ATAK's CoT
 * parser).
 */
public interface EngineListener {

    /**
     * A position report accepted by the §5.1 window from an established sender (§5.5:
     * a single datagram from an unknown sender never creates a map marker).
     */
    void onInboundPli(int sender, Pli pli);

    /**
     * A chat message, deduplicated (§9.3) — from a single GEOCHAT datagram or reassembled
     * from a content-type-3 transfer (§6.6); the two arrive here identically. The engine
     * already emitted the delivered-RECEIPT if §5.3 gating called for one.
     */
    void onInboundChat(int sender, GeoChat chat);

    /** A delivery/read receipt for one of our direct chats, deduplicated (§9.3). */
    void onInboundReceipt(int sender, Receipt receipt);

    /**
     * An IDENT was cached (§5.4). {@code resolvedUid} is the contact's CoT uid after the
     * re-keying rules (the atak_uid, or the derived "MCTAK-xxxxxxxx"); if
     * {@code replacedUid} is non-null the glue MUST emit a stale/remove for that old uid
     * before re-keying the marker (§5.4). A rejected cross-sender uid conflict arrives
     * with the derived uid resolved and a counter already incremented.
     */
    void onInboundIdent(int sender, Ident ident, String resolvedUid, String replacedUid);

    /**
     * A completed, CRC-verified, decrypted, decompressed transfer object (§6.6-typed).
     * {@code contentType} 0 = CoT event XML bytes (glue: verify well-formedness, add the
     * loop-guard marker, dispatch internally); 1/2 = voice/file payload bytes (post-v1).
     * Content type 3 never arrives here — it is delivered as {@link #onInboundChat}.
     * The §6.7 delivered-set guarantees the same object is never delivered twice.
     */
    void onInboundObject(int contentType, byte[] payload, int sender);

    /**
     * Transfer progress for UX. Outbound: {@code sender} is our own id, {@code have} =
     * symbols sent, {@code goal} = the current cumulative R target (§6.4). Inbound:
     * {@code sender} is the transfer's origin, {@code have} = distinct symbols received,
     * {@code goal} = m*. {@code etaMillis} is the governor-paced estimate of time
     * remaining (0 when unknown).
     */
    void onTransferProgress(boolean outbound, int sender, int transferId, int have, int goal,
            long etaMillis);

    /**
     * An outbound transfer completed: a valid COMPLETE arrived whose crc_echo matched
     * (and, for a scope-1 chat overflow, whose sender was the addressee — §5.2/§6.4).
     * Also fired for the §6.4 post-abort late COMPLETE, after {@link #onTransferFailed}
     * for the same transfer: flip the UX from "delivery unconfirmed" to delivered.
     */
    void onTransferDelivered(int transferId, Object tag);

    /**
     * A transfer failed. Outbound: §6.4 step 6 exhaustion ("delivery unconfirmed" — offer
     * a manual re-send via {@link MctakEngine#resendTransfer}) or the starvation guard.
     * Inbound ({@code tag} null): reassembly gave up (TTL eviction, CRC purge) on a
     * transfer whose progress had already been surfaced.
     */
    void onTransferFailed(boolean outbound, int sender, int transferId, Object tag,
            String reason);

    /**
     * A queued datagram aged out of its §8.3 queue before tokens allowed it (P1 chat →
     * ATAK failed-message state + "airtime limit" toast, keyed by {@code tag}).
     */
    void onSendExpired(PriorityClass priority, int kind, Object tag);

    /** Congestion indicator (§8.3): true while the governor is skipping/aging traffic. */
    void onCongestion(boolean active);

    /**
     * A diagnostics counter incremented ({@link EngineCounter} javadoc defines
     * {@code detail}). The spec's never-silent-drop rule (§13.1.2): the glue surfaces
     * these in a debug UI and drives the §11.2 "encrypted traffic not readable" surface
     * from RX_ENC_UNDECRYPTABLE.
     */
    void onCounter(EngineCounter counter, int detail);
}
