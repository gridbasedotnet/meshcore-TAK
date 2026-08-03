// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/** Header rules (§3), every single-datagram kind (§5), and the spec's Appendix A anchor. */
public class WireKindsTest {

    // ---- Appendix A: the hand-computed PLI vector ----

    private static final String PLI_APPENDIX_A_HEX =
            "544b0001deadbeef0201" +      // header: magic, ver 0, kind PLI, sender, seq 0x0102
            "00d2496b" +                  // ts 1800000000
            "d067b31e" +                  // lat 515074000
            "d07fecff" +                  // lon −1278000
            "0c04" +                      // alt 1036 (36 m + 1000)
            "2d" +                        // course 45 (90° / 2)
            "03" +                        // speed 3 (1.5 m/s × 2)
            "55" +                        // battery 85
            "90";                         // team Cyan (9) | role Team Member (0)

    @Test
    public void pliAppendixAEncode() {
        Pli pli = Pli.of(1800000000L, 51.5074, -0.1278, 36, 90, 1.5, 85, 9, 0);
        Header h = new Header(Mctak.KIND_PLI, 0xDEADBEEF, 0x0102);
        byte[] datagram = h.datagram(pli.encodeBody());
        assertEquals(28, datagram.length);
        assertEquals(PLI_APPENDIX_A_HEX, Wire.toHex(datagram));
    }

    @Test
    public void pliAppendixADecode() throws Exception {
        byte[] datagram = Wire.fromHex(PLI_APPENDIX_A_HEX);
        Header h = Header.parse(datagram);
        assertEquals(Mctak.KIND_PLI, h.kind);
        assertEquals(0xDEADBEEF, h.sender);
        assertEquals(0x0102, h.seq);
        assertFalse(h.enc());
        assertEquals("deadbeef", Mctak.hex8(h.sender));
        assertEquals("MCTAK-deadbeef", Mctak.derivedUid(h.sender));
        Pli pli = Pli.decodeBody(Header.body(datagram));
        assertEquals(1800000000L, pli.ts);
        assertEquals(51.5074, pli.latDeg(), 1e-7);
        assertEquals(-0.1278, pli.lonDeg(), 1e-7);
        assertEquals(36.0, pli.altHaeM(), 0);
        assertEquals(90.0, pli.courseDeg(), 0);
        assertEquals(1.5, pli.speedMps(), 0);
        assertEquals(85, pli.battery);
        assertEquals(9, pli.team());
        assertEquals(0, pli.role());
    }

    @Test
    public void pliUnknownFields() throws Exception {
        Pli pli = Pli.of(1L, 0, 0, Double.NaN, Double.NaN, Double.NaN, -1, 15, 15);
        assertEquals(Pli.ALT_UNKNOWN, pli.alt);
        assertEquals(Pli.COURSE_UNKNOWN, pli.course);
        assertEquals(Pli.SPEED_UNKNOWN, pli.speed);
        assertEquals(Pli.BATTERY_UNKNOWN, pli.battery);
        Pli back = Pli.decodeBody(pli.encodeBody());
        assertTrue(Double.isNaN(back.altHaeM()));
        assertTrue(Double.isNaN(back.courseDeg()));
        assertTrue(Double.isNaN(back.speedMps()));
    }

    /** §4.3: receivers ignore trailing body bytes beyond the fields they parse. */
    @Test
    public void pliTrailingAppendIgnored() throws Exception {
        Pli pli = Pli.of(2L, 1.0, 2.0, 100, 0, 0, 50, 8, 1);
        byte[] extended = Wire.concat(pli.encodeBody(), new byte[] { 1, 2, 3 });
        assertEquals(pli.lat7, Pli.decodeBody(extended).lat7);
    }

    // ---- Header parse rules, in spec order ----

    private static void expectReason(Reason want, byte[] datagram) {
        try {
            Header.parse(datagram);
            fail("expected " + want);
        } catch (MctakParseException e) {
            assertEquals(want, e.reason);
        }
    }

