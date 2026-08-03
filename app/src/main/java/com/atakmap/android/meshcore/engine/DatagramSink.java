// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * The engine's only path onto the air: a complete MCTAK datagram (10-byte header + body,
 * ≤ {@link com.atakmap.android.meshcore.mctak.Mctak#MAX_DATAGRAM} B) to be carried as a
 * {@code CMD_SEND_CHANNEL_DATA} payload. Narrow on purpose so tests fake it.
 *
 * Production adapter (the ATAK glue supplies it):
 * {@code (ch, d) -> client.sendChannelData(ch, Mctak.DATA_TYPE_DEV, d)} — the adapter, not
 * the engine, pins {@code data_type} to 0xFFFF per §2.
 *
 * Only the {@link AirtimeGovernor} calls this (it owns pacing, §2 PACING_MIN, and cost
 * accounting). Return semantics follow
 * {@link com.atakmap.android.meshcore.companion.CompanionClient#sendChannelData}: false
 * means the frame was not accepted (session not READY, transport refused) — the governor
 * MUST NOT debit tokens for a refused frame and should retry later rather than drop.
 */
public interface DatagramSink {

    /** @return true iff the transport accepted the frame for transmission. */
    boolean send(int channelIdx, byte[] datagram);
}
