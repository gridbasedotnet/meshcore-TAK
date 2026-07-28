
package com.atakmap.android.meshcore;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.atak.plugins.impl.PluginLayoutInflater;
import com.atakmap.android.dropdown.DropDown.OnStateListener;
import com.atakmap.android.dropdown.DropDownReceiver;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.meshcore.companion.ChannelDataRecv;
import com.atakmap.android.meshcore.companion.ChannelMsgRecvV3;
import com.atakmap.android.meshcore.companion.CompanionClient;
import com.atakmap.android.meshcore.companion.CompanionLogger;
import com.atakmap.android.meshcore.companion.ContactFrame;
import com.atakmap.android.meshcore.companion.ContactMsgRecvV3;
import com.atakmap.android.meshcore.companion.DeviceInfo;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.companion.SendConfirmedPush;
import com.atakmap.android.meshcore.companion.ble.BleCompanionTransport;
import com.atakmap.android.meshcore.companion.ble.BleScanner;
import com.atakmap.android.meshcore.mctak.Header;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.Pli;
import com.atakmap.android.meshcore.mctak.Wire;
import com.atakmap.android.meshcore.plugin.R;
import com.atakmap.coremap.log.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Plugin UI: find MeshCore radios over BLE, run a companion session, and show what
 * arrives.
 *
 * <p>Sits on {@link CompanionClient} rather than the raw transport, so the firmware
 * handshake, contact iteration and frame draining are handled for us and the pane sees
 * decoded session events. Inbound channel datagrams are parsed far enough to name the
 * MCTAK kind and decode PLIs; the transfer engine and CoT injection layer above this.
 */