    @Test
    public void headerParseRules() throws Exception {
        byte[] good = new Header(Mctak.KIND_PLI, 1, 1).datagram(new byte[18]);
        Header.parse(good);

        expectReason(Reason.TRUNCATED, new byte[9]);

        byte[] badMagic = good.clone();
        badMagic[0] = 0x00;
        expectReason(Reason.BAD_MAGIC, badMagic);

        byte[] badVer = good.clone();
        badVer[2] = 0x10; // version nibble 1 > supported 0
        expectReason(Reason.BAD_VERSION, badVer);

        byte[] kindZero = good.clone();
        kindZero[3] = 0x00;
        expectReason(Reason.BAD_KIND, kindZero);

        byte[] kindGuard = good.clone();
        kindGuard[3] = (byte) 0xF0;
        expectReason(Reason.BAD_KIND, kindGuard);

        // Unknown-but-valid kinds (0x08–0x7F) parse; ignoring them is the dispatcher's job.
        byte[] unknownKind = good.clone();
        unknownKind[3] = 0x08;
        assertEquals(0x08, Header.parse(unknownKind).kind);

        // Reserved flag bits 1–3: ignore on receive.
        byte[] reservedFlags = good.clone();
        reservedFlags[2] = 0x0E;
        assertFalse(Header.parse(reservedFlags).enc());
    }

    // ---- GEOCHAT ----

    @Test
    public void geoChatThreeScopes() throws Exception {
        GeoChat bcast = GeoChat.broadcast(1000L, 0x0BADF00D, "hello mesh");
        GeoChat back = GeoChat.decodeBody(bcast.encodeBody());
        assertEquals(GeoChat.SCOPE_BROADCAST, back.scope);
        assertEquals("hello mesh", back.text);
        assertEquals(0x0BADF00D, back.msgId);

        GeoChat direct = GeoChat.direct(1000L, 7, 0xCAFEBABE, "psst");
        back = GeoChat.decodeBody(direct.encodeBody());
        assertEquals(GeoChat.SCOPE_DIRECT, back.scope);
        assertEquals(0xCAFEBABE, back.dest);
        assertEquals("psst", back.text);

        GeoChat room = GeoChat.room(1000L, 8, "ops", "rally at CP1");
        back = GeoChat.decodeBody(room.encodeBody());
        assertEquals(GeoChat.SCOPE_ROOM, back.scope);
        assertEquals("ops", back.room);
        assertEquals("rally at CP1", back.text);

        assertEquals("MCTAK.deadbeef.00000008", room.messageUid(0xDEADBEEF));
    }

    /** §5.2 text caps: broadcast 147, direct 143, room 146 − room_len; ENC subtracts 23. */
    @Test
    public void geoChatTextCaps() {
        assertEquals(147, GeoChat.maxTextBytes(GeoChat.SCOPE_BROADCAST, 0, false));
        assertEquals(143, GeoChat.maxTextBytes(GeoChat.SCOPE_DIRECT, 0, false));
        assertEquals(142, GeoChat.maxTextBytes(GeoChat.SCOPE_ROOM, 4, false));
        assertEquals(124, GeoChat.maxTextBytes(GeoChat.SCOPE_BROADCAST, 0, true));

        // A max-size broadcast text exactly fills BODY_MAX.
        char[] fill = new char[147];
        java.util.Arrays.fill(fill, 'x');
        GeoChat max = GeoChat.broadcast(1L, 1, new String(fill));
        assertEquals(Mctak.BODY_MAX, max.encodeBody().length);
    }

    /** Oversize chat: same §5.2 body layout survives the transfer path (content type 3). */
    @Test
    public void geoChatOverflowBodyRoundTrip() throws Exception {
        char[] big = new char[200];
        java.util.Arrays.fill(big, 'y');
        GeoChat chat = GeoChat.direct(5L, 42, 0x01020304, new String(big));
        byte[] body = chat.encodeBody();
        assertTrue(body.length > Mctak.BODY_MAX); // would not fit as a single datagram
        GeoChat back = GeoChat.decodeBody(body);
        assertEquals(chat.text, back.text);
        assertEquals(0x01020304, back.dest); // addressing survives the overflow
        assertEquals(42, back.msgId);
    }

