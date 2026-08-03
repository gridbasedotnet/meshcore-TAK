// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Generates the golden fixtures of payload-spec.md §13.2 into docs/payload-spec-fixtures/.
 * {@link FixtureVerifyTest} regenerates everything and byte-compares against disk, so the
 * checked-in fixtures can never drift from this implementation silently.
 *
 * Everything here is deterministic by construction: fixed timestamps, fixed ids, fixed
 * nonces, pattern payloads from the spec's own PRNG.
 *
 * Run: java …mctak.FixtureGen <repo-root>
 */
public final class FixtureGen {

    // Shared actors across the vectors, documented in the fixture comments.
    static final int SENDER = 0xDEADBEEF;   // pubkey prefix DE AD BE EF
    static final int PEER = 0xCAFEBABE;     // pubkey prefix CA FE BA BE
    static final long TS = 1800000000L;

    // The worked K=28 transfer (§13.2 symbols_K28): 4 KiB pattern payload, scheme 0.
    static final int XFER_ID = 0x1234;
    static final int XFER_K = 28;

    // KDF/GCM vectors (§13.2 kdf_gcm.txt).
    static final String KDF_PASSPHRASE = "correct horse battery staple";
    static final String KDF_CHANNEL = "tak-ops";
    static final int KDF_KEY_ID = 0;

