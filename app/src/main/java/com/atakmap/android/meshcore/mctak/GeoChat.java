// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * GEOCHAT (kind 0x02), variable body (§5.2). Text is never compressed at this kind; a chat
 * whose datagram would exceed MAX_DATAGRAM is carried through the transfer path as content
 * type 3 with this same body layout (§6.6) — use {@link #encodeBody()} for both.
 */
public final class GeoChat {

    public static final int SCOPE_BROADCAST = 0;  // All Chat Rooms
    public static final int SCOPE_DIRECT = 1;
    public static final int SCOPE_ROOM = 2;

    public static final int ROOM_MAX = 32;

    public final long ts;       // u32 epoch seconds
    public final int msgId;     // u32 random nonzero, scoped per sender
    public final int scope;
    /** Recipient sender u32 — scope 1 only, else 0. */
    public final int dest;
    /** Room name — scope 2 only, else null. Cap {@link #ROOM_MAX} UTF-8 bytes. */
    public final String room;
    public final String text;

    private GeoChat(long ts, int msgId, int scope, int dest, String room, String text) {
        this.ts = ts & 0xFFFFFFFFL;
        this.msgId = msgId;
        this.scope = scope;
        this.dest = dest;
        this.room = room;
        this.text = text;
    }

    public static GeoChat broadcast(long ts, int msgId, String text) {
        return new GeoChat(ts, msgId, SCOPE_BROADCAST, 0, null, text);
    }

    public static GeoChat direct(long ts, int msgId, int dest, String text) {
        return new GeoChat(ts, msgId, SCOPE_DIRECT, dest, null, text);
    }

    public static GeoChat room(long ts, int msgId, String room, String text) {
        return new GeoChat(ts, msgId, SCOPE_ROOM, 0, room, text);
    }

    /** GeoChat message uid (§5.2) — keeps hex8(sender) even after an IDENT re-key. */
    public String messageUid(int sender) {
        return "MCTAK." + Mctak.hex8(sender) + "." + Mctak.hex8(msgId);
    }

    /**
     * Max text bytes that keep the datagram single (§5.2): broadcast 147, direct 143,
     * room 146 − room_len; ENC subtracts {@link Mctak#ENC_OVERHEAD}.
     */
    public static int maxTextBytes(int scope, int roomLenBytes, boolean enc) {
        int bodyMax = enc ? Mctak.ENC_BODY_MAX : Mctak.BODY_MAX;
        int fixed = 4 + 4 + 1 + 1; // ts + msg_id + scope + text_len
        if (scope == SCOPE_DIRECT)
            fixed += 4;
        else if (scope == SCOPE_ROOM)
            fixed += 1 + roomLenBytes;
        return bodyMax - fixed;
    }

    /**
     * Encode the §5.2 body layout. Unbounded by BODY_MAX on purpose — the same bytes are the
     * content-type-3 transfer payload when oversize. Callers gate on the result's length
     * (single size authority, §1). Text over 255 UTF-8 bytes cannot be represented and throws.
     */
    public byte[] encodeBody() {
        byte[] textB = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (textB.length > 255)
            throw new IllegalArgumentException("text " + textB.length + " B > u8 length prefix");
        byte[] roomB = null;
        int len = 4 + 4 + 1 + 1 + textB.length;
        if (scope == SCOPE_DIRECT) {
            len += 4;
        } else if (scope == SCOPE_ROOM) {
            roomB = room.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (roomB.length > ROOM_MAX)
                throw new IllegalArgumentException("room " + roomB.length + " B > " + ROOM_MAX);
            len += 1 + roomB.length;
        }
        byte[] b = new byte[len];
        Wire.putU32(b, 0, ts);
        Wire.putI32(b, 4, msgId);
        b[8] = (byte) scope;
        int off = 9;
        if (scope == SCOPE_DIRECT) {
            Wire.putSender(b, off, dest);
            off += 4;
        } else if (scope == SCOPE_ROOM) {
            b[off++] = (byte) roomB.length;
            System.arraycopy(roomB, 0, b, off, roomB.length);
            off += roomB.length;
        }
        b[off++] = (byte) textB.length;
        System.arraycopy(textB, 0, b, off, textB.length);
        return b;
    }

    public static GeoChat decodeBody(byte[] body) throws MctakParseException {
        if (body.length < 10)
            throw new MctakParseException(Reason.TRUNCATED, "GEOCHAT body " + body.length + " B");
        long ts = Wire.getU32(body, 0);
        int msgId = Wire.getI32(body, 4);
        int scope = body[8] & 0xFF;
        int off = 9;
        int dest = 0;
        String room = null;
        switch (scope) {
            case SCOPE_BROADCAST:
                break;
            case SCOPE_DIRECT:
                if (off + 4 > body.length)
                    throw new MctakParseException(Reason.TRUNCATED, "no dest");
                dest = Wire.getSender(body, off);
                off += 4;
                break;
            case SCOPE_ROOM: {
                int roomLen = body[off++] & 0xFF;
                if (roomLen > ROOM_MAX)
                    throw new MctakParseException(Reason.FIELD_RANGE, "room_len " + roomLen);
                if (off + roomLen > body.length)
                    throw new MctakParseException(Reason.LENGTH_OVERRUN, "room_len " + roomLen);
                room = Wire.utf8Lenient(body, off, roomLen);
                off += roomLen;
                break;
            }
            default:
                // 3–255 reserved → ignore the datagram (§5.2), counted by the caller.
                throw new MctakParseException(Reason.UNKNOWN_SCOPE, "scope " + scope);
        }
        if (off + 1 > body.length)
            throw new MctakParseException(Reason.TRUNCATED, "no text_len");
        int textLen = body[off++] & 0xFF;
        if (off + textLen > body.length)
            throw new MctakParseException(Reason.LENGTH_OVERRUN, "text_len " + textLen);
        String text = Wire.utf8Lenient(body, off, textLen);
        return new GeoChat(ts, msgId, scope, dest, room, text);
    }
}
