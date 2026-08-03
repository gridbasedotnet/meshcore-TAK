// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import java.nio.charset.StandardCharsets;

/**
 * Byte-level helpers. All multi-byte integers on the wire are little-endian (§1) except the
 * 4-byte sender identity, which is the first 4 bytes of the node public key in the order they
 * appear in the key (§3). Sender values are held in an int whose most-significant byte is the
 * first wire byte, so {@code String.format("%08x", sender)} yields the spec's hex8.
 */
public final class Wire {

    public static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
    }

    public static int getU16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static void putU32(byte[] b, int off, long v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    public static long getU32(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    public static void putI32(byte[] b, int off, int v) {
        putU32(b, off, v & 0xFFFFFFFFL);
    }

    public static int getI32(byte[] b, int off) {
        return (int) getU32(b, off);
    }

    /** Sender identity: 4 raw key bytes, first byte in the int's most-significant position. */
    public static void putSender(byte[] b, int off, int sender) {
        b[off] = (byte) (sender >>> 24);
        b[off + 1] = (byte) (sender >>> 16);
        b[off + 2] = (byte) (sender >>> 8);
        b[off + 3] = (byte) sender;
    }

    public static int getSender(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    /** The 4 sender bytes in wire order (for GCM AAD/nonce construction, §11). */
    public static byte[] senderBytes(int sender) {
        byte[] b = new byte[4];
        putSender(b, 0, sender);
        return b;
    }

    /**
     * Truncate a string to at most {@code maxBytes} of UTF-8 at a codepoint boundary (§1).
     * Senders MUST NOT emit a string cut mid-codepoint.
     */
    public static byte[] utf8Truncated(String s, int maxBytes) {
        byte[] full = s.getBytes(StandardCharsets.UTF_8);
        if (full.length <= maxBytes)
            return full;
        int end = maxBytes;
        // Back off over UTF-8 continuation bytes (10xxxxxx) so the cut lands on a lead byte.
        while (end > 0 && (full[end] & 0xC0) == 0x80)
            end--;
        byte[] out = new byte[end];
        System.arraycopy(full, 0, out, 0, end);
        return out;
    }

    /** Receivers render invalid UTF-8 as U+FFFD, never drop the datagram (§13.1). */
    public static String utf8Lenient(byte[] b, int off, int len) {
        return new String(b, off, len, StandardCharsets.UTF_8);
    }

    public static byte[] slice(byte[] b, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(b, off, out, 0, len);
        return out;
    }

    public static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts)
            n += p.length;
        byte[] out = new byte[n];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    public static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b)
            sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    public static byte[] fromHex(String hex) {
        String h = hex.replaceAll("\\s+", "");
        if ((h.length() & 1) != 0)
            throw new IllegalArgumentException("odd hex length");
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private Wire() {
    }
}