public class MeshCoreDropDownReceiver extends DropDownReceiver implements
        OnStateListener, CompanionClient.Listener {

    public static final String TAG = MeshCoreDropDownReceiver.class
            .getSimpleName();

    public static final String SHOW_PLUGIN = "com.atakmap.android.meshcore.SHOW_PLUGIN";

    /** Status pane, not a capture tool -- keep the log bounded. */
    private static final int MAX_LOG_LINES = 60;

    private final View templateView;
    private final Context pluginContext;
    /** Host app context: the plugin context cannot register receivers or reach system services. */
    private final Context atakContext;

    private final TextView statusView;
    private final TextView logView;
    private final LinearLayout deviceList;
    private final Button scanButton;
    private final Button disconnectButton;
    private final Button sendPliButton;

    private final BluetoothAdapter adapter;
    private BleScanner scanner;
    private BleCompanionTransport transport;
    private CompanionClient client;
    private MeshCoreBridge bridge;

    private final List<String> logLines = new ArrayList<>();
    private final SimpleDateFormat stamp =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    public MeshCoreDropDownReceiver(final MapView mapView,
            final Context context) {
        super(mapView);
        this.pluginContext = context;
        this.atakContext = mapView.getContext().getApplicationContext();

        templateView = PluginLayoutInflater.inflate(context,
                R.layout.main_layout, null);

        statusView = templateView.findViewById(R.id.status);
        logView = templateView.findViewById(R.id.log);
        deviceList = templateView.findViewById(R.id.devices);
        scanButton = templateView.findViewById(R.id.scan);
        disconnectButton = templateView.findViewById(R.id.disconnect);
        sendPliButton = templateView.findViewById(R.id.sendpli);

        BluetoothManager bm = (BluetoothManager) atakContext
                .getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();

        scanButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startScan();
            }
        });

        disconnectButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSession("user disconnected");
            }
        });

        sendPliButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendSelfPli();
            }
        });

        if (adapter == null) {
            setStatus("No Bluetooth adapter");
            scanButton.setEnabled(false);
        } else if (!adapter.isEnabled()) {
            setStatus("Bluetooth is off");
        } else {
            setStatus("Ready");
            showBondedDevices();
        }
    }

    /* ------------------------------ scanning ------------------------------ */

    private void startScan() {
        if (adapter == null || !adapter.isEnabled()) {
            setStatus("Bluetooth is off");
            return;
        }
        deviceList.removeAllViews();
        showBondedDevices();

        scanner = new BleScanner(adapter);
        setStatus("Scanning…");
        scanButton.setEnabled(false);
        append("scan started (prefix " + BleScanner.DEFAULT_NAME_PREFIX + ")");

        boolean started = scanner.startScan(new BleScanner.Callback() {
            @Override
            public void onDeviceFound(final BluetoothDevice device,
                    final String name, final int rssi) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        addDeviceRow(device, name, rssi);
                        append("found " + describe(device, name) + "  " + rssi + " dBm");
                    }
                });
            }

            @Override
            public void onScanFinished() {
                post(new Runnable() {
                    @Override
                    public void run() {
                        scanButton.setEnabled(true);
                        if (client == null || !client.isReady())
                            setStatus("Scan finished");
                        append("scan finished");
                    }
                });
            }
        });

        if (!started) {
            scanButton.setEnabled(true);
            setStatus("Scan failed to start");
            append("scan failed to start (permission or adapter state)");
        }
    }

    /** Bonded radios are connectable without scanning first. */
    private void showBondedDevices() {
        if (adapter == null)
            return;
        try {
            BleScanner s = new BleScanner(adapter);
            for (BluetoothDevice d : s.bondedDevices())
                addDeviceRow(d, d.getName(), 0);
        } catch (SecurityException e) {
            append("cannot list bonded devices: permission denied");
        }
    }

    private void addDeviceRow(final BluetoothDevice device, final String name,
            final int rssi) {
        final String addr = device.getAddress();
        for (int i = 0; i < deviceList.getChildCount(); i++) {
            if (addr.equals(deviceList.getChildAt(i).getTag()))
                return; // already listed
        }

        Button row = new Button(deviceList.getContext());
        row.setAllCaps(false);
        row.setTag(addr);
        row.setText(describe(device, name) + (rssi != 0 ? "   " + rssi + " dBm" : ""));
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                connectTo(device, name);
            }
        });
        deviceList.addView(row);
    }

    /* ----------------------------- session ----------------------------- */

    private void connectTo(BluetoothDevice device, String name) {
        if (scanner != null)
            scanner.stopScan();
        closeSession(null);

        setStatus("Connecting to " + describe(device, name) + "…");
        append("connecting to " + describe(device, name));

        transport = new BleCompanionTransport(atakContext, device);
        client = new CompanionClient(transport, "ATAK-MeshCore", new CompanionLogger() {
            @Override
            public void debug(String msg) {
                Log.d(TAG, msg);
            }

            @Override
            public void warn(String msg) {
                Log.w(TAG, msg);
            }
        });
        bridge = new MeshCoreBridge(client, new MeshCoreBridge.Events() {
            @Override
            public void onLine(final String line) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        append(line);
                    }
                });
            }
        });
        client.setListener(this);
        client.connect();
    }

    private void closeSession(String reason) {
        if (bridge != null) {
            bridge.shutdown();
            bridge = null;
        }
        if (client != null) {
            try {
                client.disconnect();
                client.shutdown();
            } catch (Exception e) {
                Log.w(TAG, "error shutting down client", e);
            }
            client = null;
        }
        if (transport != null) {
            try {
                transport.shutdown();
            } catch (Exception e) {
                Log.w(TAG, "error shutting down transport", e);
            }
            transport = null;
        }
        if (reason != null) {
            setStatus(reason);
            append(reason);
        }
        disconnectButton.setEnabled(false);
        sendPliButton.setEnabled(false);
    }

    /* -------------------- CompanionClient.Listener -------------------- */

    @Override
    public void onReady(final SelfInfo self, final DeviceInfo device) {
        post(new Runnable() {
            @Override
            public void run() {
                String fw = (device != null) ? device.fwVersion : "?";
                String mfr = (device != null) ? device.manufacturer : "?";
                setStatus("Session ready — fw " + fw);
                append("ready: " + mfr + " fw " + fw
                        + (device != null ? " (v" + device.fwVerCode + ")" : ""));
                if (self != null && self.pubKey != null && self.pubKey.length >= 4) {
                    append("self key " + Wire.toHex(
                            new byte[] { self.pubKey[0], self.pubKey[1],
                                    self.pubKey[2], self.pubKey[3] }));
                }
                disconnectButton.setEnabled(true);
                sendPliButton.setEnabled(true);
                scanButton.setEnabled(true);
                if (bridge != null && self != null)
                    bridge.onReady(self);
                if (client != null) {
                    // Read the first few slots so the operator can see which is
                    // Public and which is private before transmitting.
                    for (int i = 0; i < 4; i++)
                        client.requestChannel(i);
                    client.requestContacts(null);
                }
            }
        });
    }

    /** The MCTAK CoT path: parse the header so we can name what arrived. */
    @Override
    public void onChannelData(final ChannelDataRecv data) {
        post(new Runnable() {
            @Override
            public void run() {
                if (data == null || data.data == null) {
                    append("channel data: empty");
                    return;
                }
                if (bridge != null)
                    bridge.onDatagram(data);
                String snr = String.format(Locale.US, "%.1f dB", data.snrDb());
                try {
                    Header h = Header.parse(data.data);
                    String line = "rx " + kindName(h.kind) + " from "
                            + String.format(Locale.US, "%08X", h.sender)
                            + " seq " + h.seq + "  " + snr;
                    if (h.kind == Mctak.KIND_PLI
                            && data.data.length >= Mctak.HDR_LEN + Pli.BODY_LEN) {
                        Pli p = Pli.decodeBody(Wire.slice(data.data, Mctak.HDR_LEN,
                                Pli.BODY_LEN));
                        line += "\n            " + String.format(Locale.US,
                                "%.5f, %.5f", p.lat7 / 1e7, p.lon7 / 1e7);
                        if (p.alt != Pli.ALT_UNKNOWN)
                            line += "  " + (p.alt - 1000) + " m";
                        if (p.battery != Pli.BATTERY_UNKNOWN)
                            line += "  batt " + p.battery + "%";
                    }
                    append(line);
                } catch (Exception e) {
                    append("rx " + data.data.length + "B (not MCTAK) " + snr);
                }
            }
        });
    }

    @Override
    public void onChannelText(final ChannelMsgRecvV3 msg) {
        post(new Runnable() {
            @Override
            public void run() {
                append("channel text received");
            }
        });
    }

    @Override
    public void onDirectText(final ContactMsgRecvV3 msg) {
        post(new Runnable() {
            @Override
            public void run() {
                append("direct text received");
            }
        });
    }

    @Override
    public void onContact(final ContactFrame contact) {
        post(new Runnable() {
            @Override
            public void run() {
                append("contact: " + safeContactName(contact));
            }
        });
    }

    @Override
    public void onChannelInfo(final com.atakmap.android.meshcore.companion.ChannelInfo channel) {
        post(new Runnable() {
            @Override
            public void run() {
                if (channel == null)
                    return;
                boolean configured = false;
                if (channel.secret != null) {
                    for (byte b : channel.secret) {
                        if (b != 0) {
                            configured = true;
                            break;
                        }
                    }
                }
                append("channel " + channel.channelIdx + ": "
                        + (channel.name != null && !channel.name.isEmpty()
                                ? channel.name : "(unnamed)")
                        + (configured ? "  key-fp " + keyFingerprint(channel.secret)
                                : "  [empty]"));
            }
        });
    }

    @Override
    public void onSendConfirmed(final SendConfirmedPush confirmed) {
        post(new Runnable() {
            @Override
            public void run() {
                append("send confirmed");
            }
        });
    }

    @Override
    public void onIncompatibleFirmware(final int fwVerCode) {
        post(new Runnable() {
            @Override
            public void run() {
                setStatus("Incompatible firmware (v" + fwVerCode + ")");
                append("firmware v" + fwVerCode + " is below the required v"
                        + CompanionClient.APP_TARGET_VER + "; disconnecting");
                disconnectButton.setEnabled(false);
            }
        });
    }

    @Override
    public void onDisconnected(final String reason) {
        post(new Runnable() {
            @Override
            public void run() {
                setStatus("Disconnected" + (reason != null ? ": " + reason : ""));
                append("disconnected" + (reason != null ? ": " + reason : ""));
                disconnectButton.setEnabled(false);
                sendPliButton.setEnabled(false);
            }
        });
    }

    /**
     * Take ATAK's own position and push it out over the mesh as an MCTAK PLI.
     * Transmits on the private channel slot -- see MeshCoreBridge.CHANNEL_PRIVATE.
     */
    private void sendSelfPli() {
        if (bridge == null) {
            append("not connected");
            return;
        }
        com.atakmap.android.maps.Marker selfMarker = getMapView().getSelfMarker();
        if (selfMarker == null || selfMarker.getPoint() == null
                || !selfMarker.getPoint().isValid()) {
            append("no self position yet (GPS not fixed)");
            return;
        }
        com.atakmap.coremap.maps.coords.GeoPoint p = selfMarker.getPoint();
        double alt = p.isAltitudeValid() ? p.getAltitude() : Double.NaN;

        Pli pli = Pli.of(System.currentTimeMillis() / 1000L,
                p.getLatitude(), p.getLongitude(), alt,
                Double.NaN, Double.NaN, -1, Pli.TEAM_UNKNOWN, Pli.ROLE_UNKNOWN);

        append(String.format(Locale.US, "sending PLI %.5f, %.5f on private ch",
                p.getLatitude(), p.getLongitude()));
        bridge.sendPli(pli);
    }

    /**
     * Short SHA-256 prefix of a channel PSK. Two radios must show the same
     * fingerprint on a slot to exchange traffic on it; the key itself is never
     * logged.
     */
    private static String keyFingerprint(byte[] secret) {
        if (secret == null || secret.length == 0)
            return "none";
        try {
            java.security.MessageDigest md = java.security.MessageDigest
                    .getInstance("SHA-256");
            byte[] h = md.digest(secret);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++)
                sb.append(String.format(Locale.US, "%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    /* -------------------------------- util -------------------------------- */

    private static String kindName(int kind) {
        switch (kind) {
            case Mctak.KIND_PLI:
                return "PLI";
            case Mctak.KIND_GEOCHAT:
                return "CHAT";
            case Mctak.KIND_RECEIPT:
                return "RECEIPT";
            case Mctak.KIND_FRAG:
                return "FRAG";
            case Mctak.KIND_XFER_STATUS:
                return "XFER";
            case Mctak.KIND_IDENT:
                return "IDENT";
            case Mctak.KIND_WHO:
                return "WHO";
            default:
                return "kind " + kind;
        }
    }

    private static String safeContactName(ContactFrame c) {
        if (c == null)
            return "?";
        try {
            java.lang.reflect.Field f = c.getClass().getField("name");
            Object v = f.get(c);
            if (v != null)
                return String.valueOf(v);
        } catch (Exception ignored) {
            // field name differs across firmware revisions; fall through
        }
        return c.toString();
    }

    private static String describe(BluetoothDevice device, String name) {
        try {
            if (name != null && !name.isEmpty())
                return name;
            String n = device.getName();
            if (n != null && !n.isEmpty())
                return n;
        } catch (SecurityException ignored) {
            // BLUETOOTH_CONNECT not granted; fall through to the address.
        }
        return device.getAddress();
    }

    private void post(Runnable r) {
        templateView.post(r);
    }

    private void setStatus(String s) {
        statusView.setText(s);
    }

    private void append(String line) {
        // Newest first: the pane is short and the interesting line is always the
        // one that just arrived. Appending downward hid send confirmations below
        // the fold once the contact list filled the view.
        logLines.add(0, stamp.format(new Date()) + "  " + line);
        while (logLines.size() > MAX_LOG_LINES)
            logLines.remove(logLines.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (String l : logLines)
            sb.append(l).append('\n');
        logView.setText(sb.toString());
        Log.d(TAG, line);
    }

    /* ------------------------- DropDownReceiver ------------------------- */

    public void disposeImpl() {
        closeSession(null);
        if (scanner != null)
            scanner.stopScan();
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        final String action = intent.getAction();
        if (action == null)
            return;

        if (action.equals(SHOW_PLUGIN)) {
            Log.d(TAG, "showing plugin drop down");
            showDropDown(templateView, HALF_WIDTH, FULL_HEIGHT, FULL_WIDTH,
                    HALF_HEIGHT, false, this);
        }
    }

    @Override
    public void onDropDownSelectionRemoved() {
    }

    @Override
    public void onDropDownVisible(boolean v) {
    }

    @Override
    public void onDropDownSizeChanged(double width, double height) {
    }

    @Override
    public void onDropDownClose() {
    }
}
