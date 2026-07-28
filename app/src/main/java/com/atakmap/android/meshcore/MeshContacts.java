
package com.atakmap.android.meshcore;

import com.atakmap.android.contact.Contact;
import com.atakmap.android.contact.Contacts;
import com.atakmap.android.contact.IndividualContact;
import com.atakmap.android.contact.PluginConnector;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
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
 * the contact and the map item are the same entity to ATAK, plus a {@link PluginConnector}
 * naming the intent ATAK should fire when the operator sends to them. That connector is
 * what makes the mesh a routable destination rather than a read-only display.
 */
public final class MeshContacts {

    public static final String TAG = "MeshCoreContacts";

    /** Fired by ATAK when the operator sends to a mesh contact. */
    public static final String SEND_CHAT = "com.atakmap.android.meshcore.SEND_CHAT";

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
            // Names the intent ATAK fires to send to this contact. Without a connector
            // the contact exists but is not addressable, which is the half-fix.
            c.addConnector(new PluginConnector(SEND_CHAT));
            contacts.addContact(c);
            Log.d(TAG, "registered mesh contact " + callsign + " (" + uid + ")");
        } catch (Exception e) {
            Log.w(TAG, "could not register contact " + uid, e);
        }
    }
}