    @Test
    public void geoChatMalformed() {
        try {
            GeoChat.decodeBody(Wire.fromHex("00000000" + "01000000" + "03" + "00"));
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.UNKNOWN_SCOPE, e.reason);
        }
        try {
            // broadcast, text_len 50 but only 2 bytes present
            GeoChat.decodeBody(Wire.fromHex("00000000" + "01000000" + "00" + "32" + "abab"));
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.LENGTH_OVERRUN, e.reason);
        }
    }

    // ---- RECEIPT ----

    @Test
    public void receiptRoundTripAndSize() throws Exception {
        Receipt r = new Receipt(Receipt.RTYPE_DELIVERED, 0xDEADBEEF, 0x11223344);
        byte[] body = r.encodeBody();
        assertEquals(Receipt.BODY_LEN, body.length);
        assertEquals(19, new Header(Mctak.KIND_RECEIPT, 1, 1).datagram(body).length);
        Receipt back = Receipt.decodeBody(body);
        assertEquals(r.rtype, back.rtype);
        assertEquals(r.origSender, back.origSender);
        assertEquals(r.msgId, back.msgId);
        try {
            body[0] = 5;
            Receipt.decodeBody(body);
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.UNKNOWN_RTYPE, e.reason);
        }
    }

    // ---- IDENT ----

    @Test
    public void identRoundTrip() throws Exception {
        Ident id = new Ident(1800000000L, Ident.CAP_FRAG_RX | Ident.CAP_ENC, 0x10, 0x90,
                "VIPER-1", "ANDROID-deadbeefcafe");
        byte[] body = id.encodeBody();
        Ident back = Ident.decodeBody(body);
        assertEquals("VIPER-1", back.callsign);
        assertEquals("ANDROID-deadbeefcafe", back.atakUid);
        assertEquals(id.caps, back.caps);
        assertEquals(id.teamRole, back.teamRole);
        assertTrue(new Header(Mctak.KIND_IDENT, 1, 1).datagram(body).length <= 84);
    }

    @Test
    public void identMinimalAndCaps() throws Exception {
        Ident id = new Ident(1L, 0, 0, 0xFF, "", "");
        byte[] body = id.encodeBody();
        assertEquals(10, body.length); // spec minimum
        assertEquals("", Ident.decodeBody(body).callsign);

        // Encoder truncates an over-cap callsign at a codepoint boundary.
        Ident longCs = new Ident(1L, 0, 0, 0, "0123456789abcdef-overflow", "");
        assertEquals(16, Ident.decodeBody(longCs.encodeBody()).callsign.length());

        // A receiver rejects a declared cs_len over the cap.
        byte[] bad = body.clone();
        bad[8] = 17;
        try {
            Ident.decodeBody(bad);
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.FIELD_RANGE, e.reason);
        }
    }

    @Test
    public void utf8TruncationAtCodepointBoundary() {
        // "é" is 2 bytes; cutting at 3 must back off to 2, never mid-codepoint (§1).
        assertEquals(2, Wire.utf8Truncated("éé", 3).length);
        assertEquals(4, Wire.utf8Truncated("éé", 4).length);
        // 4-byte emoji: cap 3 → nothing fits.
        assertEquals(0, Wire.utf8Truncated("😀", 3).length);
    }

    // ---- WHO / XFER_STATUS ----

    @Test
    public void whoRoundTripAndSize() throws Exception {
        Who who = new Who(0xDEADBEEF);
        assertEquals(14, new Header(Mctak.KIND_WHO, 1, 1).datagram(who.encodeBody()).length);
        assertEquals(0xDEADBEEF, Who.decodeBody(who.encodeBody()).target);
        assertEquals(Who.TARGET_ALL, Who.decodeBody(new Who(0).encodeBody()).target);
    }

    @Test
    public void xferStatusRoundTripAndSize() throws Exception {
        XferStatus prog = XferStatus.progress(0xDEADBEEF, 0x1234, 19);
        byte[] body = prog.encodeBody();
        assertEquals(XferStatus.BODY_LEN, body.length);
        assertEquals(23, new Header(Mctak.KIND_XFER_STATUS, 1, 1).datagram(body).length);
        XferStatus back = XferStatus.decodeBody(body);
        assertFalse(back.complete());
        assertEquals(0, back.crcEcho);
        assertEquals(19, back.received);

        XferStatus done = XferStatus.complete(0xDEADBEEF, 0x1234, 0xCBF43926L, 28);
        back = XferStatus.decodeBody(done.encodeBody());
        assertTrue(back.complete());
        assertEquals(0xCBF43926L, back.crcEcho);
        assertEquals(0xDEADBEEF, back.origSender);
    }
}
