// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.atakmap.android.meshcore.companion.CompanionParseException.Reason;
import com.atakmap.android.meshcore.mctak.Wire;

/**
 * Builders against hand-computed golden byte arrays (protocol-notes.md offsets, verified
 * against MyMesh.cpp), and parser round-trips including truncation rejection.
 */
public class FramesTest {

    // ---- Builders vs golden hex ----

    @Test
    public void deviceQueryGolden() {
        assertEquals("1608", Wire.toHex(CompanionFrames.deviceQuery(8)));
    }

    @Test
    public void appStartGolden() {
        // {1, reserved[7], "MCTAK"}
        assertEquals("01000000000000004d4354414b",
                Wire.toHex(CompanionFrames.appStart("MCTAK")));
    }

    @Test
    public void sendChannelDataGolden() {
        // {62, ch 0, path 0xFF flood, data_type 0xFFFF LE, payload}
        assertEquals("3e00ffffffaabb",
                Wire.toHex(CompanionFrames.sendChannelData(0, CompanionFrames.PATH_FLOOD,
                        CompanionFrames.DATA_TYPE_DEV, new byte[] { (byte) 0xAA, (byte) 0xBB })));
    }

    @Test
    public void syncNextMessageGolden() {
        assertEquals("0a", Wire.toHex(CompanionFrames.syncNextMessage()));
    }

    @Test
    public void sendTxtMsgGolden() {
        byte[] prefix = Wire.fromHex("010203040506");
        // {2, txt_type 0, attempt 0, ts 1800000000 LE, prefix[6], "hi"}
        assertEquals("02000000d2496b0102030405066869",
                Wire.toHex(CompanionFrames.sendTxtMsg(CompanionFrames.TXT_TYPE_PLAIN, 0,
                        1800000000L, prefix, "hi")));
    }

    @Test
    public void sendChannelTxtMsgGolden() {
        // {3, TXT_TYPE_PLAIN, ch 1, ts LE, "yo"}
        assertEquals("03000100d2496b796f",
                Wire.toHex(CompanionFrames.sendChannelTxtMsg(1, 1800000000L, "yo")));
    }

    @Test
    public void getContactsGolden() {
        assertEquals("04", Wire.toHex(CompanionFrames.getContacts(null)));
        assertEquals("0478563412", Wire.toHex(CompanionFrames.getContacts(0x12345678L)));
    }

    @Test
    public void setAdvertLatLonGolden() {
        // lat 51.5074 → 51507400 µdeg, lon −0.1278 → −127800 µdeg, both i32 LE
        assertEquals("0ec8f01103c80cfeff",
                Wire.toHex(CompanionFrames.setAdvertLatLon(51.5074, -0.1278)));
    }

    @Test
    public void sendSelfAdvertGolden() {
        assertEquals("0701", Wire.toHex(CompanionFrames.sendSelfAdvert(true)));
        assertEquals("0700", Wire.toHex(CompanionFrames.sendSelfAdvert(false)));
    }

    @Test
    public void getChannelGolden() {
        assertEquals("1f03", Wire.toHex(CompanionFrames.getChannel(3)));
    }

    @Test
    public void setDeviceTimeGolden() {
        assertEquals("0600d2496b", Wire.toHex(CompanionFrames.setDeviceTime(1800000000L)));
    }

    // ---- Builder validation ----

