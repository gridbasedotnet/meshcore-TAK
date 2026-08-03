// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Before;
import org.junit.Test;

import com.atakmap.android.meshcore.engine.OutboundClassifier.Route;
import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.android.meshcore.mctak.Mctak;

/**
 * {@link CotOutboundClassifier} routing table (§10) plus the §5.2 chat overflow boundary
 * at the exact byte budgets. The overflow split itself lives in the facade (chat arrives
 * via the typed request, the classifier never sees it — DESIGN.md), and the facade's one
 * gate is {@code HDR_LEN + body ≤ MAX_DATAGRAM} (§1, single size authority); the boundary
 * tests here pin that arithmetic to the spec's stated budgets — broadcast 147, direct
 * 143, room 146 − room_len, ENC −23 — via {@link GeoChat#maxTextBytes} and real encodes.
 */
public class CotOutboundClassifierTest {

    private static final String SELF_UID = "ANDROID-352xyz";

    private CotOutboundClassifier classifier;

    @Before
    public void setUp() {
        classifier = new CotOutboundClassifier();
        classifier.setSelfMarkerUid(SELF_UID);
    }

    private Route classify(String type, String uid) {
        return classifier.classify(type, uid, xml(type, uid, ""));
    }

    private static byte[] xml(String type, String uid, String detailExtra) {
        return ("<event version=\"2.0\" type=\"" + type + "\" uid=\"" + uid
                + "\"><point lat=\"0\" lon=\"0\"/><detail>" + detailExtra
                + "</detail></event>").getBytes(StandardCharsets.UTF_8);
    }

    // ---- §10 routing table ----

    @Test
    public void genericCotRidesTheTransferPath() {
        assertEquals(Route.TRANSFER_COT, classify("a-f-G-U-C", "OTHER-1"));
        assertEquals(Route.TRANSFER_COT, classify("a-h-A-M-F-U-M", "TRACK-9"));
        assertEquals(Route.TRANSFER_COT, classify("b-m-p-s-p-i", "SPI-1"));
        assertEquals(Route.TRANSFER_COT, classify("u-d-f", "DRAWING-3"));
    }

    @Test
    public void selfMarkerDropped() {
        assertEquals(Route.DROP_SELF_MARKER, classify("a-f-G-U-C", SELF_UID));
        // Another marker of the same type is not the self marker.
        assertEquals(Route.TRANSFER_COT, classify("a-f-G-U-C", "SOMEONE-ELSE"));
    }

    @Test
    public void selfMarkerUnsetMatchesNothing() {
        classifier.setSelfMarkerUid(null);
        assertEquals(Route.TRANSFER_COT, classify("a-f-G-U-C", SELF_UID));
    }

    @Test
    public void chatFamilyDropped() {
        assertEquals(Route.DROP_CHAT_PATH, classify("b-t-f", "GeoChat.x.y"));
        assertEquals(Route.DROP_CHAT_PATH, classify("b-t-f-d", "delivered-1"));
        assertEquals(Route.DROP_CHAT_PATH, classify("b-t-f-r", "read-1"));
        // Prefix must be the type or a dash subtype — not a lexical accident.
        assertEquals(Route.TRANSFER_COT, classify("b-t-fx", "NOT-CHAT"));
        assertEquals(Route.TRANSFER_COT, classify("b-t", "NOT-CHAT-2"));
    }

    @Test
    public void pliChatOnlyPrefDropsGenericCot() {
        classifier.setPliChatOnly(true);
        assertEquals(Route.DROP_PREF, classify("a-f-G-U-C", "OTHER-1"));
        assertEquals(Route.DROP_PREF, classify("u-d-f", "DRAWING-3"));
        // More specific reasons still win over the pref.
        assertEquals(Route.DROP_SELF_MARKER, classify("a-f-G-U-C", SELF_UID));
        assertEquals(Route.DROP_CHAT_PATH, classify("b-t-f", "GeoChat.x.y"));
        classifier.setPliChatOnly(false);
        assertEquals(Route.TRANSFER_COT, classify("a-f-G-U-C", "OTHER-1"));
    }

    // ---- §9.4 loop-guard marker ----

    @Test
    public void loopMarkerDropped() {
        assertEquals(Route.DROP_LOOP_MARKER, classifier.classify("a-f-G-U-C", "OTHER-1",
                xml("a-f-G-U-C", "OTHER-1", "<__meshcore/>")));
        assertEquals("serializer variant with space", Route.DROP_LOOP_MARKER,
                classifier.classify("a-f-G-U-C", "OTHER-1",
                        xml("a-f-G-U-C", "OTHER-1", "<__meshcore />")));
        assertEquals("open/close pair variant", Route.DROP_LOOP_MARKER,
                classifier.classify("a-f-G-U-C", "OTHER-1",
                        xml("a-f-G-U-C", "OTHER-1", "<__meshcore></__meshcore>")));
    }

