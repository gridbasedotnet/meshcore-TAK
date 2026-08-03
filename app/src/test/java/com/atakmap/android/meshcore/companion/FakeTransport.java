// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import java.util.ArrayList;
import java.util.List;

/**
 * Hand-rolled {@link CompanionTransport} for driving {@link CompanionClient} in tests.
 * All events are delivered synchronously on the test thread (the real transport's single
 * callback thread is modeled by the test thread itself).
 */
class FakeTransport implements CompanionTransport {

    Listener listener;
    boolean connectCalled;
    boolean connected;
    boolean acceptSends = true;
    final List<byte[]> sent = new ArrayList<byte[]>();

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public void connect() {
        connectCalled = true;
    }

    @Override
    public void disconnect() {
        if (connected) {
            connected = false;
            listener.onDisconnected("transport closed");
        }
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public boolean sendFrame(byte[] frame) {
        if (!connected || !acceptSends)
            return false;
        if (frame == null || frame.length < 1 || frame.length > MAX_FRAME_SIZE)
            return false;
        sent.add(frame);
        return true;
    }

    @Override
    public String describe() {
        return "fake";
    }

    // ---- test controls ----

    /** Completes an in-flight connect. */
    void fireConnected() {
        connected = true;
        listener.onConnected();
    }

    /** Delivers one inbound frame. */
    void deliver(byte[] frame) {
        listener.onFrameReceived(frame);
    }

    /** Simulates unsolicited link loss (BLE drop). */
    void dropLink(String reason) {
        connected = false;
        listener.onDisconnected(reason);
    }
}
