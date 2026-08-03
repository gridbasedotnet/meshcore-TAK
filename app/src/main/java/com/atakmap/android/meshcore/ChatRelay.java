// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore;

import com.atakmap.android.maps.MapView;
import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.comms.CommsLogger;
import com.atakmap.comms.CommsMapComponent;
import com.atakmap.coremap.cot.event.CotDetail;
import com.atakmap.coremap.cot.event.CotEvent;
import com.atakmap.coremap.log.Log;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Carries chat typed in ATAK back out over the mesh.
 *
 * <p>The inbound half of the bridge put mesh messages into ATAK's GeoChat, which made
 * replying feel like it should work -- but a reply went to the TAK server (or nowhere)
 * and never reached the radio. This closes that loop.
 *
 * <p><b>Why a CommsLogger.</b> ATAK offers no "outbound chat" callback. The alternatives
 * were each wrong for this:
 * <ul>
 *   <li>{@code addOnCotEventListener} fires only for CoT the system does not understand,
 *       so chat never reaches it.</li>
 *   <li>{@code registerPreSendProcessor} is a single slot and is documented as a
 *       fix-up-the-event hook, not a place to send from; taking it would displace
 *       whatever else wanted it.</li>
 *   <li>A {@code PluginConnector} on a contact is the architecturally correct route, but
 *       it is per-contact -- a broadcast to All Chat Rooms, which is how two operators on
 *       a channel actually talk, would never pass through it.</li>
 * </ul>
 * {@link CommsLogger} is the only hook that sees every outbound chat including broadcast.
 * Its javadoc warns it is meant for metrics and debugging; the cost is that we are called
 * for every outbound CoT, so the type check below is the first thing that runs and
 * everything else is skipped cheaply.
 */
public final class ChatRelay implements CommsLogger {

    public static final String TAG = "MeshCoreChatRelay";

    /** ATAK's chat CoT type. */
    private static final String COT_TYPE_CHAT = "b-t-f";

    /** Remembered message ids, so one send is not relayed twice. */
    private static final int SEEN_MAX = 128;

    private final MeshCoreBridge bridge;
    private final MeshCoreBridge.Events events;