    @Test
    public void loopMarkerWinsOverEveryOtherRoute() {
        classifier.setPliChatOnly(true);
        assertEquals(Route.DROP_LOOP_MARKER, classifier.classify("a-f-G-U-C", SELF_UID,
                xml("a-f-G-U-C", SELF_UID, "<__meshcore/>")));
        assertEquals(Route.DROP_LOOP_MARKER, classifier.classify("b-t-f", "chat-1",
                xml("b-t-f", "chat-1", "<__meshcore/>")));
    }

    @Test
    public void loopMarkerPrefixAloneDoesNotMatch() {
        assertEquals("longer element name sharing the prefix", Route.TRANSFER_COT,
                classifier.classify("a-f-G-U-C", "OTHER-1",
                        xml("a-f-G-U-C", "OTHER-1", "<__meshcorex/>")));
        assertEquals("truncated at end of buffer", Route.TRANSFER_COT,
                classifier.classify("a-f-G-U-C", "OTHER-1",
                        "<detail><__meshcore".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void nullFieldsClassifyAsTransfer() {
        assertEquals(Route.TRANSFER_COT, classifier.classify(null, null, null));
        assertEquals(Route.TRANSFER_COT,
                classifier.classify(null, "OTHER-1", xml("x", "OTHER-1", "")));
    }

    // ---- §5.2 overflow boundary at exact byte budgets ----
    // Facade gate: HDR_LEN + encodeBody().length ≤ MAX_DATAGRAM ⇒ single GEOCHAT datagram;
    // one byte more ⇒ transfer path content 3. The budgets below are the spec's numbers.

    @Test
    public void broadcastTextBudgetIs147() {
        assertEquals(147, GeoChat.maxTextBytes(GeoChat.SCOPE_BROADCAST, 0, false));
        GeoChat atCap = GeoChat.broadcast(1800000000L, 1, ascii(147));
        assertEquals("exactly MAX_DATAGRAM at the cap", Mctak.MAX_DATAGRAM,
                Mctak.HDR_LEN + atCap.encodeBody().length);
        GeoChat overCap = GeoChat.broadcast(1800000000L, 1, ascii(148));
        assertTrue("one byte over overflows to the transfer path",
                Mctak.HDR_LEN + overCap.encodeBody().length > Mctak.MAX_DATAGRAM);
    }

    @Test
    public void directTextBudgetIs143() {
        assertEquals(143, GeoChat.maxTextBytes(GeoChat.SCOPE_DIRECT, 0, false));
        GeoChat atCap = GeoChat.direct(1800000000L, 1, 0xDEADBEEF, ascii(143));
        assertEquals(Mctak.MAX_DATAGRAM, Mctak.HDR_LEN + atCap.encodeBody().length);
        GeoChat overCap = GeoChat.direct(1800000000L, 1, 0xDEADBEEF, ascii(144));
        assertTrue(Mctak.HDR_LEN + overCap.encodeBody().length > Mctak.MAX_DATAGRAM);
    }

    @Test
    public void roomTextBudgetIs146MinusRoomLen() {
        String room = "ops"; // room_len 3 → 143
        assertEquals(143, GeoChat.maxTextBytes(GeoChat.SCOPE_ROOM, 3, false));
        GeoChat atCap = GeoChat.room(1800000000L, 1, room, ascii(143));
        assertEquals(Mctak.MAX_DATAGRAM, Mctak.HDR_LEN + atCap.encodeBody().length);
        GeoChat overCap = GeoChat.room(1800000000L, 1, room, ascii(144));
        assertTrue(Mctak.HDR_LEN + overCap.encodeBody().length > Mctak.MAX_DATAGRAM);
        // Degenerate corners of the formula.
        assertEquals(146, GeoChat.maxTextBytes(GeoChat.SCOPE_ROOM, 0, false));
        assertEquals(146 - GeoChat.ROOM_MAX,
                GeoChat.maxTextBytes(GeoChat.SCOPE_ROOM, GeoChat.ROOM_MAX, false));
    }

    @Test
    public void encSubtracts23FromEveryBudget() {
        assertEquals(147 - Mctak.ENC_OVERHEAD,
                GeoChat.maxTextBytes(GeoChat.SCOPE_BROADCAST, 0, true));
        assertEquals(124, GeoChat.maxTextBytes(GeoChat.SCOPE_BROADCAST, 0, true));
        assertEquals(143 - Mctak.ENC_OVERHEAD,
                GeoChat.maxTextBytes(GeoChat.SCOPE_DIRECT, 0, true));
        // At the ENC cap the sealed datagram is exactly MAX_DATAGRAM (§11.2: body + 23).
        GeoChat atCap = GeoChat.broadcast(1800000000L, 1, ascii(124));
        assertEquals(Mctak.MAX_DATAGRAM,
                Mctak.HDR_LEN + atCap.encodeBody().length + Mctak.ENC_OVERHEAD);
    }

    private static String ascii(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++)
            sb.append('a');
        return sb.toString();
    }
}
