// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Guards against capability that exists but cannot be reached.
 *
 * <p>Every other test here proves the engine is <em>correct</em>. None of them can prove it is
 * <em>called</em>. That gap is not hypothetical: IDENT transmission was fully implemented,
 * spec'd in §5.4 and unit-tested at the codec layer, yet no code path ever invoked it — so
 * every peer rendered this node as {@code MC-XXXXXXXX} indefinitely and no WHO was ever
 * answerable. The engine tests passed throughout. Hardware testing missed it too, because the
 * far end was always a Python tool that did transmit IDENT.
 *
 * <p>So: for each guarded class, every public non-{@code @Override} method must either have a
 * caller somewhere in {@code app/src/main}, or carry an explicit entry in that class's
 * allowlist saying why not. The check fails in <b>both</b> directions — an unreachable method
 * with no allowlist entry is new dead capability, and an allowlisted method that has since
 * gained a caller is a stale entry to delete. The second direction is what makes the list
 * shrink instead of rot.
 *
 * <p>Deliberately source-level and coarse. It matches {@code .name(} against any receiver, so
 * it under-reports rather than over-reports; a method reached only from tests still counts as
 * unreachable, which is the point — test-only reachability is not a shipped feature.
 */
public class EngineReachabilityTest {

    /** Matches a Java method declaration opening a line, capturing the method name. */
    private static final Pattern SIGNATURE = Pattern.compile(
            "^\\s*public\\s+(?:static\\s+|synchronized\\s+|final\\s+)*"
                    + "[\\w<>\\[\\],.\\s?]+?\\s+(\\w+)\\s*\\(");

    /** Java keywords that {@link #SIGNATURE} can match on control-flow lines. */
    private static final List<String> NOT_METHODS =
            java.util.Arrays.asList("if", "for", "while", "switch", "catch", "return", "new");

    private static File mainRoot;

    @BeforeClass
    public static void locateSources() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (dir != null) {
            File candidate = new File(dir, "app/src/main/java");
            if (candidate.isDirectory()) {
                mainRoot = candidate;
                return;
            }
            dir = dir.getParentFile();
        }
        fail("app/src/main/java not found above " + System.getProperty("user.dir"));
    }

    /**
     * Engine API built but not reachable from the app, with the reason each is parked.
     *
     * <p>Ordered roughly by how much an operator would notice. Delete an entry the moment its
     * method gains a caller — the test will tell you which.
     */
    private static Map<String, String> engineAllowlist() {
        Map<String, String> a = new LinkedHashMap<String, String>();

        // --- Features the spec advertises that the UI cannot reach. ---
        a.put("sendReceipt", "§5.3 receipts are emitted by the engine's own auto-receipt path;"
                + " this manual entry point has no caller");
        a.put("sendWho", "§5.5 late-joiner discovery: the engine answers WHO but never asks");
        a.put("setEncKey", "§7 ENC/OBJENC payload encryption — no key management UI, so"
                + " confidentiality currently rests entirely on the MeshCore channel PSK");
        a.put("setEncSend", "§7 as setEncKey: no UI to turn it on");
        a.put("setReadReceipts", "§5.3 read-receipt pref, default OFF, no settings control");
        a.put("setPliChatOnly", "airtime-conservation mode with no settings control");
        a.put("setCotObjectCapBytes", "§6 object size cap, left at its default");
        a.put("setDutyOverride", "§8 regional duty-cycle override, left at its default");
        a.put("resendTransfer", "§6.4 manual transfer retry — no UI affordance");

        // --- Convenience wrappers superseded by the typed send(SendRequest) path. ---
        a.put("sendIdent", "superseded: MeshCoreBridge.sendIdent uses send(SendRequest.ident())"
                + " so the engine also installs the WHO-reply template");
        a.put("setSelfIdent", "superseded: send(SendRequest.ident()) sets the template as a"
                + " side effect, which is the path the bridge takes");

        // --- Introspection intended for the pane's diagnostics, not yet surfaced. ---
        a.put("bucketFraction", "airtime-budget gauge for the pane; not displayed yet");
        a.put("currentSeq", "§3 seq, for persisting across restarts; not persisted yet");
        a.put("identFor", "IDENT cache lookup for diagnostics");
        a.put("selfSender", "own sender id for diagnostics");
        a.put("senderForUid", "uid→sender reverse lookup for diagnostics");
        a.put("uidFor", "sender→uid lookup for diagnostics");

        return a;
    }

    private static Map<String, String> clientAllowlist() {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("sendSelfAdvert", "manual advert push; the radio adverts on its own schedule");
        a.put("setAdvertLatLon", "positions the radio's own advert — the plugin sources"
                + " position from ATAK's self marker instead");
        a.put("unknownFrameCount", "unparseable-frame counter for diagnostics");
        return a;
    }

    @Test
    public void everyEngineEntryPointIsReachableOrExplained() throws IOException {
        assertReachable("engine/MctakEngine.java", engineAllowlist());
    }

    @Test
    public void everyCompanionClientEntryPointIsReachableOrExplained() throws IOException {
        assertReachable("companion/CompanionClient.java", clientAllowlist());
    }

    /**
     * @param relativePath the guarded class, relative to {@code com/atakmap/android/meshcore}
     * @param allowlist    method name → why it has no caller
     */
    private void assertReachable(String relativePath, Map<String, String> allowlist)
            throws IOException {
        File target = new File(mainRoot, "com/atakmap/android/meshcore/" + relativePath);
        assertTrue("guarded class missing: " + relativePath + " — if it moved, update this test",
                target.isFile());

        List<String> declared = publicMethods(target);
        assertTrue("parsed no public methods from " + relativePath
                + " — the signature regex has probably drifted", declared.size() > 0);

        String callers = concatMainSourcesExcept(target);

        TreeSet<String> unreachable = new TreeSet<String>();
        for (String name : declared) {
            if (!Pattern.compile("\\." + Pattern.quote(name) + "\\s*\\(").matcher(callers).find())
                unreachable.add(name);
        }

        // Direction 1: new dead capability.
        TreeSet<String> unexplained = new TreeSet<String>(unreachable);
        unexplained.removeAll(allowlist.keySet());
        if (!unexplained.isEmpty()) {
            fail(relativePath + ": " + unexplained.size() + " public method(s) have no caller in"
                    + " app/src/main and no allowlist entry: " + unexplained
                    + "\nEither wire them up, or add an entry to EngineReachabilityTest saying"
                    + " why they are parked. Shipping capability the UI cannot reach is how"
                    + " IDENT stayed dead through a full beta.");
        }

        // Direction 2: stale allowlist — a parked method that has since been wired.
        TreeSet<String> revived = new TreeSet<String>(allowlist.keySet());
        revived.retainAll(declared);
        revived.removeAll(unreachable);
        if (!revived.isEmpty()) {
            fail(relativePath + ": " + revived + " now has a caller — delete the allowlist"
                    + " entry in EngineReachabilityTest. Keeping it would hide the next"
                    + " method that goes dead.");
        }

        // Direction 3: an allowlist entry naming a method that no longer exists.
        TreeSet<String> phantom = new TreeSet<String>(allowlist.keySet());
        phantom.removeAll(declared);
        if (!phantom.isEmpty()) {
            fail(relativePath + ": allowlist names method(s) that no longer exist: " + phantom
                    + " — delete them.");
        }
    }

    /** Public, non-{@code @Override} method names declared in one source file. */
    private static List<String> publicMethods(File f) throws IOException {
        List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
        String className = f.getName().replace(".java", "");
        List<String> names = new ArrayList<String>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = SIGNATURE.matcher(lines.get(i));
            if (!m.find())
                continue;
            String name = m.group(1);
            if (NOT_METHODS.contains(name) || name.equals(className))
                continue; // control flow, or the constructor
            if (precededByOverride(lines, i))
                continue; // interface/framework callback: invoked by contract, not by name
            if (!names.contains(name))
                names.add(name);
        }
        Collections.sort(names);
        return names;
    }

    /** Looks back over annotations and javadoc-close for an {@code @Override}. */
    private static boolean precededByOverride(List<String> lines, int declIndex) {
        for (int i = declIndex - 1; i >= 0 && i >= declIndex - 3; i--) {
            String s = lines.get(i).trim();
            if (s.startsWith("@Override"))
                return true;
            if (s.isEmpty() || s.startsWith("@") || s.startsWith("*") || s.startsWith("/*"))
                continue;
            break;
        }
        return false;
    }

    /** Every main source except the guarded class itself, concatenated. */
    private static String concatMainSourcesExcept(File exclude) throws IOException {
        StringBuilder sb = new StringBuilder();
        collect(mainRoot, exclude, sb);
        return sb.toString();
    }

    private static void collect(File dir, File exclude, StringBuilder sb) throws IOException {
        File[] entries = dir.listFiles();
        if (entries == null)
            return;
        for (File e : entries) {
            if (e.isDirectory())
                collect(e, exclude, sb);
            else if (e.getName().endsWith(".java") && !e.equals(exclude))
                sb.append(new String(Files.readAllBytes(e.toPath()), StandardCharsets.UTF_8))
                        .append('\n');
        }
    }
}
