// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * {@link OutboundClassifier} for the §10 pre-send tap. PLI, chat, and receipts reach the
 * engine through their typed {@link SendRequest} paths, so classification here is pure
 * subtraction: drop what another path already carries (self marker → PLI beacon,
 * {@code b-t-f*} → chat/receipt hooks), drop what must not loop back onto the mesh
 * (§9.4 marker), drop everything generic when the "PLI/chat only" pref is set — and let
 * the rest ride the transfer path as content 0.
 *
 * Check order (first match wins): loop marker → self marker → chat path → pref. All four
 * are drops, so the order only decides which reason the facade reports; the loop marker
 * comes first because echoing mesh traffic back is the one outcome that harms the whole
 * net, not just this node's airtime.
 *
 * The loop-marker test is a byte scan for the {@code <__meshcore} tag open followed by a
 * tag-ending character ({@code /}, {@code >}, or whitespace — serializers differ on
 * {@code <__meshcore/>} vs {@code <__meshcore />}), not an XML parse: the engine has no
 * XML parser by design (the glue owns well-formedness, §9.4 injection, and MapItem
 * stripping) and a scan cannot be defeated by the entity/namespace tricks a lenient
 * parser might normalize away.
 *
 * Threading: called only under the engine lock; the two settings are plain fields.
 * Null {@code cotType}/{@code cotUid}/{@code cotXml} match nothing — when in doubt the
 * answer is {@link Route#TRANSFER_COT} (§10 catch-all, never a silent loss).
 */
public final class CotOutboundClassifier implements OutboundClassifier {

    /** §9.4 loop-guard detail child, as injected by the glue on inbound dispatch. */
    private static final byte[] LOOP_MARKER_OPEN = {
            '<', '_', '_', 'm', 'e', 's', 'h', 'c', 'o', 'r', 'e'
    };

    /** GeoChat family prefix (§10): {@code b-t-f} chat, {@code b-t-f-d}/{@code b-t-f-r} receipts. */
    private static final String CHAT_TYPE = "b-t-f";

    private String selfMarkerUid;
    private boolean pliChatOnly;

    @Override
    public void setSelfMarkerUid(String uid) {
        this.selfMarkerUid = uid;
    }

    @Override
    public void setPliChatOnly(boolean enabled) {
        this.pliChatOnly = enabled;
    }

    @Override
    public Route classify(String cotType, String cotUid, byte[] cotXml) {
        if (hasLoopMarker(cotXml))
            return Route.DROP_LOOP_MARKER;
        if (selfMarkerUid != null && selfMarkerUid.equals(cotUid))
            return Route.DROP_SELF_MARKER;
        if (isChatFamily(cotType))
            return Route.DROP_CHAT_PATH;
        if (pliChatOnly)
            return Route.DROP_PREF;
        return Route.TRANSFER_COT;
    }

    /** {@code b-t-f} exactly, or a {@code b-t-f-} subtype — not e.g. {@code b-t-fx}. */
    private static boolean isChatFamily(String cotType) {
        if (cotType == null)
            return false;
        return cotType.equals(CHAT_TYPE) || cotType.startsWith(CHAT_TYPE + "-");
    }

    private static boolean hasLoopMarker(byte[] xml) {
        if (xml == null)
            return false;
        int limit = xml.length - LOOP_MARKER_OPEN.length; // need one byte after the name
        outer:
        for (int i = 0; i < limit; i++) {
            for (int j = 0; j < LOOP_MARKER_OPEN.length; j++) {
                if (xml[i + j] != LOOP_MARKER_OPEN[j])
                    continue outer;
            }
            byte next = xml[i + LOOP_MARKER_OPEN.length];
            if (next == '/' || next == '>' || next == ' ' || next == '\t' || next == '\r'
                    || next == '\n')
                return true;
            // A longer element name that merely shares the prefix — keep scanning.
        }
        return false;
    }
}