    public static Map<String, byte[]> generateAll() {
        LinkedHashMap<String, byte[]> out = new LinkedHashMap<String, byte[]>();

        // ---- datagrams/*.hex ----
        Pli pli = Pli.of(TS, 51.5074, -0.1278, 36, 90, 1.5, 85, 9, 0);
        put(out, "datagrams/pli_basic.hex", hexFile(
                "PLI (kind 0x01) — the Appendix A vector. sender DEADBEEF seq 0x0102;"
                        + " ts 1800000000; 51.5074000 −0.1278000; alt 36 m HAE; course 90°;"
                        + " speed 1.5 m/s; battery 85%; team Cyan role Team Member.",
                new Header(Mctak.KIND_PLI, SENDER, 0x0102).datagram(pli.encodeBody())));

        put(out, "datagrams/geochat_broadcast.hex", hexFile(
                "GEOCHAT scope 0 (All Chat Rooms). sender DEADBEEF seq 0x0103;"
                        + " ts 1800000000; msg_id 0x0BADF00D; text \"hello mesh\".",
                new Header(Mctak.KIND_GEOCHAT, SENDER, 0x0103)
                        .datagram(GeoChat.broadcast(TS, 0x0BADF00D, "hello mesh").encodeBody())));

        put(out, "datagrams/geochat_direct.hex", hexFile(
                "GEOCHAT scope 1 (direct). sender DEADBEEF seq 0x0104; dest CAFEBABE;"
                        + " msg_id 0x00000007; text \"psst\".",
                new Header(Mctak.KIND_GEOCHAT, SENDER, 0x0104)
                        .datagram(GeoChat.direct(TS, 7, PEER, "psst").encodeBody())));

        put(out, "datagrams/geochat_room.hex", hexFile(
                "GEOCHAT scope 2 (named room). sender DEADBEEF seq 0x0105; room \"ops\";"
                        + " msg_id 0x00000008; text \"rally at CP1\".",
                new Header(Mctak.KIND_GEOCHAT, SENDER, 0x0105)
                        .datagram(GeoChat.room(TS, 8, "ops", "rally at CP1").encodeBody())));

        put(out, "datagrams/receipt_delivered.hex", hexFile(
                "RECEIPT rtype 1 (delivered). Recipient CAFEBABE (header sender, seq 0x0200)"
                        + " echoes author DEADBEEF msg_id 0x00000007.",
                new Header(Mctak.KIND_RECEIPT, PEER, 0x0200)
                        .datagram(new Receipt(Receipt.RTYPE_DELIVERED, SENDER, 7).encodeBody())));

        put(out, "datagrams/ident.hex", hexFile(
                "IDENT. sender DEADBEEF seq 0x0106; ts 1800000000; caps 0x0009 (FRAG-rx|ENC);"
                        + " app_ver 0x01 (0.1); team Cyan role Team Member; callsign \"VIPER-1\";"
                        + " uid_len 0 (derived uid MCTAK-deadbeef).",
                new Header(Mctak.KIND_IDENT, SENDER, 0x0106).datagram(
                        new Ident(TS, Ident.CAP_FRAG_RX | Ident.CAP_ENC, 0x01, 0x90,
                                "VIPER-1", "").encodeBody())));

        put(out, "datagrams/who_targeted.hex", hexFile(
                "WHO targeted. sender CAFEBABE seq 0x0201 asks DEADBEEF to IDENT.",
                new Header(Mctak.KIND_WHO, PEER, 0x0201)
                        .datagram(new Who(SENDER).encodeBody())));

        put(out, "datagrams/who_broadcast.hex", hexFile(
                "WHO broadcast (target 0x00000000 = all MCTAK peers). sender CAFEBABE seq 0x0202.",
                new Header(Mctak.KIND_WHO, PEER, 0x0202)
                        .datagram(new Who(Who.TARGET_ALL).encodeBody())));

        byte[] xferObject = MctakObject.buildPlain(Mctak.SCHEME_NONE, 0, patternBytes(4096, 7));
        long xferCrc = MctakObject.trailingCrc(xferObject);
        put(out, "datagrams/xfer_status_progress.hex", hexFile(
                "XFER_STATUS progress. Reporter CAFEBABE seq 0x0203; transfer DEADBEEF/0x1234;"
                        + " crc_echo 0 (progress); received 19.",
                new Header(Mctak.KIND_XFER_STATUS, PEER, 0x0203)
                        .datagram(XferStatus.progress(SENDER, XFER_ID, 19).encodeBody())));

        put(out, "datagrams/xfer_status_complete.hex", hexFile(
                "XFER_STATUS COMPLETE for the symbols_K28 transfer. Reporter CAFEBABE seq"
                        + " 0x0204; crc_echo = the decoded object's trailing CRC-32 (anti-spoof,"
                        + " §6.5); received 28.",
                new Header(Mctak.KIND_XFER_STATUS, PEER, 0x0204)
                        .datagram(XferStatus.complete(SENDER, XFER_ID, xferCrc, 28).encodeBody())));

        FountainEncoder xferEnc = new FountainEncoder(XFER_ID, xferObject);
        put(out, "datagrams/frag_systematic.hex", hexFile(
                "FRAG sym_idx 0 (systematic: block 0 verbatim) of the symbols_K28 transfer."
                        + " sender DEADBEEF seq 0x0110; content 0 (CoT-XML); obj_len 4101; K 28.",
                new Header(Mctak.KIND_FRAG, SENDER, 0x0110)
                        .datagram(xferEnc.frag(Mctak.CONTENT_COT_XML, 0).encodeBody())));

        put(out, "datagrams/frag_coded.hex", hexFile(
                "FRAG sym_idx 50 (coded: seed = 0x1234·31337 + 50·7919, degree from the Robust"
                        + " Soliton CDF, neighbors mod-K-redraw, XOR of blocks — §6.3)."
                        + " sender DEADBEEF seq 0x0111.",
                new Header(Mctak.KIND_FRAG, SENDER, 0x0111)
                        .datagram(xferEnc.frag(Mctak.CONTENT_COT_XML, 50).encodeBody())));

        byte[] key = MctakCrypto.deriveKey(KDF_PASSPHRASE.toCharArray(), KDF_CHANNEL, KDF_KEY_ID);
        Header encHdr = new Header(Mctak.KIND_PLI, SENDER, 0x0102, true);
        byte[] encPli = encHdr.datagram(MctakCrypto.sealBody(key, KDF_KEY_ID, encHdr,
                pli.encodeBody(), new byte[] { 1, 2, 3, 4, 5, 6 }));
        put(out, "datagrams/enc_pli.hex", hexFile(
                "ENC-wrapped Appendix A PLI (§11.2), 51 B. Header ENC bit set; key from"
                        + " kdf_gcm.txt (key_id 0); nonce_rand 010203040506; nonce = DEADBEEF ‖"
                        + " seq 0201 (LE) ‖ nonce_rand; AAD = the 10-byte header.",
                encPli));

        // ---- frag_malformed/*.hex — MUST-drop cases (§6.2) ----
        byte[] sym = new byte[Mctak.SYMBOL_LEN];
        put(out, "frag_malformed/k_objlen_mismatch.hex", hexFile(
                "K 27 but obj_len 4101 (⌈4101/149⌉ = 28) → drop, no state created.",
                new Header(Mctak.KIND_FRAG, SENDER, 0x0120)
                        .datagram(new Frag(XFER_ID, 0, 4101, 27, 0, sym).encodeBody())));
        put(out, "frag_malformed/oversize_symidx.hex", hexFile(
                "sym_idx 133 ≥ R3 + ⌈0.5·m*⌉ = 133 for K 28 → drop.",
                new Header(Mctak.KIND_FRAG, SENDER, 0x0121)
                        .datagram(new Frag(XFER_ID, 0, 4101, 28, 133, sym).encodeBody())));
        put(out, "frag_malformed/header_enc_set.hex", hexFile(
                "Header ENC bit set on FRAG (object encryption is OBJENC-only) → drop.",
                new Header(Mctak.KIND_FRAG, SENDER, 0x0122, true)
                        .datagram(new Frag(XFER_ID, 0, 4101, 28, 0, sym).encodeBody())));
        byte[] shortFrag = new Header(Mctak.KIND_FRAG, SENDER, 0x0123)
                .datagram(new Frag(XFER_ID, 0, 4101, 28, 0, sym).encodeBody());
        put(out, "frag_malformed/wrong_length.hex", hexFile(
                "166 B datagram (last symbol byte truncated) — FRAG is exactly 167 B → drop.",
                Wire.slice(shortFrag, 0, shortFrag.length - 1)));

        // ---- xorshift32.txt ----
        StringBuilder xs = new StringBuilder();
        xs.append("# xorshift32 (§6.3): per seed, the first 16 outputs (hex8, space-separated).\n");
        xs.append("# One PRNG step: x ^= x<<13; x ^= x>>>17; x ^= x<<5 — 32-bit, logical shift.\n");
        for (int seed : new int[] { 1, 0x6D2B79F5, 0xDEADBEEF, 0x12345678, 0xFFFFFFFF }) {
            xs.append(String.format("seed %08x%n", seed));
            Xorshift32 prng = new Xorshift32(seed);
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                if (i > 0)
                    line.append(' ');
                line.append(String.format("%08x", prng.nextU32()));
            }
            xs.append(line).append('\n');
        }
        put(out, "xorshift32.txt", xs.toString());

