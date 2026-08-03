// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Pli;
import com.atakmap.android.meshcore.mctak.Receipt;
import com.atakmap.android.meshcore.mctak.Who;

/**
 * What the ATAK glue asks the engine to send — a tagged union over the outbound cases.
 * Build via the static factories; {@link MctakEngine#send} dispatches on {@link #type}.
 *
 * The glue constructs the typed wire payloads itself (it owns CoT-field extraction and
 * {@code ts}/{@code msg_id} generation); {@link Type#COT} is the generic pre-send-tap path
 * where the engine classifies (§10) and, if it survives, ships the raw event XML through
 * the transfer path as content type 0.
 *
 * {@link #tag} is an opaque correlation object the engine never interprets: it comes back
 * on {@link EngineListener#onSendExpired}, {@link EngineListener#onTransferDelivered} and
 * {@link EngineListener#onTransferFailed} so the glue can flip chat states / transfer UX
 * without keeping its own maps keyed on engine ids.
 */
public final class SendRequest {

    public enum Type {
        PLI, CHAT, RECEIPT, IDENT, WHO, COT
    }

    public final Type type;
    /** Set iff {@link #type} == PLI. */
    public final Pli pli;
    /** Set iff {@link #type} == CHAT. Oversize chat is routed to the transfer path automatically (§5.2). */
    public final GeoChat chat;
    /** Set iff {@link #type} == RECEIPT. Read receipts are pref-gated in the engine (§5.3). */
    public final Receipt receipt;
    /** Set iff {@link #type} == IDENT. Also becomes the engine's WHO-reply template (§5.5). */
    public final Ident ident;
    /** Set iff {@link #type} == WHO. Requester-side rate limits (§5.5) are enforced by the engine. */
    public final Who who;
    /** Set iff {@link #type} == COT: the raw CoT event XML bytes. */
    public final byte[] cotXml;
    /** COT only: the event's {@code type} attribute (e.g. "a-f-G-U-C", "b-t-f"). */
    public final String cotType;
    /** COT only: the event's {@code uid} attribute. */
    public final String cotUid;
    /** Opaque correlation for async outcome callbacks; may be null. */
    public final Object tag;

    private SendRequest(Type type, Pli pli, GeoChat chat, Receipt receipt, Ident ident,
            Who who, byte[] cotXml, String cotType, String cotUid, Object tag) {
        this.type = type;
        this.pli = pli;
        this.chat = chat;
        this.receipt = receipt;
        this.ident = ident;
        this.who = who;
        this.cotXml = cotXml;
        this.cotType = cotType;
        this.cotUid = cotUid;
        this.tag = tag;
    }

    public static SendRequest pli(Pli pli) {
        return new SendRequest(Type.PLI, pli, null, null, null, null, null, null, null, null);
    }

    public static SendRequest chat(GeoChat chat, Object tag) {
        return new SendRequest(Type.CHAT, null, chat, null, null, null, null, null, null, tag);
    }

    public static SendRequest receipt(Receipt receipt) {
        return new SendRequest(Type.RECEIPT, null, null, receipt, null, null, null, null, null,
                null);
    }

    public static SendRequest ident(Ident ident) {
        return new SendRequest(Type.IDENT, null, null, null, ident, null, null, null, null, null);
    }

    public static SendRequest who(Who who) {
        return new SendRequest(Type.WHO, null, null, null, null, who, null, null, null, null);
    }

    public static SendRequest cot(byte[] cotXml, String cotType, String cotUid, Object tag) {
        return new SendRequest(Type.COT, null, null, null, null, null, cotXml, cotType, cotUid,
                tag);
    }
}
