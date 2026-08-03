// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * §13.2/§13.1.8: the golden fixtures MUST ship and MUST pass. Every file on disk must be
 * byte-identical to what {@link FixtureGen} regenerates (fixtures can never drift from the
 * implementation), and the frag_malformed vectors must actually be dropped.
 */
public class FixtureVerifyTest {

    private static File fixturesDir;

    @BeforeClass
    public static void locateFixtures() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (dir != null) {
            File candidate = new File(dir, "docs/payload-spec-fixtures");
            if (candidate.isDirectory()) {
                fixturesDir = candidate;
                return;
            }
            dir = dir.getParentFile();
        }
        fail("docs/payload-spec-fixtures not found above " + System.getProperty("user.dir")
                + " — run FixtureGen <repo-root> first");
    }

    @Test
    public void everyFixtureMatchesRegeneration() throws IOException {
        for (Map.Entry<String, byte[]> e : FixtureGen.generateAll().entrySet()) {
            File f = new File(fixturesDir, e.getKey());
            assertTrue("missing fixture " + e.getKey() + " — rerun FixtureGen", f.isFile());
            byte[] disk = Files.readAllBytes(f.toPath());
            assertArrayEquals("fixture drift in " + e.getKey() + " — rerun FixtureGen and"
                    + " review the diff", e.getValue(), disk);
        }
    }

    @Test
    public void noStrayFixtureFiles() {
        Map<String, byte[]> expected = FixtureGen.generateAll();
        StringBuilder stray = new StringBuilder();
        collectStray(fixturesDir, "", expected, stray);
        assertEquals("unexpected files in fixtures dir:" + stray, 0, stray.length());
    }

    private static void collectStray(File dir, String prefix, Map<String, byte[]> expected,
            StringBuilder stray) {
        File[] files = dir.listFiles();
        if (files == null)
            return;
        for (File f : files) {
            String rel = prefix.isEmpty() ? f.getName() : prefix + "/" + f.getName();
            if (f.isDirectory())
                collectStray(f, rel, expected, stray);
            else if (!expected.containsKey(rel))
                stray.append(' ').append(rel);
        }
    }

    /** The frag_malformed vectors MUST be dropped by a conforming receiver (§6.2). */
    @Test
    public void malformedFragFixturesAreRejected() throws Exception {
        for (String name : new String[] { "k_objlen_mismatch", "oversize_symidx",
                "header_enc_set", "wrong_length" }) {
            byte[] datagram = readHex("frag_malformed/" + name + ".hex");
            try {
                Header h = Header.parse(datagram);
                Frag frag = Frag.decodeBody(Header.body(datagram));
                frag.validate(h.enc());
                fail(name + " was not rejected");
            } catch (MctakParseException expected) {
                // dropped, as required
            }
        }
    }

    /** The worked transfer decodes: any m*-sized tail of the R1 datagrams → object.hex. */
    @Test
    public void symbolsK28TransferDecodes() throws Exception {
        byte[] object = readHex("symbols_K28/object.hex");
        byte[] payload = readHex("symbols_K28/payload.hex");
        String[] lines = new String(
                Files.readAllBytes(new File(fixturesDir, "symbols_K28/datagrams.hex").toPath()),
                StandardCharsets.UTF_8).split("\n");

        FountainDecoder dec = new FountainDecoder(FixtureGen.XFER_ID, object.length);
        int fed = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#"))
                continue;
            byte[] datagram = Wire.fromHex(t);
            Header h = Header.parse(datagram);
            assertEquals(Mctak.KIND_FRAG, h.kind);
            Frag frag = Frag.decodeBody(Header.body(datagram));
            frag.validate(h.enc());
            // Feed only symbols 10…47: 38 = m* survivors, the calibrated decode target.
            if (frag.symIdx >= 10) {
                dec.addSymbol(frag.symIdx, frag.symbol);
                fed++;
            }
        }
        assertEquals(FountainMath.mStar(FixtureGen.XFER_K), fed);
        if (!dec.complete())
            dec.tryGaussianDecode(); // §6.3 RECOMMENDED fallback: decodes closer to K
        assertTrue("m*-sized subset did not decode", dec.complete());
        assertArrayEquals(object, dec.object());
        assertArrayEquals(payload, MctakObject.parsePlain(dec.object()).payload);
    }

    /** deflate/ vectors invert back to their XML inputs. */
    @Test
    public void deflateFixturesInvert() throws Exception {
        for (String name : new String[] { "cot_pli", "cot_marker" }) {
            byte[] xml = Files.readAllBytes(
                    new File(fixturesDir, "deflate/" + name + ".xml").toPath());
            byte[] packed = readHex("deflate/" + name + ".deflate.hex");
            assertArrayEquals(name, xml, DeflateCodec.inflate(packed, Mctak.OBJ_MAX));
        }
    }

    private static byte[] readHex(String rel) throws IOException {
        return FixtureGen.parseHexFile(new String(
                Files.readAllBytes(new File(fixturesDir, rel).toPath()), StandardCharsets.UTF_8));
    }
}
