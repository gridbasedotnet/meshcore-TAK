// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * Companion-protocol session over a {@link CompanionTransport}.
 *
 * State machine: DISCONNECTED → CONNECTING → handshake (CMD_DEVICE_QUERY → DEVICE_INFO,
 * then CMD_APP_START → SELF_INFO) → READY. Any error, timeout, or link loss returns to
 * DISCONNECTED with {@link Listener#onDisconnected}. The handshake targets protocol version
 * {@link #APP_TARGET_VER}; a device reporting {@code fw_ver_code} below it gets
 * {@link Listener#onIncompatibleFirmware} and is disconnected (MCTAK needs
 * CMD_SEND_CHANNEL_DATA, v8+).
 *
 * On READY the client immediately drains the device's offline queue (it may hold datagrams
 * from while we were away), and again on every PUSH_CODE_MSG_WAITING tickle: it loops
 * CMD_SYNC_NEXT_MESSAGE — at most one outstanding at a time — until
 * RESP_CODE_NO_MORE_MESSAGES, delivering each drained frame to the listener. A drained
 * frame that fails to parse (or a listener callback that throws) is counted and logged but
 * never stalls the drain — the next CMD_SYNC_NEXT_MESSAGE always goes out.
 *
 * <b>Threading:</b> the transport delivers its callbacks on its own single thread; handshake
 * timeouts fire on the scheduler's thread (by default a single-threaded executor owned by
 * this client). Every entry point — transport callback, timeout, and the public send
 * methods — synchronizes on this object, so all state transitions and listener callbacks
 * are serialized. Listener callbacks are invoked while holding that lock: they may call
 * back into the client (the lock is reentrant) but must not block. Unknown or unparseable
 * frames are counted and logged, never thrown.
 */
public final class CompanionClient {

    /** Protocol version we announce in CMD_DEVICE_QUERY, and the minimum fw_ver_code we accept. */
    public static final int APP_TARGET_VER = 8;

    /** Per-step handshake timeout. */
    public static final long HANDSHAKE_STEP_TIMEOUT_MS = 10000;

    /** Session events. Single listener; all callbacks serialized (see class javadoc). */
    public interface Listener {
        /** Handshake complete; send methods now work. */
        void onReady(SelfInfo self, DeviceInfo device);

        /** A channel datagram (the MCTAK CoT path) was drained from the device. */
        void onChannelData(ChannelDataRecv data);

        /** A channel text message was drained from the device. */
        void onChannelText(ChannelMsgRecvV3 msg);

        /** A direct text message was drained from the device. */
        void onDirectText(ContactMsgRecvV3 msg);

        /** A contact record arrived (contacts iteration or new-advert push). */
        void onContact(ContactFrame contact);

        /** A channel slot's name and PSK, in reply to {@link #requestChannel(int)}. */
        void onChannelInfo(ChannelInfo channel);

        /** An ACK for an earlier direct send arrived. */
        void onSendConfirmed(SendConfirmedPush confirmed);

        /** Device firmware below {@link #APP_TARGET_VER}; the client is disconnecting. */
        void onIncompatibleFirmware(int fwVerCode);

        /** Session over (link loss, timeout, incompatibility, or local disconnect). */
        void onDisconnected(String reason);
    }

    /** Injectable timer abstraction so tests control time. */
    public interface Scheduler {
        interface Pending {
            void cancel();
        }

        /** Run {@code task} after {@code delayMillis}, unless cancelled. */
        Pending schedule(Runnable task, long delayMillis);
    }

    private enum State {
        DISCONNECTED, CONNECTING, AWAIT_DEVICE_INFO, AWAIT_SELF_INFO, READY
    }

    private final CompanionTransport transport;
    private final String appName;
    private final CompanionLogger log;
    private final Scheduler scheduler;
    private final ScheduledExecutorService ownedExecutor; // null if scheduler was injected