        // ---- soliton_cdf_K{…}.csv ----
        for (int k : new int[] { 1, 2, 4, 10, 28, 50, 110, 220 }) {
            Soliton s = new Soliton(k);
            StringBuilder csv = new StringBuilder("d,mu,cdf\n");
            for (int d = 1; d <= k; d++)
                csv.append(d).append(',').append(sig16(s.mu[d])).append(',')
                        .append(sig16(s.cdf[d])).append('\n');
            put(out, "soliton_cdf_K" + k + ".csv", csv.toString());
        }

        // ---- symbols_K28/ — the complete worked transfer ----
        put(out, "symbols_K28/payload.hex", hexFile(
                "The 4096 B pattern payload: successive low bytes of xorshift32(seed 7).",
                patternBytes(4096, 7)));
        put(out, "symbols_K28/object.hex", hexFile(
                "The plain object (§6.1): codec 0x00 ‖ payload ‖ CRC-32 LE = 4101 B → K 28."
                        + " Decoding the datagrams below must yield exactly these bytes.",
                xferObject));
        StringBuilder dgs = new StringBuilder();
        dgs.append("# All R1 = 48 FRAG datagrams of transfer DEADBEEF/0x1234 (m* 38, §6.4),\n");
        dgs.append("# one per line, sym_idx 0…47, header seq 0x0110 + sym_idx. A random\n");
        dgs.append("# m* = 38-symbol subset decodes with ~0.99 probability under peeling with\n");
        dgs.append("# the Gaussian-elimination fallback (the subset 10…47 is a worked check:\n");
        dgs.append("# peeling alone stalls on it, GE completes it); the systematic prefix 0…27\n");
        dgs.append("# decodes trivially. Expected object: object.hex; its trailing CRC-32 is\n");
        dgs.append("# the COMPLETE crc_echo (see datagrams/xfer_status_complete.hex).\n");
        for (int i = 0; i < FountainMath.r1(XFER_K); i++) {
            dgs.append(Wire.toHex(new Header(Mctak.KIND_FRAG, SENDER, 0x0110 + i)
                    .datagram(xferEnc.frag(Mctak.CONTENT_COT_XML, i).encodeBody())));
            dgs.append('\n');
        }
        put(out, "symbols_K28/datagrams.hex", dgs.toString());

        // ---- deflate/ ----
        byte[] cotSmall = SAMPLE_PLI_COT.getBytes(StandardCharsets.UTF_8);
        byte[] cotMarker = SAMPLE_MARKER_COT.getBytes(StandardCharsets.UTF_8);
        put(out, "deflate/cot_pli.xml", SAMPLE_PLI_COT);
        put(out, "deflate/cot_pli.deflate.hex", hexFile(
                "Raw DEFLATE (RFC 1951, nowrap, BEST_COMPRESSION) of cot_pli.xml (§7).",
                DeflateCodec.deflate(cotSmall)));
        put(out, "deflate/cot_marker.xml", SAMPLE_MARKER_COT);
        put(out, "deflate/cot_marker.deflate.hex", hexFile(
                "Raw DEFLATE of cot_marker.xml — the ~1.4 KiB marker-with-detail shape the"
                        + " §7 ratio claim is about.",
                DeflateCodec.deflate(cotMarker)));

