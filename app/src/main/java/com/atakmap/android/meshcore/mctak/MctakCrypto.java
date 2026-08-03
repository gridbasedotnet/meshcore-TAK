// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * Optional app-layer encryption (§11): stock JCE only — AES/GCM/NoPadding with a 12-byte
 * nonce and the full 128-bit tag (the only parameters SunJCE accepts without landmines on
 * Java 8), PBKDF2WithHmacSHA256 for key derivation. The channel PSK remains the real
 * integrity boundary (§11.1); this layer is confidentiality within it.
 */
public final class MctakCrypto {

    public static final int PBKDF2_ITERATIONS = 210000;
    public static final int KEY_LEN = 32;
    public static final int GCM_TAG_BITS = 128;
    public static final int GCM_TAG_LEN = 16;
    public static final int ENC_NONCE_RAND_LEN = 6;
    public static final int OBJENC_NONCE_LEN = 12;

    /** §11.3: PBKDF2-HMAC-SHA256(passphrase, "MCTAK-kdf-v0:" + channel + ":" + key_id, 210k, 32 B). */
    public static byte[] deriveKey(char[] passphrase, String channelName, int keyId) {
        byte[] salt = ("MCTAK-kdf-v0:" + channelName + ":" + keyId)
                .getBytes(StandardCharsets.UTF_8);
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return f.generateSecret(new PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_LEN * 8))
                    .getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        }
    }

    // ---- §11.2: single-datagram kind ENC (header bit 0; never FRAG) ----

    /**
     * Seal a plaintext kind body. Returns the replacement body:
     * key_id(1) ‖ nonce_rand(6) ‖ ct ‖ tag(16). Nonce = sender(4, wire order) ‖ seq(2 LE) ‖
     * nonce_rand; AAD = the full 10-byte header (which must have its ENC bit set).
     */
    public static byte[] sealBody(byte[] key, int keyId, Header header, byte[] plainBody,
            byte[] nonceRand) {
        if (nonceRand.length != ENC_NONCE_RAND_LEN)
            throw new IllegalArgumentException("nonce_rand must be 6 B");
        if (!header.enc())
            throw new IllegalArgumentException("header ENC bit not set");
        if (plainBody.length > Mctak.ENC_BODY_MAX)
            throw new IllegalArgumentException("ENC body " + plainBody.length + " B > "
                    + Mctak.ENC_BODY_MAX);
        byte[] nonce = encNonce(header, nonceRand);
        byte[] ctAndTag = gcm(Cipher.ENCRYPT_MODE, key, nonce, header.encode(), plainBody);
        byte[] out = new byte[1 + ENC_NONCE_RAND_LEN + ctAndTag.length];
        out[0] = (byte) keyId;
        System.arraycopy(nonceRand, 0, out, 1, ENC_NONCE_RAND_LEN);
        System.arraycopy(ctAndTag, 0, out, 1 + ENC_NONCE_RAND_LEN, ctAndTag.length);
        return out;
    }

    /** Reverse of {@link #sealBody}; GCM auth failure → ENC_UNDECRYPTABLE (§11.2). */
    public static byte[] openBody(byte[] key, Header header, byte[] encBody)
            throws MctakParseException {
        if (encBody.length < 1 + ENC_NONCE_RAND_LEN + GCM_TAG_LEN)
            throw new MctakParseException(Reason.TRUNCATED, "ENC body " + encBody.length + " B");
        byte[] nonceRand = Wire.slice(encBody, 1, ENC_NONCE_RAND_LEN);
        byte[] ctAndTag = Wire.slice(encBody, 1 + ENC_NONCE_RAND_LEN,
                encBody.length - 1 - ENC_NONCE_RAND_LEN);
        try {
            return gcm(Cipher.DECRYPT_MODE, key, encNonce(header, nonceRand), header.encode(),
                    ctAndTag);
        } catch (IllegalStateException e) {
            throw new MctakParseException(Reason.ENC_UNDECRYPTABLE,
                    "key_id " + (encBody[0] & 0xFF));
        }
    }

    public static int encKeyId(byte[] encBody) {
        return encBody[0] & 0xFF;
    }

    private static byte[] encNonce(Header header, byte[] nonceRand) {
        byte[] nonce = new byte[12];
        Wire.putSender(nonce, 0, header.sender);
        Wire.putU16(nonce, 4, header.seq);
        System.arraycopy(nonceRand, 0, nonce, 6, ENC_NONCE_RAND_LEN);
        return nonce;
    }

    // ---- §6.1: OBJENC (encrypt-then-fountain, whole object) ----

    /**
     * Build an encrypted transfer object: key_id(1) ‖ nonce(12) ‖ ct(codec ‖ payload) ‖
     * tag(16) ‖ crc32(4). AAD = sender(4, wire order) ‖ transfer_id(2 LE). The trailing CRC
     * is over the ciphertext form, so any receiver can verify decode without the key.
     */
    public static byte[] buildObjEnc(byte[] key, int keyId, int sender, int transferId,
            int scheme, int dictId, byte[] payload, byte[] nonce) {
        if (nonce.length != OBJENC_NONCE_LEN)
            throw new IllegalArgumentException("nonce must be 12 B");
        if (payload.length > Mctak.OBJ_MAX - Mctak.OBJENC_OBJ_OVERHEAD)
            throw new IllegalArgumentException("payload " + payload.length + " B > OBJ_MAX − "
                    + Mctak.OBJENC_OBJ_OVERHEAD);
        byte[] plain = new byte[1 + payload.length];
        plain[0] = (byte) (((dictId & 0x0F) << 4) | (scheme & 0x0F));
        System.arraycopy(payload, 0, plain, 1, payload.length);
        byte[] ctAndTag = gcm(Cipher.ENCRYPT_MODE, key, nonce, objEncAad(sender, transferId),
                plain);
        byte[] obj = new byte[1 + OBJENC_NONCE_LEN + ctAndTag.length + 4];
        obj[0] = (byte) keyId;
        System.arraycopy(nonce, 0, obj, 1, OBJENC_NONCE_LEN);
        System.arraycopy(ctAndTag, 0, obj, 1 + OBJENC_NONCE_LEN, ctAndTag.length);
        Wire.putU32(obj, obj.length - 4, MctakObject.crc32(obj, obj.length - 4));
        return obj;
    }

    /** Open an OBJENC object (CRC must already be verified or is verified here first). */
    public static MctakObject openObjEnc(byte[] key, int sender, int transferId, byte[] object)
            throws MctakParseException {
        if (object.length < Mctak.OBJENC_OBJ_OVERHEAD)
            throw new MctakParseException(Reason.TRUNCATED, "OBJENC object " + object.length + " B");
        if (!MctakObject.crcOk(object))
            throw new MctakParseException(Reason.CRC_FAIL, "OBJENC object CRC mismatch");
        byte[] nonce = Wire.slice(object, 1, OBJENC_NONCE_LEN);
        byte[] ctAndTag = Wire.slice(object, 1 + OBJENC_NONCE_LEN,
                object.length - 1 - OBJENC_NONCE_LEN - 4);
        byte[] plain;
        try {
            plain = gcm(Cipher.DECRYPT_MODE, key, nonce, objEncAad(sender, transferId), ctAndTag);
        } catch (IllegalStateException e) {
            throw new MctakParseException(Reason.ENC_UNDECRYPTABLE, "key_id " + (object[0] & 0xFF));
        }
        int codec = plain[0] & 0xFF;
        return new MctakObject(codec & 0x0F, codec >>> 4, Wire.slice(plain, 1, plain.length - 1));
    }

    public static int objEncKeyId(byte[] object) {
        return object[0] & 0xFF;
    }

    private static byte[] objEncAad(int sender, int transferId) {
        byte[] aad = new byte[6];
        Wire.putSender(aad, 0, sender);
        Wire.putU16(aad, 4, transferId);
        return aad;
    }

    private static byte[] gcm(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] input) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
            c.updateAAD(aad);
            return c.doFinal(input);
        } catch (GeneralSecurityException e) {
            // Encrypt-side failures are programming errors; decrypt-side auth failures are
            // mapped to ENC_UNDECRYPTABLE by the callers above.
            throw new IllegalStateException("GCM " + (mode == Cipher.ENCRYPT_MODE ? "seal" : "open")
                    + " failed: " + e, e);
        }
    }

    private MctakCrypto() {
    }
}