    /** Bounded LRU of relayed message ids -- ATAK can emit a send more than once. */
    private final Set<String> relayed = Collections.newSetFromMap(
            new LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
                    return size() > SEEN_MAX;
                }
            });

    /**
     * Wire msg_id → the ATAK messageId it was derived from. The wire id is the
     * messageId's hashCode, which cannot be reversed -- so without this table a
     * delivery receipt for a message the operator TYPED has no way back to the
     * message ATAK stored, and the tick never draws (seen on hardware 2026-07-28:
     * receipt arrived and reported in the pane, chat row stayed bare). Static
     * because the receipt arrives at {@link MeshCoreBridge}, which has no reason
     * to hold a ChatRelay reference just for this lookup; the plugin is a
     * singleton so one table is the truth.
     */
    private static final Map<Integer, String> SENT_MSG_IDS =
            Collections.synchronizedMap(
                    new LinkedHashMap<Integer, String>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<Integer, String> e) {
                            return size() > SEEN_MAX;
                        }
                    });

    /** The ATAK messageId a relayed wire msg_id came from, or null if unknown. */
    static String atakMessageIdFor(int msgId) {
        return SENT_MSG_IDS.get(msgId);
    }

    private boolean registered;

    public ChatRelay(MeshCoreBridge bridge, MeshCoreBridge.Events events) {
        this.bridge = bridge;
        this.events = events;
    }

    public void register() {
        try {
            CommsMapComponent c = CommsMapComponent.getInstance();
            if (c != null) {
                c.registerCommsLogger(this);
                registered = true;
                emit("chat relay armed — replies in ATAK go out over the mesh");
            } else {
                emit("chat relay unavailable (no comms component)");
            }
        } catch (Exception e) {
            Log.e(TAG, "could not register comms logger", e);
            emit("chat relay failed to arm: " + e.getClass().getSimpleName());
        }
    }

    public void unregister() {
        if (!registered)
            return;
        registered = false;
        try {
            CommsMapComponent c = CommsMapComponent.getInstance();
            if (c != null)
                c.unregisterCommsLogger(this);
        } catch (Exception e) {
            Log.w(TAG, "could not unregister comms logger", e);
        }
    }

    /* ------------------------------ CommsLogger ------------------------------ */

    @Override
    public void logSend(CotEvent msg, String destination) {
        relay(msg);
    }

    @Override
    public void logSend(CotEvent msg, String[] toUIDs) {
        relay(msg);
    }

    @Override
    public void logReceive(CotEvent msg, String rxid, String server) {
        // Inbound is already handled by the engine; nothing to do here.
    }

    @Override
    public void dispose() {
        unregister();
    }

    /* -------------------------------- relay -------------------------------- */

    private void relay(CotEvent msg) {
        if (msg == null)
            return;
        if (!COT_TYPE_CHAT.equals(msg.getType())) {
            relayObject(msg);
            return;
        }
        try {
            CotDetail detail = msg.getDetail();
            if (detail == null)
                return;

            CotDetail chat = detail.getFirstChildByName(0, "__chat");
            CotDetail remarks = detail.getFirstChildByName(0, "remarks");
            if (chat == null || remarks == null)
                return;

            String text = remarks.getInnerText();
            if (text == null || text.trim().isEmpty())
                return;

            // Never re-transmit a message that arrived FROM the mesh. Ours are dispatched
            // inbound rather than sent, so they should not land here at all -- but if ATAK
            // ever forwards one, echoing it back onto the air would be a loop that burns
            // airtime and duplicates every message. Match the SENDER segment only: a chat
            // uid is "GeoChat.<senderUid>.<conversationId>...", and a reply typed TO a mesh
            // peer carries "meshcore-" in its conversation id -- a substring test ate the
            // very replies this relay exists to carry (found on hardware 2026-07-28).
            String uid = msg.getUID();
            if (uid != null && (uid.startsWith("GeoChat.meshcore-")
                    || uid.startsWith("meshcore-"))) {
                Log.d(TAG, "skipping mesh-origin chat " + uid);
                return;
            }

            String messageId = chat.getAttribute("messageId");
            String key = (messageId != null) ? messageId : uid;
            if (key != null) {
                synchronized (relayed) {
                    if (!relayed.add(key))
                        return; // already sent this one
                }
            }

            String room = chat.getAttribute("chatroom");

            // If this reply is addressed to a mesh peer, send it scope 1 rather than
            // broadcasting. That matters beyond tidiness: a direct message is the only
            // scope the far end acknowledges, so a broadcast reply can never come back
            // as a delivery tick no matter how well the rest of the chain works.
            Integer dest = null;
            CotDetail grp = chat.getFirstChildByName(0, "chatgrp");
            for (String attr : new String[] { "uid1", "uid0" }) {
                String cand = (grp != null) ? grp.getAttribute(attr) : null;
                dest = senderFromMeshUid(cand);
                if (dest != null)
                    break;
            }
            if (dest == null)
                dest = senderFromMeshUid(chat.getAttribute("id"));

            long ts = System.currentTimeMillis() / 1000L;
            // msgId is scoped per sender and must be non-zero.
            int msgId = (key != null) ? key.hashCode() : (int) ts;
            if (msgId == 0)
                msgId = 1;
            if (key != null)
                SENT_MSG_IDS.put(msgId, key);

            int max = GeoChat.maxTextBytes(GeoChat.SCOPE_BROADCAST, 0, false);
            String sent = clip(text, max);

            boolean ok = (dest != null)
                    ? bridge.sendChat(GeoChat.direct(ts, msgId, dest, sent))
                    : bridge.sendChat(GeoChat.broadcast(ts, msgId, sent));
            if (!ok)
                return;

            String how = (dest != null)
                    ? String.format(Locale.US, "direct %08X", dest) : "broadcast";
            if (!sent.equals(text)) {
                emit(String.format(Locale.US,
                        "mesh tx %s (truncated to %d B): %s", how, max, sent));
            } else {
                emit("mesh tx " + how
                        + (room != null ? " [" + room + "]" : "") + ": " + sent);
            }
        } catch (Exception e) {
            Log.e(TAG, "failed to relay chat to the mesh", e);
            emit("chat NOT relayed: " + e.getClass().getSimpleName());
        }
    }

    /* ---------------------------- generic CoT (§6/§10) ---------------------------- */

    /**
     * The §10 pre-send tap for everything that is not chat: markers, waypoints, routes,
     * drawings — whatever the operator chose to send.
     *
     * <p>The choice of hook decides the semantics, so it is worth being explicit: this sees
     * what ATAK <em>transmits</em>, not what the operator <em>draws</em>. A pin dropped and
     * left alone never reaches here; one the operator sends or shares does. That is the
     * behaviour we want on a shared ISM band — the alternative, relaying every map edit,
     * would put a scribble on the air at ~26 s of airtime per repeater hop.
     *
     * <p>No filtering here beyond de-duplication. {@link com.atakmap.android.meshcore.engine
     * .CotOutboundClassifier} owns the policy and is the component with tests behind it;
     * duplicating its rules here would create two places to be wrong.
     */
    private void relayObject(CotEvent msg) {
        try {
            String uid = msg.getUID();

            // Anything we injected carries the §9.4 loop marker and must never go back out.
            // The classifier catches this too — it is repeated here only to avoid paying
            // XML serialisation for an event that is certain to be dropped.
            if (uid != null && uid.startsWith("meshcore-"))
                return;

            // ATAK emits a send once per destination; relay the first and skip the rest.
            // Keyed on uid + event time so a genuine update to the same marker still goes.
            String key = uid + "@" + (msg.getTime() != null ? msg.getTime().toString() : "");
            synchronized (relayed) {
                if (!relayed.add(key))
                    return;
            }

            StringBuilder sb = new StringBuilder();
            msg.buildXml(sb);
            byte[] xml = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);

            if (!bridge.sendCot(xml, msg.getType(), uid))
                return; // classifier drop or engine refusal; both already counted

            emit("mesh tx object " + msg.getType() + " " + uid
                    + " (" + xml.length + "B pre-compression)");
        } catch (Exception e) {
            Log.e(TAG, "failed to relay object to the mesh", e);
            emit("object NOT relayed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Trim to fit a single datagram, counting UTF-8 bytes rather than characters so a
     * message of accented text or emoji is not cut mid-sequence.
     */
    private static String clip(String text, int maxBytes) {
        byte[] b = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (b.length <= maxBytes)
            return text;
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b, 0, maxBytes);
        java.nio.charset.CharsetDecoder dec =
                java.nio.charset.StandardCharsets.UTF_8.newDecoder();
        dec.onMalformedInput(java.nio.charset.CodingErrorAction.IGNORE);
        try {
            return dec.decode(bb).toString();
        } catch (Exception e) {
            return text.substring(0, Math.min(text.length(), maxBytes));
        }
    }


    /** Recover a mesh sender id from a uid we minted ("meshcore-XXXXXXXX"). */
    private static Integer senderFromMeshUid(String uid) {
        if (uid == null || !uid.startsWith("meshcore-"))
            return null;
        try {
            return (int) Long.parseLong(uid.substring("meshcore-".length()), 16);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void emit(String line) {
        Log.d(TAG, line);
        if (events != null)
            events.onLine(line);
    }

    /** Our own callsign, used only for logging. */
    static String selfCallsign() {
        try {
            MapView mv = MapView.getMapView();
            if (mv != null)
                return mv.getDeviceCallsign();
        } catch (Exception ignored) {
            // not fatal -- naming is cosmetic here
        }
        return "self";
    }
}
