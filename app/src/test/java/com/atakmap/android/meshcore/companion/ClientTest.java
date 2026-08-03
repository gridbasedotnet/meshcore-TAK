// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * {@link CompanionClient} FSM over a {@link FakeTransport}: handshake to READY, the
 * firmware version gate, offline-queue drain (including a MSG_WAITING tickle mid-drain),
 * disconnects, timeouts, and unparseable-frame tolerance.
 */
public class ClientTest {

    /** Scheduler whose tasks only run when the test fires them. */
    static class FakeScheduler implements CompanionClient.Scheduler {
        class Task implements Pending {
            final Runnable runnable;
            final long delayMillis;
            boolean cancelled;

            Task(Runnable runnable, long delayMillis) {
                this.runnable = runnable;
                this.delayMillis = delayMillis;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        }

        final List<Task> tasks = new ArrayList<Task>();

        @Override
        public Pending schedule(Runnable task, long delayMillis) {
            Task t = new Task(task, delayMillis);
            tasks.add(t);
            return t;
        }

        /** Runs every not-yet-cancelled task scheduled so far. */
        void fireAll() {
            List<Task> snapshot = new ArrayList<Task>(tasks);
            for (Task t : snapshot)
                if (!t.cancelled)
                    t.runnable.run();
        }
    }

    static class RecordingListener implements CompanionClient.Listener {
        SelfInfo self;
        DeviceInfo device;
        int readyCount;
        final List<ChannelDataRecv> channelData = new ArrayList<ChannelDataRecv>();
        final List<ChannelMsgRecvV3> channelTexts = new ArrayList<ChannelMsgRecvV3>();
        final List<ContactMsgRecvV3> directTexts = new ArrayList<ContactMsgRecvV3>();
        final List<ContactFrame> contacts = new ArrayList<ContactFrame>();
        final List<ChannelInfo> channelInfo = new ArrayList<ChannelInfo>();
        final List<SendConfirmedPush> confirmed = new ArrayList<SendConfirmedPush>();
        final List<Integer> incompatible = new ArrayList<Integer>();
        final List<String> disconnects = new ArrayList<String>();

        @Override
        public void onReady(SelfInfo self, DeviceInfo device) {
            this.self = self;
            this.device = device;
            readyCount++;
        }

        @Override
        public void onChannelData(ChannelDataRecv data) {
            channelData.add(data);
        }

        @Override
        public void onChannelText(ChannelMsgRecvV3 msg) {
            channelTexts.add(msg);
        }

        @Override
        public void onDirectText(ContactMsgRecvV3 msg) {
            directTexts.add(msg);
        }

        @Override
        public void onContact(ContactFrame contact) {
            contacts.add(contact);
        }

        @Override
        public void onChannelInfo(ChannelInfo channel) {
            channelInfo.add(channel);
        }

        @Override
        public void onSendConfirmed(SendConfirmedPush c) {
            confirmed.add(c);
        }

        @Override
        public void onIncompatibleFirmware(int fwVerCode) {
            incompatible.add(fwVerCode);
        }

        @Override
        public void onDisconnected(String reason) {
            disconnects.add(reason);
        }
    }

    private FakeTransport transport;
    private FakeScheduler scheduler;
    private RecordingListener listener;
    private CompanionClient client;

