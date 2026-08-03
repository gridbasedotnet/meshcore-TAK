// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.mctak.Header;

/**
 * Allocates stamped common headers — own sender id plus the next value of the single
 * per-sender {@code seq} counter that runs over <b>all</b> datagrams this node transmits
 * (§3). Implemented by {@link MctakEngine} (the facade owns identity and the counter) and
 * handed to {@link TransferEngine} so FRAG / XFER_STATUS datagrams draw from the same
 * sequence as everything else.
 *
 * Every call consumes a seq value; call it once per datagram actually built, at build
 * time (so seq order tracks send order closely). Headers returned here always have the
 * ENC bit clear — §11.2 sealing is facade-internal and never applies to FRAG.
 */
public interface HeaderSource {

    /** A header for {@code kind} stamped with own sender and the next seq. */
    Header nextHeader(int kind);
}