    @Test
    public void sendChannelDataValidation() {
        byte[] max = new byte[CompanionFrames.MAX_CHANNEL_DATA_LENGTH]; // 167 — fits
        assertEquals(5 + 167,
                CompanionFrames.sendChannelData(0, CompanionFrames.PATH_FLOOD, 0xFFFF, max).length);
        expectIae(new Runnable() {
            @Override
            public void run() { // 168 B payload
                CompanionFrames.sendChannelData(0, CompanionFrames.PATH_FLOOD, 0xFFFF, new byte[168]);
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() { // data_type 0 is DATA_TYPE_RESERVED
                CompanionFrames.sendChannelData(0, CompanionFrames.PATH_FLOOD, 0, new byte[1]);
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() { // explicit multi-hop paths unsupported by this builder
                CompanionFrames.sendChannelData(0, 3, 0xFFFF, new byte[1]);
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() {
                CompanionFrames.sendChannelData(256, CompanionFrames.PATH_FLOOD, 0xFFFF, new byte[1]);
            }
        });
    }

    @Test
    public void otherBuilderValidation() {
        expectIae(new Runnable() {
            @Override
            public void run() {
                CompanionFrames.deviceQuery(256);
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() { // prefix must be exactly 6 bytes
                CompanionFrames.sendTxtMsg(0, 0, 1L, new byte[5], "x");
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() { // firmware requires at least one text byte
                CompanionFrames.sendTxtMsg(0, 0, 1L, new byte[6], "");
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() {
                CompanionFrames.setAdvertLatLon(90.1, 0);
            }
        });
        expectIae(new Runnable() {
            @Override
            public void run() {
                CompanionFrames.setDeviceTime(-1);
            }
        });
    }

    private static void expectIae(Runnable r) {
        try {
            r.run();
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }
    }

    // ---- Parsers ----

    static byte[] deviceInfoFrame(int fwVerCode) {
        byte[] f = new byte[82];
        f[0] = CompanionFrames.RESP_CODE_DEVICE_INFO;
        f[1] = (byte) fwVerCode;
        f[2] = 100;                       // max_contacts / 2
        f[3] = 8;                         // max_channels
        Wire.putU32(f, 4, 123456);        // ble_pin
        putCString(f, 8, "19 Jul 2026");  // build_date[12]
        putCString(f, 20, "Heltec V3");   // manufacturer[40]
        putCString(f, 60, "v1.16.0");     // fw_version[20]
        f[80] = 0;                        // client_repeat
        f[81] = 1;                        // path_hash_mode
        return f;
    }

    static byte[] selfInfoFrame() {
        byte[] name = "Alice".getBytes(StandardCharsets.UTF_8);
        byte[] f = new byte[SelfInfo.MIN_LEN + name.length];
        f[0] = CompanionFrames.RESP_CODE_SELF_INFO;
        f[1] = 1;                          // adv_type ADV_TYPE_CHAT
        f[2] = 22;                         // tx_power_dbm
        f[3] = 30;                         // max_tx_power
        for (int i = 0; i < 32; i++)
            f[4 + i] = (byte) i;           // pub_key
        Wire.putI32(f, 36, 51507400);      // lat ×1e6
        Wire.putI32(f, 40, -127800);       // lon ×1e6
        f[44] = 1;                         // multi_acks
        f[45] = 1;                         // advert_loc_policy
        f[46] = 0x15;                      // telemetry_modes
        f[47] = 0;                         // manual_add_contacts
        Wire.putU32(f, 48, 915000);        // freq_khz
        Wire.putU32(f, 52, 250000);        // bw_hz
        f[56] = 10;                        // sf
        f[57] = 5;                         // cr
        System.arraycopy(name, 0, f, SelfInfo.MIN_LEN, name.length);
        return f;
    }

    private static void putCString(byte[] b, int off, String s) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(raw, 0, b, off, raw.length);
    }

    @Test
    public void deviceInfoParse() throws Exception {
        DeviceInfo d = DeviceInfo.parse(deviceInfoFrame(13));
        assertEquals(13, d.fwVerCode);
        assertEquals(200, d.maxContacts);
        assertEquals(8, d.maxChannels);
        assertEquals(123456, d.blePin);
        assertEquals("19 Jul 2026", d.buildDate);
        assertEquals("Heltec V3", d.manufacturer);
        assertEquals("v1.16.0", d.fwVersion);
        assertEquals(0, d.clientRepeat);
        assertEquals(1, d.pathHashMode);

        // v8 firmware sends 80 bytes (no client_repeat / path_hash_mode) — still parses.
        DeviceInfo v8 = DeviceInfo.parse(Wire.slice(deviceInfoFrame(8), 0, 80));
        assertEquals(8, v8.fwVerCode);
        assertEquals("v1.16.0", v8.fwVersion);
        assertEquals(0, v8.pathHashMode);

        // The gate must read fw_ver_code from even a minimal frame.
        assertEquals(2, DeviceInfo.parse(new byte[] { 13, 2 }).fwVerCode);

        expectReason(Reason.TRUNCATED, new byte[] { 13 });
        try {
            DeviceInfo.parse(new byte[] { 5, 13 });
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.BAD_CODE, e.reason);
        }
    }

    private static void expectReason(Reason want, byte[] frame) {
        try {
            DeviceInfo.parse(frame);
            fail("expected " + want);
        } catch (CompanionParseException e) {
            assertEquals(want, e.reason);
        }
    }

    @Test
    public void selfInfoParse() throws Exception {
        SelfInfo s = SelfInfo.parse(selfInfoFrame());
        assertEquals(1, s.advType);
        assertEquals(22, s.txPowerDbm);
        assertEquals(30, s.maxTxPower);
        assertEquals(32, s.pubKey.length);
        assertEquals(7, s.pubKey[7]);
        assertEquals(51.5074, s.latDeg(), 1e-6);
        assertEquals(-0.1278, s.lonDeg(), 1e-6);
        assertEquals(1, s.multiAcks);
        assertEquals(915000, s.freqKhz);
        assertEquals(250000, s.bwHz);
        assertEquals(10, s.sf);
        assertEquals(5, s.cr);
        assertEquals("Alice", s.nodeName);

        // tx_power_dbm is signed (int8_t, firmware accepts −9..MAX_LORA_TX_POWER):
        // a radio set to −5 dBm must not parse as 251.
        byte[] neg = selfInfoFrame();
        neg[2] = (byte) -5;
        assertEquals(-5, SelfInfo.parse(neg).txPowerDbm);

        // Empty node name is legal (frame is exactly MIN_LEN).
        assertEquals("", SelfInfo.parse(Wire.slice(selfInfoFrame(), 0, SelfInfo.MIN_LEN)).nodeName);

        try {
            SelfInfo.parse(Wire.slice(selfInfoFrame(), 0, SelfInfo.MIN_LEN - 1));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
    }

    @Test
    public void contactFrameParse() throws Exception {
        byte[] f = new byte[ContactFrame.FRAME_LEN];
        f[0] = CompanionFrames.RESP_CODE_CONTACT;
        for (int i = 0; i < 32; i++)
            f[1 + i] = (byte) 0xAB;        // pub_key
        f[33] = 1;                         // type
        f[34] = 0;                         // flags
        f[35] = (byte) 0xFF;               // out_path_len: unknown
        putCString(f, 100, "Repeater-1");  // name[32]
        Wire.putU32(f, 132, 1700000000L);  // last_advert
        Wire.putI32(f, 136, 51507400);     // gps_lat
        Wire.putI32(f, 140, -127800);      // gps_lon
        Wire.putU32(f, 144, 1700000100L);  // lastmod

        ContactFrame c = ContactFrame.parse(f);
        assertEquals(CompanionFrames.RESP_CODE_CONTACT, c.code);
        assertEquals((byte) 0xAB, c.pubKey[31]);
        assertEquals(1, c.type);
        assertEquals(ContactFrame.PATH_UNKNOWN, c.outPathLen);
        assertEquals(64, c.outPath.length);
        assertEquals("Repeater-1", c.name);
        assertEquals(1700000000L, c.lastAdvert);
        assertEquals(51.5074, c.latDeg(), 1e-6);
        assertEquals(-0.1278, c.lonDeg(), 1e-6);
        assertEquals(1700000100L, c.lastmod);

        // Same layout under PUSH_CODE_NEW_ADVERT.
        f[0] = (byte) CompanionFrames.PUSH_CODE_NEW_ADVERT;
        assertEquals(CompanionFrames.PUSH_CODE_NEW_ADVERT, ContactFrame.parse(f).code);

        try {
            ContactFrame.parse(Wire.slice(f, 0, ContactFrame.FRAME_LEN - 1));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
        f[0] = 5;
        try {
            ContactFrame.parse(f);
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.BAD_CODE, e.reason);
        }
    }

    @Test
    public void channelDataRecvParse() throws Exception {
        // {27, snr −2 dB (×4 = −8), rsv, rsv, ch 2, path 0xFF, data_type 0xFFFF, len 3, data}
        byte[] f = Wire.fromHex("1bf80000" + "02ff" + "ffff" + "03" + "aabbcc");
        ChannelDataRecv d = ChannelDataRecv.parse(f);
        assertEquals(-2.0, d.snrDb(), 0);
        assertEquals(2, d.channelIdx);
        assertEquals(0xFF, d.pathLen);
        assertEquals(0xFFFF, d.dataType);
        assertArrayEquals(Wire.fromHex("aabbcc"), d.data);

        try { // declared data_len runs past the frame
            ChannelDataRecv.parse(Wire.fromHex("1bf8000002ffffff0aaabbcc"));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.LENGTH_OVERRUN, e.reason);
        }
        try {
            ChannelDataRecv.parse(Wire.fromHex("1bf8000002ffffff"));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
    }

    @Test
    public void channelMsgRecvV3Parse() throws Exception {
        // {17, snr 2 dB (×4 = 8), rsv, rsv, ch 0, path 3, TXT_TYPE_PLAIN, ts, "Bob: hi"}
        byte[] f = Wire.concat(Wire.fromHex("11080000" + "0003" + "00" + "00d2496b"),
                "Bob: hi".getBytes(StandardCharsets.UTF_8));
        ChannelMsgRecvV3 m = ChannelMsgRecvV3.parse(f);
        assertEquals(2.0, m.snrDb(), 0);
        assertEquals(0, m.channelIdx);
        assertEquals(3, m.pathLen);
        assertEquals(CompanionFrames.TXT_TYPE_PLAIN, m.txtType);
        assertEquals(1800000000L, m.senderTimestamp);
        assertEquals("Bob: hi", m.text);

        try {
            ChannelMsgRecvV3.parse(Wire.fromHex("110800000003" + "0000d249"));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
    }

    @Test
    public void contactMsgRecvV3Parse() throws Exception {
        // {16, snr, rsv, rsv, prefix[6], path 0xFF, TXT_TYPE_PLAIN, ts, "yo"}
        byte[] plain = Wire.concat(
                Wire.fromHex("10040000" + "010203040506" + "ff" + "00" + "00d2496b"),
                "yo".getBytes(StandardCharsets.UTF_8));
        ContactMsgRecvV3 m = ContactMsgRecvV3.parse(plain);
        assertEquals(1.0, m.snrDb(), 0);
        assertArrayEquals(Wire.fromHex("010203040506"), m.pubKeyPrefix);
        assertEquals(0xFF, m.pathLen);
        assertEquals(CompanionFrames.TXT_TYPE_PLAIN, m.txtType);
        assertEquals(1800000000L, m.senderTimestamp);
        assertNull(m.signerPrefix);
        assertEquals("yo", m.text);

        // Signed messages carry a 4-byte signer prefix between timestamp and text
        // (queueMessage 'extra' — not in the protocol notes, but in the firmware).
        byte[] signed = Wire.concat(
                Wire.fromHex("10040000" + "010203040506" + "ff" + "02" + "00d2496b" + "cafebabe"),
                "yo".getBytes(StandardCharsets.UTF_8));
        ContactMsgRecvV3 sm = ContactMsgRecvV3.parse(signed);
        assertEquals(CompanionFrames.TXT_TYPE_SIGNED_PLAIN, sm.txtType);
        assertArrayEquals(Wire.fromHex("cafebabe"), sm.signerPrefix);
        assertEquals("yo", sm.text);

        try { // signed but no room for the signer prefix
            ContactMsgRecvV3.parse(Wire.fromHex("10040000010203040506ff0200d2496b"));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
    }

    @Test
    public void sentConfirmationParse() throws Exception {
        // {6, flood 1, expected_ack 0xCAFEBABE, est_timeout 5000}
        SentConfirmation s = SentConfirmation.parse(Wire.fromHex("0601" + "bebafeca" + "88130000"));
        assertTrue(s.flood);
        assertEquals(0xCAFEBABEL, s.expectedAck);
        assertEquals(5000L, s.estTimeoutMillis);

        try {
            SentConfirmation.parse(Wire.fromHex("0601bebafeca881300"));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
    }

    @Test
    public void sendConfirmedPushParse() throws Exception {
        // {0x82, ack_crc 0xCAFEBABE, round_trip 1234}
        SendConfirmedPush p = SendConfirmedPush.parse(Wire.fromHex("82" + "bebafeca" + "d2040000"));
        assertEquals(0xCAFEBABEL, p.ackCrc);
        assertEquals(1234L, p.roundTripMillis);

        try {
            SendConfirmedPush.parse(Wire.fromHex("82bebafecad20400"));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
    }

    @Test
    public void channelInfoParse() throws Exception {
        byte[] f = new byte[ChannelInfo.FRAME_LEN];
        f[0] = CompanionFrames.RESP_CODE_CHANNEL_INFO;
        f[1] = 0;
        putCString(f, 2, "Public");
        for (int i = 0; i < 16; i++)
            f[34 + i] = (byte) (0x10 + i);
        ChannelInfo ci = ChannelInfo.parse(f);
        assertEquals(0, ci.channelIdx);
        assertEquals("Public", ci.name);
        assertEquals(16, ci.secret.length);
        assertEquals(0x1F, ci.secret[15]);

        try {
            ChannelInfo.parse(Wire.slice(f, 0, ChannelInfo.FRAME_LEN - 1));
            fail();
        } catch (CompanionParseException e) {
            assertEquals(Reason.TRUNCATED, e.reason);
        }
        assertFalse(ci.name.isEmpty());
    }
}
