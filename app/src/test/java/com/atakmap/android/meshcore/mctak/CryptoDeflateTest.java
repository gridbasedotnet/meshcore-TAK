// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/** §7 raw DEFLATE, §11 ENC / OBJENC / PBKDF2, and the CRC-32 check value. */
public class CryptoDeflateTest {

    private static final String COT_XML =
            "<?xml version='1.0' encoding='UTF-8' standalone='yes'?>"
            + "<event version='2.0' uid='MCTAK-deadbeef' type='a-f-G-U-C' how='m-g'"
            + " time='2026-07-27T06:00:00Z' start='2026-07-27T06:00:00Z'"
            + " stale='2026-07-27T06:10:00Z'>"
            + "<point lat='51.5074' lon='-0.1278' hae='36.0' ce='9999999.0' le='9999999.0'/>"
            + "<detail><contact callsign='VIPER-1'/><__group name='Cyan' role='Team Member'/>"
            + "</detail></event>";

    /** §1: CRC-32/ISO-HDLC check value. */
    @Test
    public void crc32CheckValue() {
        byte[] check = "123456789".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0xCBF43926L, MctakObject.crc32(check, check.length));
    }

    @Test
    public void deflateRoundTripAndRatio() throws Exception {
        // The §7 3–5× ratio claim is for typical ~1.5 KiB CoT; this sample is small, so
        // just require real shrinkage. Ratio benchmarking happens on captured fixtures.
        byte[] input = COT_XML.getBytes(StandardCharsets.UTF_8);
        byte[] packed = DeflateCodec.deflate(input);
        assertTrue("CoT XML should compress", packed.length < input.length * 0.8);
        assertArrayEquals(input, DeflateCodec.inflate(packed, Mctak.OBJ_MAX));
    }

    /** §7 sender rule: incompressible input ships scheme 0, never larger-than-input. */
    @Test
    public void compressForSendRule() throws Exception {
        DeflateCodec.Compressed xml =
                DeflateCodec.compressForSend(COT_XML.getBytes(StandardCharsets.UTF_8));
        assertEquals(Mctak.SCHEME_DEFLATE, xml.scheme);

        byte[] noise = FountainTest.patternBytes(256, 77);
        DeflateCodec.Compressed raw = DeflateCodec.compressForSend(noise);
        assertEquals(Mctak.SCHEME_NONE, raw.scheme);
        assertArrayEquals(noise, raw.data);
    }

    /** Whole path a CoT event takes: compress → object → fountain → decode → inflate. */
    @Test
    public void cotObjectEndToEnd() throws Exception {
        byte[] input = COT_XML.getBytes(StandardCharsets.UTF_8);
        DeflateCodec.Compressed c = DeflateCodec.compressForSend(input);
        byte[] object = MctakObject.buildPlain(c.scheme, 0, c.data);
        FountainEncoder enc = new FountainEncoder(0x0777, object);
        FountainDecoder dec = new FountainDecoder(0x0777, object.length);
        for (int i = 0; i < enc.k && !dec.complete(); i++)
            dec.addSymbol(i, enc.symbol(i));
        MctakObject parsed = MctakObject.parsePlain(dec.object());
        assertArrayEquals(input, DeflateCodec.decodePayload(parsed, Mctak.OBJ_MAX));
    }

    @Test
    public void pbkdf2Deterministic() {
        byte[] k1 = MctakCrypto.deriveKey("horse staple".toCharArray(), "tak-ops", 0);
        byte[] k2 = MctakCrypto.deriveKey("horse staple".toCharArray(), "tak-ops", 0);
        byte[] k3 = MctakCrypto.deriveKey("horse staple".toCharArray(), "tak-ops", 1);
        assertEquals(32, k1.length);
        assertArrayEquals(k1, k2);
        assertFalse(java.util.Arrays.equals(k1, k3)); // key_id is in the salt
    }

    /** ENC(PLI) fit proof: 10 + 23 + 18 = 51 B datagram (§11.2). */
    @Test
    public void encPliRoundTrip() throws Exception {
        byte[] key = MctakCrypto.deriveKey("pass".toCharArray(), "chan", 0);
        Pli pli = Pli.of(1800000000L, 51.5074, -0.1278, 36, 90, 1.5, 85, 9, 0);
        Header h = new Header(Mctak.KIND_PLI, 0xDEADBEEF, 0x0102, true);
        byte[] nonceRand = new byte[] { 1, 2, 3, 4, 5, 6 };
        byte[] encBody = MctakCrypto.sealBody(key, 0, h, pli.encodeBody(), nonceRand);
        byte[] datagram = h.datagram(encBody);
        assertEquals(51, datagram.length);

        Header hBack = Header.parse(datagram);
        assertTrue(hBack.enc());
        assertEquals(0, MctakCrypto.encKeyId(Header.body(datagram)));
        byte[] plain = MctakCrypto.openBody(key, hBack, Header.body(datagram));
        assertEquals(51.5074, Pli.decodeBody(plain).latDeg(), 1e-7);
    }

    @Test
    public void encTamperAndWrongKeyRejected() throws Exception {
        byte[] key = MctakCrypto.deriveKey("pass".toCharArray(), "chan", 0);
        byte[] wrongKey = MctakCrypto.deriveKey("wrong".toCharArray(), "chan", 0);
        Header h = new Header(Mctak.KIND_WHO, 0x01020304, 9, true);
        byte[] encBody = MctakCrypto.sealBody(key, 0, h, new Who(0).encodeBody(),
                new byte[6]);
        try {
            MctakCrypto.openBody(wrongKey, h, encBody);
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.ENC_UNDECRYPTABLE, e.reason);
        }
        byte[] tampered = encBody.clone();
        tampered[8] ^= 1;
        try {
            MctakCrypto.openBody(key, h, tampered);
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.ENC_UNDECRYPTABLE, e.reason);
        }
    }

    /** OBJENC: encrypt-then-fountain — CRC verifiable without the key; AAD binds transfer. */
    @Test
    public void objEncRoundTrip() throws Exception {
        byte[] key = MctakCrypto.deriveKey("pass".toCharArray(), "chan", 3);
        byte[] payload = COT_XML.getBytes(StandardCharsets.UTF_8);
        byte[] nonce = FountainTest.patternBytes(12, 99);
        byte[] object = MctakCrypto.buildObjEnc(key, 3, 0xDEADBEEF, 0x1234,
                Mctak.SCHEME_NONE, 0, payload, nonce);
        assertEquals(payload.length + Mctak.OBJENC_OBJ_OVERHEAD, object.length);
        assertTrue(MctakObject.crcOk(object)); // keyless decode verification
        assertEquals(3, MctakCrypto.objEncKeyId(object));

        MctakObject back = MctakCrypto.openObjEnc(key, 0xDEADBEEF, 0x1234, object);
        assertArrayEquals(payload, back.payload);

        // Same object under a different transfer_id fails AAD.
        try {
            MctakCrypto.openObjEnc(key, 0xDEADBEEF, 0x1235, object);
            fail();
        } catch (MctakParseException e) {
            assertEquals(Reason.ENC_UNDECRYPTABLE, e.reason);
        }
    }
}
