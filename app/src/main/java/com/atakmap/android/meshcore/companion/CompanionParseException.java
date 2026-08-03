// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

/**
 * An inbound companion frame that cannot be parsed. Every reason maps to a counter — the
 * client counts and logs, never crashes the session (unparseable frames are tolerated).
 */
public class CompanionParseException extends Exception {

    public enum Reason {
        TRUNCATED,       // frame shorter than the fields being parsed
        BAD_CODE,        // first byte is not the RESP_/PUSH_ code this parser handles
        LENGTH_OVERRUN,  // an embedded length prefix runs past the frame
        FIELD_RANGE      // a field value outside its documented range
    }

    public final Reason reason;

    public CompanionParseException(Reason reason, String msg) {
        super(reason + ": " + msg);
        this.reason = reason;
    }
}
