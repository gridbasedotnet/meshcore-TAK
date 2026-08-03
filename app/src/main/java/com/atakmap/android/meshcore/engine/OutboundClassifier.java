// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * Spec §10 outbound classification for the generic pre-send-tap path
 * ({@link SendRequest.Type#COT}). PLI beacons, chat, and receipts reach the engine through
 * their own typed requests (the glue's beacon timer and chat/receipt hooks), so this
 * classifier's job is deciding what the raw CoT event stream may still ride the transfer
 * path — and what must be dropped because another path already carries it.
 *
 * Implementation: {@code CotOutboundClassifier} (agent "dedup").
 *
 * Threading: called only under the engine lock; stateless apart from the two settings;
 * never blocks. The facade maps every DROP_* to TX_CLASSIFIER_DROP and a terminal
 * {@link SendResult}; TRANSFER_COT continues into compression + the P3 transfer path.
 */
public interface OutboundClassifier {

    /** The §10 routing decision for one outbound CoT event. */
    enum Route {
        /** Everything else → transfer path content 0 (priority P3). */
        TRANSFER_COT,
        /**
         * The self marker: the PLI beacon path covers it (§10 — self-PLI reads position
         * live at encode time on its own cadence); forwarding every marker update as a
         * transfer would bypass the PLI rate discipline.
         */
        DROP_SELF_MARKER,
        /**
         * b-t-f* chat/receipt events: carried by the typed CHAT/RECEIPT requests from the
         * glue's chat hooks, never by the tap (M3 decision — see engine/DESIGN.md; if the
         * glue's hooks prove insufficient, this route grows chat-XML extraction in M3b).
         */
        DROP_CHAT_PATH,
        /**
         * The event carries the §9.4 {@code <__meshcore/>} loop-guard marker: it came off
         * the mesh, do not echo it back. The glue must ALSO strip the marker from the
         * MapItem so later local edits still forward (§9.4) — the engine cannot.
         */
        DROP_LOOP_MARKER,
        /** The "PLI/chat only" pref is set (§10): no generic CoT forwarding. */
        DROP_PREF
    }

    /** The self marker's CoT uid, for DROP_SELF_MARKER; null/unset matches nothing. */
    void setSelfMarkerUid(String uid);

    /** The §10 "PLI/chat only" pref; default false. */
    void setPliChatOnly(boolean enabled);

    /**
     * Classify one outbound CoT event. {@code cotType}/{@code cotUid} are the event
     * attributes as extracted by the glue; {@code cotXml} is the full event bytes
     * (scanned, not parsed, for the loop-guard marker). Never returns null; when in
     * doubt the answer is {@link Route#TRANSFER_COT} — the transfer path is the §10
     * catch-all and never silently loses an event.
     */
    Route classify(String cotType, String cotUid, byte[] cotXml);
}