    private static final byte[] NO_MORE = { CompanionFrames.RESP_CODE_NO_MORE_MESSAGES };
    private static final byte[] MSG_WAITING = { (byte) CompanionFrames.PUSH_CODE_MSG_WAITING };
    private static final byte[] SYNC = CompanionFrames.syncNextMessage();
    private static final byte[] CHANNEL_DATA = Wire.fromHex("1bf8000002ffffff03aabbcc");
    private static final byte[] CHANNEL_TEXT = Wire.concat(
            Wire.fromHex("11080000000300" + "00d2496b"),
            "Bob: hi".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private static final byte[] DIRECT_TEXT = Wire.concat(
            Wire.fromHex("10040000010203040506ff00" + "00d2496b"),
            "yo".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    @Before
    public void setUp() {
        transport = new FakeTransport();
        scheduler = new FakeScheduler();
        listener = new RecordingListener();
        client = new CompanionClient(transport, "MCTAK", CompanionLogger.NONE, scheduler);
        client.setListener(listener);
    }

    /** Drives connect → handshake → READY and drains the initial (empty) offline queue. */
    private void reachReady() {
        client.connect();
        assertTrue(transport.connectCalled);
        transport.fireConnected();
        transport.deliver(FramesTest.deviceInfoFrame(13));
        transport.deliver(FramesTest.selfInfoFrame());
        transport.deliver(NO_MORE);
        transport.sent.clear();
    }

    @Test
    public void handshakeToReady() {
        client.connect();
        transport.fireConnected();
        // Step 1: DEVICE_QUERY with app_target_ver 8 goes out immediately.
        assertEquals(1, transport.sent.size());
        assertArrayEquals(CompanionFrames.deviceQuery(CompanionClient.APP_TARGET_VER),
                transport.sent.get(0));
        assertFalse(client.isReady());

        // Step 2: DEVICE_INFO in → APP_START out.
        transport.deliver(FramesTest.deviceInfoFrame(13));
        assertEquals(2, transport.sent.size());
        assertArrayEquals(CompanionFrames.appStart("MCTAK"), transport.sent.get(1));
        assertEquals(0, listener.readyCount);

        // Step 3: SELF_INFO in → READY, and the entering-READY drain kicks off.
        transport.deliver(FramesTest.selfInfoFrame());
        assertTrue(client.isReady());
        assertEquals(1, listener.readyCount);
        assertEquals("Alice", listener.self.nodeName);
        assertEquals(10, listener.self.sf);
        assertEquals(13, listener.device.fwVerCode);
        assertEquals(3, transport.sent.size());
        assertArrayEquals(SYNC, transport.sent.get(2));

        // Empty queue: NO_MORE ends the drain, no further syncs.
        transport.deliver(NO_MORE);
        assertEquals(3, transport.sent.size());
        assertTrue(listener.disconnects.isEmpty());
    }

    @Test
    public void versionGateRejectsOldFirmware() {
        client.connect();
        transport.fireConnected();
        transport.deliver(FramesTest.deviceInfoFrame(7)); // < 8, no CMD_SEND_CHANNEL_DATA
        assertEquals(1, listener.incompatible.size());
        assertEquals(7, (int) listener.incompatible.get(0));
        assertFalse(client.isReady());
        assertFalse(transport.isConnected());
        assertEquals(1, listener.disconnects.size());
        assertTrue(listener.disconnects.get(0).contains("incompatible"));
        // No APP_START was ever sent.
        assertEquals(1, transport.sent.size());
    }

    @Test
    public void offlineQueueDrainWithMidDrainTickle() {
        reachReady();

        // Tickle → one sync out.
        transport.deliver(MSG_WAITING);
        assertEquals(1, transport.sent.size());
        assertArrayEquals(SYNC, transport.sent.get(0));

        // Drained channel datagram → delivered, next sync out.
        transport.deliver(CHANNEL_DATA);
        assertEquals(1, listener.channelData.size());
        assertEquals(0xFFFF, listener.channelData.get(0).dataType);
        assertEquals(2, transport.sent.size());

        // MSG_WAITING mid-drain: at most one outstanding sync — no extra request.
        transport.deliver(MSG_WAITING);
        assertEquals(2, transport.sent.size());

        // Channel text → delivered, drain continues.
        transport.deliver(CHANNEL_TEXT);
        assertEquals(1, listener.channelTexts.size());
        assertEquals("Bob: hi", listener.channelTexts.get(0).text);
        assertEquals(3, transport.sent.size());

        // Direct text → delivered, drain continues.
        transport.deliver(DIRECT_TEXT);
        assertEquals(1, listener.directTexts.size());
        assertEquals("yo", listener.directTexts.get(0).text);
        assertEquals(4, transport.sent.size());

        // Queue empty → drain stops.
        transport.deliver(NO_MORE);
        assertEquals(4, transport.sent.size());

        // A fresh tickle later starts a new drain.
        transport.deliver(MSG_WAITING);
        assertEquals(5, transport.sent.size());
        assertArrayEquals(SYNC, transport.sent.get(4));
        transport.deliver(NO_MORE);
        assertEquals(5, transport.sent.size());
    }

    @Test
    public void corruptDrainedFrameStillContinuesDrain() {
        reachReady();

        transport.deliver(MSG_WAITING);
        assertEquals(1, transport.sent.size());

        // ESP32-style truncated CHANNEL_DATA_RECV (declared data_len overruns the frame,
        // esp32/SerialBLEInterface truncates notifications to ATT_MTU-3): the parse fails,
        // but the drain must still request the next message or the FSM wedges for the
        // rest of the session.
        transport.deliver(Wire.fromHex("1bf8000002ffffff0aaa"));
        assertEquals(1, client.unknownFrameCount());
        assertEquals(2, transport.sent.size());
        assertArrayEquals(SYNC, transport.sent.get(1));

        // Subsequent good frames still flow.
        transport.deliver(CHANNEL_DATA);
        assertEquals(1, listener.channelData.size());
        assertEquals(3, transport.sent.size());
        transport.deliver(NO_MORE);
        assertEquals(3, transport.sent.size());

        // And a later tickle starts a fresh drain — the sync loop is not wedged.
        transport.deliver(MSG_WAITING);
        assertEquals(4, transport.sent.size());
        assertArrayEquals(SYNC, transport.sent.get(3));
        transport.deliver(NO_MORE);
        assertEquals(4, transport.sent.size());
    }

    @Test
    public void legacyDrainedFramesAreSkippedNotWedged() {
        reachReady();
        transport.deliver(MSG_WAITING);
        assertEquals(1, transport.sent.size());

        // Messages queued before our CMD_DEVICE_QUERY are encoded with app_target_ver=0
        // (MyMesh.cpp:861), i.e. the legacy v<3 layouts, codes 7/8. No parser for them:
        // skip, keep draining, and don't count them as unknown.
        transport.deliver(new byte[] { CompanionFrames.RESP_CODE_CONTACT_MSG_RECV, 1, 2, 3 });
        assertEquals(2, transport.sent.size());
        transport.deliver(new byte[] { CompanionFrames.RESP_CODE_CHANNEL_MSG_RECV, 1, 2, 3 });
        assertEquals(3, transport.sent.size());
        assertEquals(0, client.unknownFrameCount());
        transport.deliver(NO_MORE);
        assertEquals(3, transport.sent.size());
        assertTrue(listener.disconnects.isEmpty());
    }

    @Test
    public void throwingListenerCallbackDoesNotWedgeDrain() {
        RecordingListener throwing = new RecordingListener() {
            @Override
            public void onChannelData(ChannelDataRecv data) {
                super.onChannelData(data);
                throw new RuntimeException("listener bug");
            }
        };
        client.setListener(throwing);
        reachReady();

        transport.deliver(MSG_WAITING);
        assertEquals(1, transport.sent.size());
        // The listener throws on delivery — the drain must continue anyway.
        transport.deliver(CHANNEL_DATA);
        assertEquals(1, throwing.channelData.size());
        assertEquals(2, transport.sent.size());
        assertArrayEquals(SYNC, transport.sent.get(1));
        transport.deliver(NO_MORE);
        assertEquals(2, transport.sent.size());
        assertTrue(client.isReady());
        assertTrue(throwing.disconnects.isEmpty());
    }

    @Test
    public void knownRoutinePushesAreNotCountedUnknown() {
        reachReady();

        byte[] advert = new byte[33]; // {0x80, pub_key[32]} — known-contact advert
        advert[0] = (byte) CompanionFrames.PUSH_CODE_ADVERT;
        transport.deliver(advert);
        byte[] pathUpdated = new byte[33]; // {0x81, pub_key[32]}
        pathUpdated[0] = (byte) CompanionFrames.PUSH_CODE_PATH_UPDATED;
        transport.deliver(pathUpdated);
        byte[] deleted = new byte[33]; // {0x8F, pub_key[32]}
        deleted[0] = (byte) CompanionFrames.PUSH_CODE_CONTACT_DELETED;
        transport.deliver(deleted);
        transport.deliver(new byte[] { (byte) CompanionFrames.PUSH_CODE_CONTACTS_FULL });

        assertEquals(0, client.unknownFrameCount());
        assertTrue(client.isReady());
        assertTrue(listener.disconnects.isEmpty());
        // None of them are drain responses, so no SYNC went out either.
        assertEquals(0, transport.sent.size());
    }

    @Test
    public void disconnectDuringHandshake() {
        client.connect();
        transport.fireConnected();
        assertEquals(1, transport.sent.size()); // DEVICE_QUERY out, waiting for DEVICE_INFO
        transport.dropLink("ble gone");
        assertEquals(1, listener.disconnects.size());
        assertEquals("ble gone", listener.disconnects.get(0));
        assertFalse(client.isReady());
        assertFalse(client.sendChannelData(0, 0xFFFF, new byte[] { 1 }));

        // A dangling handshake timer firing later must not double-report.
        scheduler.fireAll();
        assertEquals(1, listener.disconnects.size());
    }

    @Test
    public void handshakeStepTimeout() {
        client.connect();
        transport.fireConnected();
        assertEquals(1, scheduler.tasks.size());
        assertEquals(CompanionClient.HANDSHAKE_STEP_TIMEOUT_MS, scheduler.tasks.get(0).delayMillis);

        // Device never answers DEVICE_QUERY.
        scheduler.fireAll();
        assertEquals(1, listener.disconnects.size());
        assertTrue(listener.disconnects.get(0).contains("timeout"));
        assertFalse(client.isReady());
        assertFalse(transport.isConnected());
    }

    @Test
    public void staleTimersAreHarmlessAfterReady() {
        reachReady();
        // Both handshake-step timers were armed; neither may fire an effect now.
        scheduler.fireAll();
        assertTrue(client.isReady());
        assertTrue(listener.disconnects.isEmpty());
    }

    @Test
    public void unparseableFramesAreCountedNotFatal() {
        reachReady();

        transport.deliver(new byte[] { 0x70, 1, 2 });               // unknown code
        transport.deliver(Wire.fromHex("1bf8000002ffffff0aaa"));    // CHANNEL_DATA_RECV overrun
        transport.deliver(new byte[] { CompanionFrames.RESP_CODE_CONTACT, 1, 2, 3 }); // truncated
        assertEquals(3, client.unknownFrameCount());
        assertTrue(client.isReady());
        assertTrue(listener.disconnects.isEmpty());

        // Session still fully functional.
        assertTrue(client.sendChannelData(0, 0xFFFF, new byte[] { 42 }));
        assertArrayEquals(Wire.fromHex("3e00ffffff2a"),
                transport.sent.get(transport.sent.size() - 1));
    }

    @Test
    public void readySendsAndPushes() {
        reachReady();

        assertTrue(client.sendSelfAdvert(true));
        assertArrayEquals(CompanionFrames.sendSelfAdvert(true), transport.sent.get(0));
        assertTrue(client.setAdvertLatLon(51.5074, -0.1278));
        assertTrue(client.requestContacts(null));
        assertArrayEquals(CompanionFrames.getContacts(null), transport.sent.get(2));

        // Contact frame (new-advert push) → onContact.
        byte[] contact = new byte[ContactFrame.FRAME_LEN];
        contact[0] = (byte) CompanionFrames.PUSH_CODE_NEW_ADVERT;
        transport.deliver(contact);
        assertEquals(1, listener.contacts.size());

        // ACK push → onSendConfirmed.
        transport.deliver(Wire.fromHex("82bebafecad2040000"));
        assertEquals(1, listener.confirmed.size());
        assertEquals(0xCAFEBABEL, listener.confirmed.get(0).ackCrc);

        // Sends refused when transport rejects.
        transport.acceptSends = false;
        assertFalse(client.sendChannelData(0, 0xFFFF, new byte[] { 1 }));
    }

    @Test
    public void localDisconnectReportsOnce() {
        reachReady();
        client.disconnect();
        assertEquals(1, listener.disconnects.size());
        assertTrue(listener.disconnects.get(0).contains("disconnect requested"));
        assertFalse(client.isReady());
        // Idempotent.
        client.disconnect();
        assertEquals(1, listener.disconnects.size());
    }
}
