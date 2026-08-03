// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.mctak.MctakParseException;

/**
 * Every drop/skip/abort in the engine increments exactly one of these — the spec's
 * "never silent-drop" rule (§13.1.2). Counters reach the ATAK glue through
 * {@link EngineListener#onCounter}; the glue owns aggregation and the debug UI.
 *
 * The {@code detail} int accompanying an increment is counter-specific and 0 unless noted
 * (RX_ENC_UNDECRYPTABLE carries the key_id — §11.2 requires that counter keyed by key_id;
 * TX_QUEUE_EXPIRED / TX_QUEUE_REFUSED carry the {@link PriorityClass} ordinal).
 *
 * Append-only: implementers may add constants at the end but must never remove or reorder.
 */
public enum EngineCounter {

    // ---- inbound header / transport gate (§2, §3) ----
    RX_WRONG_CHANNEL,        // MCTAK datagram on a non-configured channel (§2)
    RX_WRONG_DATA_TYPE,      // data_type outside the accept set (§2)
    RX_BAD_MAGIC,            // §3
    RX_BAD_VERSION,          // §3 version nibble above supported
    RX_BAD_KIND,             // §3 kind 0x00 / 0xF0–0xFF buffer guards
    RX_UNKNOWN_KIND,         // §4.1 unknown-kind rule (count, ignore)
    RX_MALFORMED,            // truncated body / length-prefix overrun / field range (§13.1.4)
    RX_SELF_ECHO,            // §9.2
    RX_SEEN_DUP,             // §9.1 seen-cache hit

    // ---- inbound per-kind (§5, §9.3) ----
    RX_PLI_WINDOW_DROP,      // §5.1 seq-window reorder drop
    RX_PLI_WINDOW_RESYNC,    // §5.1 reset after 3 consecutive window drops
    RX_PLI_UNESTABLISHED,    // §5.5 first datagram from an unknown sender: no marker yet
    RX_CHAT_DUP,             // §9.3 (sender, msg_id)
    RX_RECEIPT_DUP,          // §9.3 (sender, msg_id, rtype)
    RX_UNKNOWN_SCOPE,        // §5.2
    RX_UNKNOWN_RTYPE,        // §5.3
    RX_UID_CONFLICT,         // §5.4 atak_uid already bound to another sender
    RX_ENC_UNDECRYPTABLE,    // §11.2; detail = key_id

    // ---- inbound transfer path (§6) ----
    RX_FRAG_MALFORMED,       // §6.2 wrong length / validation failure / ENC bit set
    RX_UNKNOWN_CONTENT,      // §6.6 unknown content type → whole transfer ignored
    RX_UNKNOWN_SCHEME,       // §6.1 codec lo nibble
    RX_FRAG_PARAM_MISMATCH,  // §6.2 symbol disagreeing with pinned params (anomaly)
    RX_TRANSFER_REUSE_RESET, // §6.2 purge + re-admit after 3 consistent mismatches
    RX_TRANSFER_REJECTED_CAP,// §6.7 per-sender/global concurrency cap rejection
    RX_CRC_FAIL,             // §6.3 decode solved but object CRC failed
    RX_CRC_PURGE,            // §6.3 purge + re-admit after 3 CRC failures
    RX_TOMBSTONE_HIT,        // §6.7 late symbol absorbed by a tombstone
    RX_DELIVERED_DUP,        // §6.7 delivered-set hit: object not dispatched twice

    // ---- outbound (§8.3, §5.5, §6.4) ----
    TX_PLI_SKIPPED,          // §8.3 PLI skip-not-queue at beacon tick
    TX_QUEUE_EXPIRED,        // §8.3 queued datagram aged out; detail = PriorityClass ordinal
    TX_QUEUE_REFUSED,        // queue at depth cap, newcomer refused; detail = ordinal
    TX_WHO_LIMITED,          // §5.5 requester-side WHO rate limit
    TX_WHO_REPLY_SUPPRESSED, // §5.5 responder-side suppression (overheard replies / recent IDENT)
    TX_CLASSIFIER_DROP,      // §10 outbound CoT dropped by classification (loop/self/pref)
    TX_OBJECT_OVER_CAP,      // §6.1 sender-side object policy cap
    TX_TRANSFER_ABORTED,     // §6.4 step 6 / starvation guard
    TX_LATE_COMPLETE;        // §6.4 post-abort COMPLETE flipped the UX to delivered

    /** Where components report increments; the facade routes it to the listener. */
    public interface Sink {
        void increment(EngineCounter counter, int detail);
    }

    /** The counter charged for a parse-layer drop, by exception reason. */
    public static EngineCounter forParse(MctakParseException.Reason reason) {
        switch (reason) {
            case BAD_MAGIC:
                return RX_BAD_MAGIC;
            case BAD_VERSION:
                return RX_BAD_VERSION;
            case BAD_KIND:
                return RX_BAD_KIND;
            case UNKNOWN_KIND:
                return RX_UNKNOWN_KIND;
            case UNKNOWN_SCOPE:
                return RX_UNKNOWN_SCOPE;
            case UNKNOWN_RTYPE:
                return RX_UNKNOWN_RTYPE;
            case UNKNOWN_CONTENT:
                return RX_UNKNOWN_CONTENT;
            case UNKNOWN_SCHEME:
                return RX_UNKNOWN_SCHEME;
            case FRAG_SIZE:
            case FRAG_PARAMS:
                return RX_FRAG_MALFORMED;
            case CRC_FAIL:
                return RX_CRC_FAIL;
            case ENC_UNDECRYPTABLE:
                return RX_ENC_UNDECRYPTABLE;
            case TRUNCATED:
            case LENGTH_OVERRUN:
            case FIELD_RANGE:
            default:
                return RX_MALFORMED;
        }
    }
}