        // ---- crc32.txt ----
        StringBuilder crc = new StringBuilder();
        crc.append("# CRC-32/ISO-HDLC (§1): input-hex ('-' = empty) then crc (hex8), per line.\n");
        for (byte[] input : new byte[][] {
                new byte[0],
                "123456789".getBytes(StandardCharsets.US_ASCII),
                "MCTAK".getBytes(StandardCharsets.US_ASCII),
                patternBytes(32, 1),
        }) {
            crc.append(input.length == 0 ? "-" : Wire.toHex(input)).append(' ')
                    .append(String.format("%08x", MctakObject.crc32(input, input.length)))
                    .append('\n');
        }
        put(out, "crc32.txt", crc.toString());

        // ---- kdf_gcm.txt ----
        byte[] objEncNonce = new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12 };
        byte[] objEnc = MctakCrypto.buildObjEnc(key, KDF_KEY_ID, SENDER, XFER_ID,
                Mctak.SCHEME_NONE, 0,
                "MCTAK OBJENC test payload".getBytes(StandardCharsets.UTF_8), objEncNonce);
        StringBuilder kg = new StringBuilder();
        kg.append("# PBKDF2 + GCM vectors (§11). Key derivation: PBKDF2-HMAC-SHA256,\n");
        kg.append("# 210000 iterations, 32 B, salt = UTF-8(\"MCTAK-kdf-v0:\" + channel + \":\" + key_id).\n");
        kg.append("passphrase=").append(KDF_PASSPHRASE).append('\n');
        kg.append("channel=").append(KDF_CHANNEL).append('\n');
        kg.append("key_id=").append(KDF_KEY_ID).append('\n');
        kg.append("key=").append(Wire.toHex(key)).append('\n');
        kg.append("# ENC single-datagram vector: datagrams/enc_pli.hex uses this key.\n");
        kg.append("# OBJENC (§6.1): payload = UTF-8 \"MCTAK OBJENC test payload\", scheme 0,\n");
        kg.append("# sender DEADBEEF, transfer_id 0x1234 (AAD = DEADBEEF ‖ 3412), nonce 01…0c.\n");
        kg.append("objenc_object=").append(Wire.toHex(objEnc)).append('\n');
        put(out, "kdf_gcm.txt", kg.toString());

        // ---- README ----
        put(out, "README.md", README);

        return out;
    }

    /** Hex fixture file: '#' comment lines, then the bytes as hex wrapped at 96 chars. */
    static String hexFile(String comment, byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (String line : wrap(comment, 94))
            sb.append("# ").append(line).append('\n');
        String hex = Wire.toHex(data);
        for (int i = 0; i < hex.length(); i += 96)
            sb.append(hex, i, Math.min(hex.length(), i + 96)).append('\n');
        return sb.toString();
    }

    /** Parse a hex fixture back to bytes (comments and whitespace stripped). */
    static byte[] parseHexFile(String content) {
        StringBuilder hex = new StringBuilder();
        for (String line : content.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#"))
                hex.append(t);
        }
        return Wire.fromHex(hex.toString());
    }

    static byte[] patternBytes(int n, int seed) {
        Xorshift32 prng = new Xorshift32(seed);
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++)
            out[i] = (byte) prng.nextU32();
        return out;
    }

    /** 16 significant digits (§13.2), locale-independent. */
    private static String sig16(double v) {
        return String.format(java.util.Locale.ROOT, "%.16g", v);
    }

    private static java.util.List<String> wrap(String s, int width) {
        java.util.List<String> lines = new java.util.ArrayList<String>();
        String rest = s;
        while (rest.length() > width) {
            int cut = rest.lastIndexOf(' ', width);
            if (cut <= 0)
                cut = width;
            lines.add(rest.substring(0, cut));
            rest = rest.substring(cut).trim();
        }
        lines.add(rest);
        return lines;
    }

    private static void put(Map<String, byte[]> out, String path, String content) {
        out.put(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void put(Map<String, byte[]> out, String path, byte[] content) {
        out.put(path, content);
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("usage: FixtureGen <repo-root>");
            System.exit(2);
        }
        File base = new File(args[0], "docs/payload-spec-fixtures");
        for (Map.Entry<String, byte[]> e : generateAll().entrySet()) {
            File f = new File(base, e.getKey());
            f.getParentFile().mkdirs();
            OutputStream os = new FileOutputStream(f);
            try {
                os.write(e.getValue());
            } finally {
                os.close();
            }
            System.out.println("wrote " + f + " (" + e.getValue().length + " B)");
        }
    }

    private static final String SAMPLE_PLI_COT =
            "<?xml version='1.0' encoding='UTF-8' standalone='yes'?>"
            + "<event version='2.0' uid='MCTAK-deadbeef' type='a-f-G-U-C' how='m-g'"
            + " time='2027-01-15T08:00:00Z' start='2027-01-15T08:00:00Z'"
            + " stale='2027-01-15T08:10:00Z'>"
            + "<point lat='51.5074' lon='-0.1278' hae='36.0' ce='9999999.0' le='9999999.0'/>"
            + "<detail><contact callsign='VIPER-1'/><__group name='Cyan' role='Team Member'/>"
            + "</detail></event>";

    private static final String SAMPLE_MARKER_COT =
            "<?xml version='1.0' encoding='UTF-8' standalone='yes'?>"
            + "<event version='2.0' uid='f7a3c1e0-9b42-4d18-8f6a-2e5d7c901b34' type='a-h-G-U-C-I'"
            + " how='h-g-i-g-o' time='2027-01-15T08:02:11Z' start='2027-01-15T08:02:11Z'"
            + " stale='2027-01-16T08:02:11Z' access='Undefined'>"
            + "<point lat='51.5101234' lon='-0.1401567' hae='42.5' ce='12.3' le='9999999.0'/>"
            + "<detail>"
            + "<status readiness='true'/>"
            + "<archive/>"
            + "<contact callsign='HOSTILE INF SQD'/>"
            + "<remarks source='BAO.F.ATAK.f7a3c1e0' time='2027-01-15T08:02:11Z'>Observed squad-"
            + "sized element moving north along the canal towpath, last seen near the bridge."
            + " Weapons visible. Second observation 08:00 local confirms direction of travel."
            + "</remarks>"
            + "<link uid='ANDROID-deadbeefcafe0123' production_time='2027-01-15T08:02:11Z'"
            + " type='a-f-G-U-C' parent_callsign='VIPER-1' relation='p-p'/>"
            + "<usericon iconsetpath='COT_MAPPING_2525C/a-h/a-h-G-U-C-I'/>"
            + "<color argb='-65536'/>"
            + "<precisionlocation altsrc='DTED2' geopointsrc='USER'/>"
            + "<archive/>"
            + "<_flow-tags_ TAK-Server-e87a1e6d='2027-01-15T08:02:12Z'/>"
            + "</detail></event>";

    private static final String README =
            "# MCTAK golden fixtures (payload-spec.md §13.2)\n"
            + "\n"
            + "Generated by `FixtureGen` (app/src/test/java/…/mctak/FixtureGen.java) from the\n"
            + "reference Java implementation; `FixtureVerifyTest` regenerates and byte-compares\n"
            + "every file, so a checked-in fixture can never drift from the implementation.\n"
            + "Regenerate after an intentional change:\n"
            + "\n"
            + "    java …mctak.FixtureGen <repo-root>\n"
            + "\n"
            + "A clean-room implementation conforms when it (a) byte-reproduces every encode\n"
            + "vector, (b) decodes them to the documented field values, (c) drops every\n"
            + "`frag_malformed/` datagram, and (d) reproduces the math tables exactly.\n"
            + "\n"
            + "## Formats\n"
            + "\n"
            + "- `*.hex` — `#` comment lines describe the vector; remaining lines are the bytes\n"
            + "  in lowercase hex (whitespace insignificant). `symbols_K28/datagrams.hex` holds\n"
            + "  one datagram per line.\n"
            + "- `xorshift32.txt` — `seed <hex8>` line, then that seed's first 16 outputs.\n"
            + "- `soliton_cdf_K{K}.csv` — `d,mu,cdf` rows, 16 significant digits, for the\n"
            + "  Robust Soliton (c 0.1, δ 0.5) at each fixture K.\n"
            + "- `crc32.txt` — `input-hex crc32-hex` pairs (`-` = empty input).\n"
            + "- `kdf_gcm.txt` — `key=value` lines: the PBKDF2 vector and an OBJENC object.\n"
            + "- `deflate/` — XML inputs and their raw-DEFLATE (nowrap) outputs.\n";

    private FixtureGen() {
    }
}
