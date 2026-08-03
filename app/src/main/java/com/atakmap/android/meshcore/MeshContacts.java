// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore;

import com.atakmap.android.chat.GeoChatConnector;
import com.atakmap.android.contact.Contact;
import com.atakmap.android.contact.Contacts;
import com.atakmap.android.contact.IndividualContact;
import com.atakmap.android.contact.PluginConnector;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.comms.NetConnectString;
import com.atakmap.coremap.log.Log;

/**
 * Registers mesh peers as real ATAK contacts.
 *
 * <p>Peers existed only as map markers, which is enough to see someone but not enough to
 * talk to them. A direct message opens a 1:1 conversation, and ATAK then tries to route
 * it to a contact — with none registered it threw
 * {@code "Send to unknown contact meshcore-BEEF0003"} on every inbound direct chat, and
 * a reply had nowhere to go at all.
 *
 * <p>Each peer gets an {@link IndividualContact} keyed on the same uid as its marker, so
 * the contact and the map item are the same entity to ATAK, plus a
 * {@link GeoChatConnector} so ATAK treats the peer as a chat endpoint.
 *
 * <p><b>Why a GeoChatConnector and not a {@link PluginConnector}.</b> A PluginConnector
 * renders as a plug icon and routes through {@code ContactConnectorManager}, which has no
 * chat window to offer — the contact was addressable but there was nowhere to type
 * (see docs/HANDOFF.md, "the one blocker"). A GeoChatConnector is what gives a contact
 * the chat bubble and ATAK's own conversation UI. Deliberately the ONLY connector:
 * {@code getDefaultConnector} short-circuits when a single connector exists, which makes
 * the bubble the default regardless of what the operator tapped in an earlier build —
 * the last-selected connector is remembered in prefs and would otherwise keep the dead
 * plug icon on top. And with no PluginConnector present,
 * {@code ChatManagerMapComponent.sendMessageToDests} falls through to the network path
 * ({@code GeoChatService.sendMessage} to this connector's address), which is exactly the
 * traffic {@link ChatRelay} overhears — so a typed reply gets the same dedup, clipping
 * and direct-scope handling a broadcast already does.
 */
public final class MeshContacts {

    public static final String TAG = "MeshCoreContacts";

    /**
     * The chat "address" every mesh peer advertises to ATAK. The real transport is the
     * mesh: this address exists so ATAK considers the peer routable and hands the message
     * to the comms layer, where {@link ChatRelay} picks it up. Loopback so nothing leaks
     * onto an actual network, and port 9 (discard) rather than 17012 because ATAK itself
     * listens on the GeoChat port — a loopback datagram there would arrive as a phantom
     * inbound message.
     */
    private static final NetConnectString MESH_ENDPOINT =
            NetConnectString.fromString("127.0.0.1:9:udp");

    private MeshContacts() {
    }

    /**
     * Create or refresh the contact for a mesh peer.
     *
     * <p>Safe to call on every IDENT and every position report: ATAK keys contacts by
     * uuid, so a repeat is an update rather than a duplicate.
     *
     * @param uid      the peer's map uid — must match the marker's, or ATAK treats the
     *                 contact and the marker as two different people
     * @param callsign display name
     */
    public static void register(String uid, String callsign) {
        if (uid == null || callsign == null)
            return;
        try {
            Contacts contacts = Contacts.getInstance();
            if (contacts == null)
                return;

            Contact existing = contacts.getContactByUuid(uid);
            if (existing instanceof IndividualContact) {
                // Callsigns change when a node re-IDENTs; keep the display name honest
                // rather than leaving the first name we ever saw.
                if (!callsign.equals(existing.getName()))
                    ((IndividualContact) existing).setName(callsign);
                // Contacts outlive plugin reloads within an ATAK session, so one
                // registered by an earlier build may still carry the old connector set.
                ensureChatConnector((IndividualContact) existing);
                return;
            }

            // Associate the marker so selecting the contact centres on it and the two
            // stay linked; null is tolerated if the marker has not landed yet.
            MapItem marker = null;
            try {
                MapView mv = MapView.getMapView();
                if (mv != null && mv.getRootGroup() != null)
                    marker = mv.getRootGroup().deepFindUID(uid);
            } catch (Exception ignored) {
                // association is a nicety, not a requirement
            }

            IndividualContact c = new IndividualContact(callsign, uid, marker);
            ensureChatConnector(c);
            contacts.addContact(c);
            Log.d(TAG, "registered mesh contact " + callsign + " (" + uid + ")");
        } catch (Exception e) {
            Log.w(TAG, "could not register contact " + uid, e);
        }
    }

    /** The peer's one connector is the chat bubble; anything else is stripped. */
    private static void ensureChatConnector(IndividualContact c) {
        c.removeConnector(PluginConnector.CONNECTOR_TYPE);
        if (!c.hasConnector(GeoChatConnector.CONNECTOR_TYPE))
            c.addConnector(new GeoChatConnector(MESH_ENDPOINT));
    }
}
