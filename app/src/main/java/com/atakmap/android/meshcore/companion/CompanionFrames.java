// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import java.nio.charset.StandardCharsets;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * Companion-protocol frame constants and command-frame builders
 * (docs/protocol-notes.md §2; ground truth {@code examples/companion_radio/MyMesh.cpp}).
 *
 * All multi-byte integers are little-endian. Builders return a complete command frame
 * (first byte is the {@code CMD_*} code) ready for {@link CompanionTransport#sendFrame};
 * they validate arguments and sizes and throw {@link IllegalArgumentException} on misuse —
 * a frame the firmware would reject with {@code RESP_CODE_ERR} is a caller bug, not a
 * runtime condition.
 */
public final class CompanionFrames {

    /** MeshCore MAX_FRAME_SIZE (BaseSerialInterface.h). */
    public static final int MAX_FRAME_SIZE = CompanionTransport.MAX_FRAME_SIZE;

    /** Max payload of a channel datagram: MAX_FRAME_SIZE − 9 (MyMesh.cpp MAX_CHANNEL_DATA_LENGTH). */
    public static final int MAX_CHANNEL_DATA_LENGTH = MAX_FRAME_SIZE - 9;

    /** path_len value meaning "no known path — flood" (OUT_PATH_UNKNOWN). */
    public static final int PATH_FLOOD = 0xFF;

    // ---- Commands (phone → device), MyMesh.cpp:6-64 ----

    public static final int CMD_APP_START = 1;
    public static final int CMD_SEND_TXT_MSG = 2;
    public static final int CMD_SEND_CHANNEL_TXT_MSG = 3;
    public static final int CMD_GET_CONTACTS = 4;
    public static final int CMD_GET_DEVICE_TIME = 5;
    public static final int CMD_SET_DEVICE_TIME = 6;
    public static final int CMD_SEND_SELF_ADVERT = 7;
    public static final int CMD_SET_ADVERT_NAME = 8;
    public static final int CMD_ADD_UPDATE_CONTACT = 9;
    public static final int CMD_SYNC_NEXT_MESSAGE = 10;
    public static final int CMD_SET_RADIO_PARAMS = 11;
    public static final int CMD_SET_RADIO_TX_POWER = 12;
    public static final int CMD_RESET_PATH = 13;
    public static final int CMD_SET_ADVERT_LATLON = 14;
    public static final int CMD_REMOVE_CONTACT = 15;
    public static final int CMD_SHARE_CONTACT = 16;
    public static final int CMD_EXPORT_CONTACT = 17;
    public static final int CMD_IMPORT_CONTACT = 18;
    public static final int CMD_REBOOT = 19;
    public static final int CMD_GET_BATT_AND_STORAGE = 20;
    public static final int CMD_SET_TUNING_PARAMS = 21;
    public static final int CMD_DEVICE_QUERY = 22;
    public static final int CMD_EXPORT_PRIVATE_KEY = 23;
    public static final int CMD_IMPORT_PRIVATE_KEY = 24;
    public static final int CMD_SEND_RAW_DATA = 25;
    public static final int CMD_SEND_LOGIN = 26;
    public static final int CMD_SEND_STATUS_REQ = 27;
    public static final int CMD_HAS_CONNECTION = 28;
    public static final int CMD_LOGOUT = 29;
    public static final int CMD_GET_CONTACT_BY_KEY = 30;
    public static final int CMD_GET_CHANNEL = 31;
    public static final int CMD_SET_CHANNEL = 32;
    public static final int CMD_SIGN_START = 33;
    public static final int CMD_SIGN_DATA = 34;
    public static final int CMD_SIGN_FINISH = 35;
    public static final int CMD_SEND_TRACE_PATH = 36;
    public static final int CMD_SET_DEVICE_PIN = 37;
    public static final int CMD_SET_OTHER_PARAMS = 38;
    public static final int CMD_SEND_TELEMETRY_REQ = 39;
    public static final int CMD_GET_CUSTOM_VARS = 40;
    public static final int CMD_SET_CUSTOM_VAR = 41;
    public static final int CMD_GET_ADVERT_PATH = 42;
    public static final int CMD_GET_TUNING_PARAMS = 43;
    public static final int CMD_SEND_BINARY_REQ = 50;
    public static final int CMD_FACTORY_RESET = 51;
    public static final int CMD_SEND_PATH_DISCOVERY_REQ = 52;
    public static final int CMD_SET_FLOOD_SCOPE_KEY = 54;      // v8+
    public static final int CMD_SEND_CONTROL_DATA = 55;        // v8+
    public static final int CMD_GET_STATS = 56;                // v8+
    public static final int CMD_SEND_ANON_REQ = 57;
    public static final int CMD_SET_AUTOADD_CONFIG = 58;
    public static final int CMD_GET_AUTOADD_CONFIG = 59;
    public static final int CMD_GET_ALLOWED_REPEAT_FREQ = 60;
    public static final int CMD_SET_PATH_HASH_MODE = 61;
    public static final int CMD_SEND_CHANNEL_DATA = 62;        // v8+ — our CoT path
    public static final int CMD_SET_DEFAULT_FLOOD_SCOPE = 63;
    public static final int CMD_GET_DEFAULT_FLOOD_SCOPE = 64;
    public static final int CMD_SEND_RAW_PACKET = 65;

    // ---- Responses (device → phone, solicited), MyMesh.cpp:71-99 ----

    public static final int RESP_CODE_OK = 0;
    public static final int RESP_CODE_ERR = 1;
    public static final int RESP_CODE_CONTACTS_START = 2;
    public static final int RESP_CODE_CONTACT = 3;
    public static final int RESP_CODE_END_OF_CONTACTS = 4;
    public static final int RESP_CODE_SELF_INFO = 5;
    public static final int RESP_CODE_SENT = 6;
    public static final int RESP_CODE_CONTACT_MSG_RECV = 7;    // ver < 3 only
    public static final int RESP_CODE_CHANNEL_MSG_RECV = 8;    // ver < 3 only
    public static final int RESP_CODE_CURR_TIME = 9;
    public static final int RESP_CODE_NO_MORE_MESSAGES = 10;
    public static final int RESP_CODE_EXPORT_CONTACT = 11;
    public static final int RESP_CODE_BATT_AND_STORAGE = 12;
    public static final int RESP_CODE_DEVICE_INFO = 13;
    public static final int RESP_CODE_PRIVATE_KEY = 14;
    public static final int RESP_CODE_DISABLED = 15;
    public static final int RESP_CODE_CONTACT_MSG_RECV_V3 = 16;
    public static final int RESP_CODE_CHANNEL_MSG_RECV_V3 = 17;
    public static final int RESP_CODE_CHANNEL_INFO = 18;
    public static final int RESP_CODE_SIGN_START = 19;
    public static final int RESP_CODE_SIGNATURE = 20;
    public static final int RESP_CODE_CUSTOM_VARS = 21;
    public static final int RESP_CODE_ADVERT_PATH = 22;
    public static final int RESP_CODE_TUNING_PARAMS = 23;
    public static final int RESP_CODE_STATS = 24;              // v8+
    public static final int RESP_CODE_AUTOADD_CONFIG = 25;
    public static final int RESP_ALLOWED_REPEAT_FREQ = 26;
    public static final int RESP_CODE_CHANNEL_DATA_RECV = 27;
    public static final int RESP_CODE_DEFAULT_FLOOD_SCOPE = 28;

    // ---- Pushes (device → phone, unsolicited), MyMesh.cpp:112-128 ----

    public static final int PUSH_CODE_ADVERT = 0x80;
    public static final int PUSH_CODE_PATH_UPDATED = 0x81;
    public static final int PUSH_CODE_SEND_CONFIRMED = 0x82;
    public static final int PUSH_CODE_MSG_WAITING = 0x83;
    public static final int PUSH_CODE_RAW_DATA = 0x84;
    public static final int PUSH_CODE_LOGIN_SUCCESS = 0x85;
    public static final int PUSH_CODE_LOGIN_FAIL = 0x86;
    public static final int PUSH_CODE_STATUS_RESPONSE = 0x87;
    public static final int PUSH_CODE_LOG_RX_DATA = 0x88;
    public static final int PUSH_CODE_TRACE_DATA = 0x89;
    public static final int PUSH_CODE_NEW_ADVERT = 0x8A;
    public static final int PUSH_CODE_TELEMETRY_RESPONSE = 0x8B;
    public static final int PUSH_CODE_BINARY_RESPONSE = 0x8C;
    public static final int PUSH_CODE_PATH_DISCOVERY_RESPONSE = 0x8D;
    public static final int PUSH_CODE_CONTROL_DATA = 0x8E;     // v8+
    public static final int PUSH_CODE_CONTACT_DELETED = 0x8F;
    public static final int PUSH_CODE_CONTACTS_FULL = 0x90;

    // ---- Error byte of RESP_CODE_ERR ----

    public static final int ERR_CODE_UNSUPPORTED_CMD = 1;
    public static final int ERR_CODE_NOT_FOUND = 2;
    public static final int ERR_CODE_TABLE_FULL = 3;
    public static final int ERR_CODE_BAD_STATE = 4;
    public static final int ERR_CODE_FILE_IO_ERROR = 5;
    public static final int ERR_CODE_ILLEGAL_ARG = 6;

    // ---- txt_type / data_type (TxtDataHelpers.h) ----

    public static final int TXT_TYPE_PLAIN = 0;
    public static final int TXT_TYPE_CLI_DATA = 1;
    public static final int TXT_TYPE_SIGNED_PLAIN = 2;

    public static final int DATA_TYPE_RESERVED = 0x0000;
    public static final int DATA_TYPE_DEV = 0xFFFF;

    // ---- Builders ----

    /** {@code {22, app_target_ver}} — must be the first frame after connect (§3). */
    public static byte[] deviceQuery(int appTargetVer) {
        checkU8(appTargetVer, "appTargetVer");
        return new byte[] { CMD_DEVICE_QUERY, (byte) appTargetVer };
    }

    /** {@code {1, reserved[7], app_name…}} → RESP_CODE_SELF_INFO (§3). */
    public static byte[] appStart(String appName) {
        byte[] name = appName.getBytes(StandardCharsets.UTF_8);
        if (8 + name.length > MAX_FRAME_SIZE)
            throw new IllegalArgumentException("app name " + name.length + " B too long");
        byte[] b = new byte[8 + name.length];
        b[0] = CMD_APP_START;
        // b[1..7] reserved, zero
        System.arraycopy(name, 0, b, 8, name.length);
        return b;
    }

    /**
     * {@code {62, channel_idx, path_len, data_type u16, payload…}} (§5, v8+).
     *
     * Only {@code pathLen} values that carry zero path bytes are supported here:
     * {@link #PATH_FLOOD} (flood routing) or 0 (direct, empty path). Explicit multi-hop
     * paths are not needed for the MCTAK bridge and would change the frame layout.
     *
     * @param dataType 1..0xFFFF — 0 is DATA_TYPE_RESERVED and rejected by the firmware
     * @param payload  at most {@link #MAX_CHANNEL_DATA_LENGTH} (167) bytes
     */
    public static byte[] sendChannelData(int channelIdx, int pathLen, int dataType, byte[] payload) {
        checkU8(channelIdx, "channelIdx");
        if (pathLen != PATH_FLOOD && pathLen != 0)
            throw new IllegalArgumentException("pathLen " + pathLen + " (only 0xFF flood or 0 supported)");
        if (dataType == DATA_TYPE_RESERVED || dataType < 0 || dataType > 0xFFFF)
            throw new IllegalArgumentException("dataType " + dataType);
        if (payload.length > MAX_CHANNEL_DATA_LENGTH)
            throw new IllegalArgumentException("payload " + payload.length + " B > " + MAX_CHANNEL_DATA_LENGTH);
        byte[] b = new byte[5 + payload.length];
        b[0] = CMD_SEND_CHANNEL_DATA;
        b[1] = (byte) channelIdx;
        b[2] = (byte) pathLen;
        Wire.putU16(b, 3, dataType);
        System.arraycopy(payload, 0, b, 5, payload.length);
        return b;
    }

    /** {@code {10}} — request one queued frame; repeat until RESP_CODE_NO_MORE_MESSAGES (§4). */
    public static byte[] syncNextMessage() {
        return new byte[] { CMD_SYNC_NEXT_MESSAGE };
    }

    /**
     * {@code {2, txt_type, attempt, timestamp u32, pubkey_prefix[6], text…}} → RESP_CODE_SENT (§6).
     *
     * @param txtType         {@link #TXT_TYPE_PLAIN} or {@link #TXT_TYPE_CLI_DATA} (the firmware
     *                        rejects other values on send)
     * @param pubKeyPrefix    first 6 bytes of the recipient's public key
     * @param senderTimestamp unix seconds, u32
     */
    public static byte[] sendTxtMsg(int txtType, int attempt, long senderTimestamp,
            byte[] pubKeyPrefix, String text) {
        if (txtType != TXT_TYPE_PLAIN && txtType != TXT_TYPE_CLI_DATA)
            throw new IllegalArgumentException("txtType " + txtType);
        checkU8(attempt, "attempt");
        checkU32(senderTimestamp, "senderTimestamp");
        if (pubKeyPrefix.length != 6)
            throw new IllegalArgumentException("pubKeyPrefix " + pubKeyPrefix.length + " B, want 6");
        byte[] t = text.getBytes(StandardCharsets.UTF_8);
        if (t.length == 0)
            throw new IllegalArgumentException("empty text (firmware requires len >= 14)");
        if (13 + t.length > MAX_FRAME_SIZE)
            throw new IllegalArgumentException("text " + t.length + " B too long");
        byte[] b = new byte[13 + t.length];
        b[0] = CMD_SEND_TXT_MSG;
        b[1] = (byte) txtType;
        b[2] = (byte) attempt;
        Wire.putU32(b, 3, senderTimestamp);
        System.arraycopy(pubKeyPrefix, 0, b, 7, 6);
        System.arraycopy(t, 0, b, 13, t.length);
        return b;
    }

    /** {@code {3, TXT_TYPE_PLAIN, channel_idx, timestamp u32, text…}} → RESP_CODE_OK. */
    public static byte[] sendChannelTxtMsg(int channelIdx, long senderTimestamp, String text) {
        checkU8(channelIdx, "channelIdx");
        checkU32(senderTimestamp, "senderTimestamp");
        byte[] t = text.getBytes(StandardCharsets.UTF_8);
        if (7 + t.length > MAX_FRAME_SIZE)
            throw new IllegalArgumentException("text " + t.length + " B too long");
        byte[] b = new byte[7 + t.length];
        b[0] = CMD_SEND_CHANNEL_TXT_MSG;
        b[1] = TXT_TYPE_PLAIN;
        b[2] = (byte) channelIdx;
        Wire.putU32(b, 3, senderTimestamp);
        System.arraycopy(t, 0, b, 7, t.length);
        return b;
    }

    /**
     * {@code {4, [since u32]}} — starts the contacts iterator (§7). {@code sinceOrNull} filters
     * to contacts modified after that lastmod; null fetches all.
     */
    public static byte[] getContacts(Long sinceOrNull) {
        if (sinceOrNull == null)
            return new byte[] { CMD_GET_CONTACTS };
        checkU32(sinceOrNull, "since");
        byte[] b = new byte[5];
        b[0] = CMD_GET_CONTACTS;
        Wire.putU32(b, 1, sinceOrNull);
        return b;
    }

    /** {@code {14, lat i32×1e6, lon i32×1e6}} — set the node's advertised position. */
    public static byte[] setAdvertLatLon(double latDeg, double lonDeg) {
        if (!(latDeg >= -90.0 && latDeg <= 90.0) || !(lonDeg >= -180.0 && lonDeg <= 180.0))
            throw new IllegalArgumentException("lat/lon " + latDeg + "," + lonDeg);
        byte[] b = new byte[9];
        b[0] = CMD_SET_ADVERT_LATLON;
        Wire.putI32(b, 1, (int) Math.round(latDeg * 1e6));
        Wire.putI32(b, 5, (int) Math.round(lonDeg * 1e6));
        return b;
    }

    /** {@code {7, flood?1:0}} — broadcast our advert (flood or zero-hop). */
    public static byte[] sendSelfAdvert(boolean flood) {
        return new byte[] { CMD_SEND_SELF_ADVERT, (byte) (flood ? 1 : 0) };
    }

    /** {@code {31, channel_idx}} → RESP_CODE_CHANNEL_INFO. */
    public static byte[] getChannel(int channelIdx) {
        checkU8(channelIdx, "channelIdx");
        return new byte[] { CMD_GET_CHANNEL, (byte) channelIdx };
    }

    /**
     * {@code {32, channel_idx, name[32], secret[16]}} — write a channel slot.
     *
     * <p>Layout and the 128-bit-only constraint are from the firmware
     * (companion_radio/MyMesh.cpp): a 32-byte secret is rejected with
     * ERR_CODE_UNSUPPORTED_CMD. The name is NUL padded to 32 bytes.
     */
    public static byte[] setChannel(int channelIdx, String name, byte[] secret) {
        checkU8(channelIdx, "channelIdx");
        if (secret == null || secret.length != 16)
            throw new IllegalArgumentException(
                    "channel secret must be 16 bytes (128-bit); got "
                            + (secret == null ? "null" : secret.length));
        byte[] nameBytes = Wire.utf8Truncated(name == null ? "" : name, 32);
        byte[] f = new byte[2 + 32 + 16];
        f[0] = CMD_SET_CHANNEL;
        f[1] = (byte) channelIdx;
        System.arraycopy(nameBytes, 0, f, 2, Math.min(nameBytes.length, 32));
        System.arraycopy(secret, 0, f, 34, 16);
        return f;
    }

    /**
     * {@code {6, secs u32}} — set the device RTC (unix seconds). The firmware rejects times
     * earlier than its current clock.
     */
    public static byte[] setDeviceTime(long unixSecs) {
        checkU32(unixSecs, "unixSecs");
        byte[] b = new byte[5];
        b[0] = CMD_SET_DEVICE_TIME;
        Wire.putU32(b, 1, unixSecs);
        return b;
    }

    // ---- Shared parse helpers (package-private) ----

    /** Decode a fixed-size NUL-padded string field ({@code StrHelper::strzcpy} on the device). */
    static String cString(byte[] b, int off, int maxLen) {
        int n = 0;
        while (n < maxLen && b[off + n] != 0)
            n++;
        return new String(b, off, n, StandardCharsets.UTF_8);
    }

    static void checkCode(byte[] frame, int wantCode, String what) throws CompanionParseException {
        if (frame.length < 1)
            throw new CompanionParseException(CompanionParseException.Reason.TRUNCATED, what + ": empty frame");
        if ((frame[0] & 0xFF) != wantCode)
            throw new CompanionParseException(CompanionParseException.Reason.BAD_CODE,
                    what + ": code " + (frame[0] & 0xFF) + ", want " + wantCode);
    }

    static void checkMinLen(byte[] frame, int min, String what) throws CompanionParseException {
        if (frame.length < min)
            throw new CompanionParseException(CompanionParseException.Reason.TRUNCATED,
                    what + ": " + frame.length + " B, want >= " + min);
    }

    private static void checkU8(int v, String what) {
        if (v < 0 || v > 0xFF)
            throw new IllegalArgumentException(what + " " + v + " not a u8");
    }

    private static void checkU32(long v, String what) {
        if (v < 0 || v > 0xFFFFFFFFL)
            throw new IllegalArgumentException(what + " " + v + " not a u32");
    }

    private CompanionFrames() {
    }
}
