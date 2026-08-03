// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

/**
 * A datagram (or object) that must be dropped. Every reason maps to a counter — the spec's
 * "never silent-drop" rule (§13.1.2) is the caller's job; this type carries the which-counter.
 */
public class MctakParseException extends Exception {

    public enum Reason {
        TRUNCATED,          // shorter than the fields being parsed
        BAD_MAGIC,          // §3: wrong magic → silent drop + counter
        BAD_VERSION,        // §3: version nibble above supported
        BAD_KIND,           // §3: kind 0x00 or 0xF0–0xFF (buffer guards)
        UNKNOWN_KIND,       // §4.1: unknown-kind rule — seen-cache, count, ignore
        UNKNOWN_SCOPE,      // §5.2
        UNKNOWN_RTYPE,      // §5.3
        UNKNOWN_CONTENT,    // §6.6
        UNKNOWN_SCHEME,     // §6.1 codec lo nibble
        LENGTH_OVERRUN,     // §13.1.4: length prefix runs past the payload
        FIELD_RANGE,        // declared field cap exceeded (cs_len > 16 etc.)
        FRAG_SIZE,          // §6.2: FRAG datagram not exactly 167 B
        FRAG_PARAMS,        // §6.2 first-symbol validation failure
        CRC_FAIL,           // §6.1/§6.3 object CRC mismatch
        ENC_UNDECRYPTABLE   // §11.2: unknown key_id or GCM auth failure
    }

    public final Reason reason;

    public MctakParseException(Reason reason, String msg) {
        super(reason + ": " + msg);
        this.reason = reason;
    }
}