    private Listener listener;
    private State state = State.DISCONNECTED;
    private DeviceInfo deviceInfo;
    private Scheduler.Pending handshakeTimer;
    private int timerGeneration;
    private boolean draining;
    private boolean syncOutstanding;
    private int unknownFrameCount;
    /** Set before a locally initiated teardown so the transport's onDisconnected keeps our reason. */
    private String pendingFailReason;
    private boolean disconnectNotified = true; // nothing to notify until a connect attempt

    /** Uses an injected scheduler (tests). */
    public CompanionClient(CompanionTransport transport, String appName, CompanionLogger log,
            Scheduler scheduler) {
        this.transport = transport;
        this.appName = appName;
        this.log = log;
        this.scheduler = scheduler;
        this.ownedExecutor = null;
        transport.setListener(new TransportEvents());
    }

    /** Uses a client-owned single-threaded timer executor (production). */
    public CompanionClient(CompanionTransport transport, String appName, CompanionLogger log) {
        this.transport = transport;
        this.appName = appName;
        this.log = log;
        this.ownedExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "companion-client-timer");
                t.setDaemon(true);
                return t;
            }
        });
        this.scheduler = new Scheduler() {
            @Override
            public Pending schedule(Runnable task, long delayMillis) {
                final ScheduledFuture<?> f =
                        ownedExecutor.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
                return new Pending() {
                    @Override
                    public void cancel() {
                        f.cancel(false);
                    }
                };
            }
        };
        transport.setListener(new TransportEvents());
    }

    /** Must be set before {@link #connect()}. */
    public synchronized void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Begin connecting; outcome arrives via listener callbacks. No-op unless DISCONNECTED. */
    public synchronized void connect() {
        if (state != State.DISCONNECTED)
            return;
        state = State.CONNECTING;
        disconnectNotified = false;
        pendingFailReason = null;
        transport.connect();
    }

    /** Tear down; safe in any state. Emits onDisconnected if a session or attempt was live. */
    public synchronized void disconnect() {
        fail("disconnect requested");
    }

    /** Also shuts down the client-owned timer thread, if any. Terminal. */
    public synchronized void shutdown() {
        fail("client shut down");
        if (ownedExecutor != null)
            ownedExecutor.shutdownNow();
    }

    public synchronized boolean isReady() {
        return state == State.READY;
    }

    /** Frames that failed to parse or had an unknown code; for diagnostics. */
    public synchronized int unknownFrameCount() {
        return unknownFrameCount;
    }

    // ---- READY-state sends (all return the transport's accept, false if not READY) ----

    /** Send an opaque datagram on a channel, flood-routed (§5). */
    public synchronized boolean sendChannelData(int channelIdx, int dataType, byte[] payload) {
        if (state != State.READY)
            return false;
        return transport.sendFrame(CompanionFrames.sendChannelData(
                channelIdx, CompanionFrames.PATH_FLOOD, dataType, payload));
    }

    /** Broadcast our advert (flood or zero-hop). */
    public synchronized boolean sendSelfAdvert(boolean flood) {
        if (state != State.READY)
            return false;
        return transport.sendFrame(CompanionFrames.sendSelfAdvert(flood));
    }

    /** Update the node's advertised position. */
    public synchronized boolean setAdvertLatLon(double latDeg, double lonDeg) {
        if (state != State.READY)
            return false;
        return transport.sendFrame(CompanionFrames.setAdvertLatLon(latDeg, lonDeg));
    }

    /** Start a contacts iteration; results arrive via {@link Listener#onContact}. */
    /** Ask the radio for a channel slot's configuration. */
    public synchronized boolean requestChannel(int channelIdx) {
        if (state != State.READY)
            return false;
        return transport.sendFrame(CompanionFrames.getChannel(channelIdx));
    }

    /**
     * Write a channel slot. The secret must be 16 bytes -- the firmware only
     * supports 128-bit channel PSKs.
     */
    public synchronized boolean setChannel(int channelIdx, String name, byte[] secret) {
        if (state != State.READY)
            return false;
        return transport.sendFrame(
                CompanionFrames.setChannel(channelIdx, name, secret));
    }

    public synchronized boolean requestContacts(Long sinceOrNull) {
        if (state != State.READY)
            return false;
        return transport.sendFrame(CompanionFrames.getContacts(sinceOrNull));
    }

    // ---- Transport events (single transport thread) ----

    private final class TransportEvents implements CompanionTransport.Listener {
        @Override
        public void onConnected() {
            synchronized (CompanionClient.this) {
                if (state != State.CONNECTING)
                    return;
                state = State.AWAIT_DEVICE_INFO;
                armHandshakeTimer("DEVICE_INFO");
                if (!transport.sendFrame(CompanionFrames.deviceQuery(APP_TARGET_VER)))
                    fail("transport rejected DEVICE_QUERY");
            }
        }

        @Override
        public void onFrameReceived(byte[] frame) {
            synchronized (CompanionClient.this) {
                handleFrame(frame);
            }
        }

        @Override
        public void onDisconnected(String reason) {
            synchronized (CompanionClient.this) {
                handleLinkDown(reason);
            }
        }
    }

    // ---- FSM internals (all called with the lock held) ----

    private void handleFrame(byte[] frame) {
        if (frame == null || frame.length == 0) {
            countUnknown("empty frame");
            return;
        }
        int code = frame[0] & 0xFF;
        try {
            switch (state) {
                case AWAIT_DEVICE_INFO:
                    if (code == CompanionFrames.RESP_CODE_DEVICE_INFO) {
                        handleDeviceInfo(DeviceInfo.parse(frame));
                    } else {
                        log.debug("ignoring frame code " + code + " during DEVICE_INFO wait");
                    }
                    return;
                case AWAIT_SELF_INFO:
                    if (code == CompanionFrames.RESP_CODE_SELF_INFO) {
                        handleSelfInfo(SelfInfo.parse(frame));
                    } else {
                        log.debug("ignoring frame code " + code + " during SELF_INFO wait");
                    }
                    return;
                case READY:
                    handleReadyFrame(code, frame);
                    return;
                default:
                    log.debug("frame code " + code + " in state " + state + ", dropped");
            }
        } catch (CompanionParseException e) {
            countUnknown(e.getMessage());
        } catch (RuntimeException e) {
            // Listener or parser bug — never let it kill the transport callback thread.
            countUnknown("unexpected: " + e);
        }
    }

    private void handleDeviceInfo(DeviceInfo info) {
        deviceInfo = info;
        if (info.fwVerCode < APP_TARGET_VER) {
            log.warn("firmware protocol ver " + info.fwVerCode + " < required " + APP_TARGET_VER);
            if (listener != null)
                listener.onIncompatibleFirmware(info.fwVerCode);
            fail("incompatible firmware (ver " + info.fwVerCode + ")");
            return;
        }
        state = State.AWAIT_SELF_INFO;
        armHandshakeTimer("SELF_INFO");
        if (!transport.sendFrame(CompanionFrames.appStart(appName)))
            fail("transport rejected APP_START");
    }

    private void handleSelfInfo(SelfInfo self) {
        cancelHandshakeTimer();
        state = State.READY;
        log.debug("session ready: " + self.nodeName + ", fw " + deviceInfo.fwVersion);
        if (listener != null)
            listener.onReady(self, deviceInfo);
        // The offline queue may hold frames from while we were away — drain now.
        startDrain();
    }

    private void handleReadyFrame(int code, byte[] frame) throws CompanionParseException {
        if (isSyncReply(code)) {
            // A frame drained from the offline queue. Whatever happens while handling it —
            // parse failure (e.g. an ESP32-truncated max-size CHANNEL_DATA_RECV) or a
            // listener callback that throws — the drain MUST still request the next
            // message: otherwise syncOutstanding stays true and every future MSG_WAITING
            // tickle is ignored for the rest of the session.
            try {
                handleDrainedFrame(code, frame);
            } finally {
                continueDrain();
            }
            return;
        }
        switch (code) {
            case CompanionFrames.PUSH_CODE_MSG_WAITING:
                startDrain();
                return;
            case CompanionFrames.RESP_CODE_NO_MORE_MESSAGES:
                draining = false;
                syncOutstanding = false;
                return;
            case CompanionFrames.RESP_CODE_CONTACT:
            case CompanionFrames.PUSH_CODE_NEW_ADVERT: {
                ContactFrame c = ContactFrame.parse(frame);
                if (listener != null)
                    listener.onContact(c);
                return;
            }
            case CompanionFrames.RESP_CODE_CHANNEL_INFO: {
                ChannelInfo ch = ChannelInfo.parse(frame);
                if (listener != null)
                    listener.onChannelInfo(ch);
                return;
            }
            case CompanionFrames.PUSH_CODE_SEND_CONFIRMED: {
                SendConfirmedPush p = SendConfirmedPush.parse(frame);
                if (listener != null)
                    listener.onSendConfirmed(p);
                return;
            }
            case CompanionFrames.RESP_CODE_SENT:
                // We don't expose CMD_SEND_TXT_MSG on the client yet; log for diagnostics.
                log.debug("RESP_CODE_SENT: ack " + SentConfirmation.parse(frame).expectedAck);
                return;
            case CompanionFrames.RESP_CODE_OK:
                log.debug("RESP_CODE_OK");
                return;
            case CompanionFrames.RESP_CODE_ERR:
                log.warn("RESP_CODE_ERR: err_code " + (frame.length > 1 ? frame[1] & 0xFF : -1));
                return;
            case CompanionFrames.RESP_CODE_CONTACTS_START:
            case CompanionFrames.RESP_CODE_END_OF_CONTACTS:
                log.debug("contacts iteration frame code " + code);
                return;
            // Routine known pushes we don't act on yet — fired constantly in a live mesh,
            // so they must not pollute the unknown-frame diagnostics.
            case CompanionFrames.PUSH_CODE_ADVERT:
                // {code, pub_key[32]}: advert from an already-known contact
                // (MyMesh.cpp:353-357; only NEW_ADVERT carries the full record).
                // M3 hook: refresh the contact's position via CMD_GET_CONTACT_BY_KEY.
                log.debug("PUSH_CODE_ADVERT (known contact)");
                return;
            case CompanionFrames.PUSH_CODE_PATH_UPDATED:
                log.debug("PUSH_CODE_PATH_UPDATED");
                return;
            case CompanionFrames.PUSH_CODE_CONTACT_DELETED:
                log.debug("PUSH_CODE_CONTACT_DELETED");
                return;
            case CompanionFrames.PUSH_CODE_CONTACTS_FULL:
                log.debug("PUSH_CODE_CONTACTS_FULL (device contact table full)");
                return;
            default:
                countUnknown("code " + code + ": " + Wire.toHex(frame));
        }
    }

    /** True for the frame codes the firmware only sends as one-drained-message replies to
     * CMD_SYNC_NEXT_MESSAGE (MyMesh.cpp:1354-1364; the offline queue holds only these,
     * addToOfflineQueue callers at MyMesh.cpp:456,567,615). RESP_CODE_NO_MORE_MESSAGES is
     * also a sync reply but ends the drain instead of continuing it. */
    private static boolean isSyncReply(int code) {
        switch (code) {
            case CompanionFrames.RESP_CODE_CONTACT_MSG_RECV:
            case CompanionFrames.RESP_CODE_CHANNEL_MSG_RECV:
            case CompanionFrames.RESP_CODE_CONTACT_MSG_RECV_V3:
            case CompanionFrames.RESP_CODE_CHANNEL_MSG_RECV_V3:
            case CompanionFrames.RESP_CODE_CHANNEL_DATA_RECV:
                return true;
            default:
                return false;
        }
    }

    /** One frame drained from the offline queue; the caller guarantees the drain continues. */
    private void handleDrainedFrame(int code, byte[] frame) throws CompanionParseException {
        switch (code) {
            case CompanionFrames.RESP_CODE_CHANNEL_DATA_RECV: {
                ChannelDataRecv d = ChannelDataRecv.parse(frame);
                if (listener != null)
                    listener.onChannelData(d);
                return;
            }
            case CompanionFrames.RESP_CODE_CHANNEL_MSG_RECV_V3: {
                ChannelMsgRecvV3 m = ChannelMsgRecvV3.parse(frame);
                if (listener != null)
                    listener.onChannelText(m);
                return;
            }
            case CompanionFrames.RESP_CODE_CONTACT_MSG_RECV_V3: {
                ContactMsgRecvV3 m = ContactMsgRecvV3.parse(frame);
                if (listener != null)
                    listener.onDirectText(m);
                return;
            }
            default:
                // Legacy v<3 layouts (codes 7/8): the device encodes a queued message with
                // whatever app_target_ver it had when the message ARRIVED, and that is 0
                // between boot and our first CMD_DEVICE_QUERY (MyMesh.cpp:861,432-439,
                // 545-552). No parser for them — skip, keep draining.
                log.debug("legacy pre-v3 drained frame code " + code + ", skipped: "
                        + Wire.toHex(frame));
        }
    }

    /** Begin (or ignore, if already running) an offline-queue drain. */
    private void startDrain() {
        draining = true;
        if (syncOutstanding)
            return; // at most one outstanding sync; the running loop will drain it all
        syncOutstanding = true;
        if (!transport.sendFrame(CompanionFrames.syncNextMessage()))
            fail("transport rejected SYNC_NEXT_MESSAGE");
    }

    /** A drained frame arrived — request the next, if a drain is in progress. */
    private void continueDrain() {
        if (!draining)
            return;
        syncOutstanding = true;
        if (!transport.sendFrame(CompanionFrames.syncNextMessage()))
            fail("transport rejected SYNC_NEXT_MESSAGE");
    }

    private void armHandshakeTimer(final String step) {
        cancelHandshakeTimer();
        final int gen = ++timerGeneration;
        handshakeTimer = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (CompanionClient.this) {
                    if (gen != timerGeneration)
                        return; // stale timer
                    if (state == State.AWAIT_DEVICE_INFO || state == State.AWAIT_SELF_INFO)
                        fail("handshake timeout waiting for " + step);
                }
            }
        }, HANDSHAKE_STEP_TIMEOUT_MS);
    }

    private void cancelHandshakeTimer() {
        timerGeneration++;
        if (handshakeTimer != null) {
            handshakeTimer.cancel();
            handshakeTimer = null;
        }
    }

    /**
     * Local teardown: remember the reason, drop the transport (which may synchronously call
     * back {@code onDisconnected}), and make sure the listener hears exactly one
     * onDisconnected per session.
     */
    private void fail(String reason) {
        if (state == State.DISCONNECTED && disconnectNotified)
            return; // already down and reported
        pendingFailReason = reason;
        transport.disconnect(); // may re-enter handleLinkDown synchronously
        handleLinkDown(reason); // no-op if the transport already delivered the callback
    }

    private void handleLinkDown(String reason) {
        if (state == State.DISCONNECTED && disconnectNotified)
            return;
        cancelHandshakeTimer();
        state = State.DISCONNECTED;
        draining = false;
        syncOutstanding = false;
        String why = pendingFailReason != null ? pendingFailReason : reason;
        pendingFailReason = null;
        if (!disconnectNotified) {
            disconnectNotified = true;
            log.debug("session down: " + why);
            if (listener != null)
                listener.onDisconnected(why);
        }
    }

    private void countUnknown(String detail) {
        unknownFrameCount++;
        log.warn("unparseable/unknown frame (" + unknownFrameCount + "): " + detail);
    }
}
