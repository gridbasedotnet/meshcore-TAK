// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_CONTACT_MSG_RECV_V3 (16), a queued inbound direct message
 * (§4, {@code queueMessage}, MyMesh.cpp:429-456): {@code {code, snr×4, rsv, rsv,
 * pubkey_prefix[6], path_len (0xFF = direct), txt_type, sender_timestamp u32,
 * [signer_prefix[4] iff txt_type == TXT_TYPE_SIGNED_PLAIN], text…}}.
 *
 * The 4-byte signer prefix on signed messages is an extra field the protocol notes do not
 * mention; the firmware inserts it between the timestamp and the text.
 */
public final class ContactMsgRecvV3 {

    public static final int HDR_LEN = 16;

    /** Raw SNR ×4 as a signed byte. */
    public final int snrRaw;
    /** First 6 bytes of the sender contact's public key. */
    public final byte[] pubKeyPrefix;
    /** 0xFF = arrived direct; else flood path length. */
    public final int pathLen;
    public final int txtType;
    public final long senderTimestamp;
    /** 4-byte signer prefix, only on TXT_TYPE_SIGNED_PLAIN; null otherwise. */
    public final byte[] signerPrefix;
    public final String text;

    private ContactMsgRecvV3(int snrRaw, byte[] pubKeyPrefix, int pathLen, int txtType,
            long senderTimestamp, byte[] signerPrefix, String text) {
        this.snrRaw = snrRaw;
        this.pubKeyPrefix = pubKeyPrefix;
        this.pathLen = pathLen;
        this.txtType = txtType;
        this.senderTimestamp = senderTimestamp;
        this.signerPrefix = signerPrefix;
        this.text = text;
    }

    public double snrDb() {
        return snrRaw / 4.0;
    }

    public static ContactMsgRecvV3 parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_CONTACT_MSG_RECV_V3, "CONTACT_MSG_RECV_V3");
        CompanionFrames.checkMinLen(f, HDR_LEN, "CONTACT_MSG_RECV_V3");
        int txtType = f[11] & 0xFF;
        byte[] signerPrefix = null;
        int textOff = HDR_LEN;
        if (txtType == CompanionFrames.TXT_TYPE_SIGNED_PLAIN) {
            CompanionFrames.checkMinLen(f, HDR_LEN + 4, "CONTACT_MSG_RECV_V3 signed");
            signerPrefix = Wire.slice(f, HDR_LEN, 4);
            textOff += 4;
        }
        return new ContactMsgRecvV3(
                f[1],  // signed
                Wire.slice(f, 4, 6),
                f[10] & 0xFF,
                txtType,
                Wire.getU32(f, 12),
                signerPrefix,
                Wire.utf8Lenient(f, textOff, f.length - textOff));
    }
}
