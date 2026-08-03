// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

/**
 * A byte-frame transport to a MeshCore companion radio.
 *
 * The companion protocol is frame-oriented: every unit in both directions is one complete
 * frame of at most {@link #MAX_FRAME_SIZE} bytes. Over BLE (Nordic UART service) one GATT
 * write/notify carries exactly one frame; a future USB serial transport adds the
 * {@code '<'/'>' + len} framing internally. Implementations own their threading and deliver
 * all {@link Listener} callbacks on a single dedicated thread, in order.
 */
public interface CompanionTransport {

    /** MeshCore MAX_FRAME_SIZE (BaseSerialInterface.h). */
    int MAX_FRAME_SIZE = 176;

    interface Listener {
        /** Link is up and frames may be sent. */
        void onConnected();

        /** One complete inbound frame (never null, length 1..MAX_FRAME_SIZE). */
        void onFrameReceived(byte[] frame);

        /** Link went down; the transport will not auto-reconnect unless documented otherwise. */
        void onDisconnected(String reason);
    }

    /** Must be set before {@link #connect()}. */
    void setListener(Listener listener);

    /** Begin connecting; terminal outcome arrives via listener callbacks. Idempotent while connecting/connected. */
    void connect();

    /** Tear down; safe to call in any state. Emits onDisconnected if a link was up. */
    void disconnect();

    boolean isConnected();

    /**
     * Send one complete frame (length 1..MAX_FRAME_SIZE).
     *
     * @return false if not connected, frame invalid, or the outbound queue is full — the
     *         frame is then NOT sent; the caller owns any retry policy.
     */
    boolean sendFrame(byte[] frame);

    /** Human-readable endpoint description for logs/UX, e.g. {@code "BLE F0:9E:..."}. */
    String describe();
}
