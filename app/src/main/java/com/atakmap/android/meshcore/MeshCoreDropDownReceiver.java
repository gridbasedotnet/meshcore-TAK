
package com.atakmap.android.meshcore;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.view.View;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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

    /** Slots the firmware exposes; slot 0 is Public and is never written. */
    private static final int CHANNEL_SLOTS = 4;

    /** MeshCore channel PSKs are 128-bit; the firmware rejects anything else. */
    private static final int CHANNEL_KEY_LEN = 16;

    /**
     * Auto-position intervals offered to the operator. This is shared LoRa airtime, so the
     * shortest option is deliberately 30 s rather than something that looks like GPS.
     */
    private static final int[] AUTO_PLI_CHOICES = { 30, 60, 120, 300, 600, 900 };
    private static final int AUTO_PLI_DEFAULT_SECONDS = 120;

    /**
     * Reconnect backoff. A radio that dropped because it went out of range or lost power
     * will not come back on the first retry, and hammering it drains both batteries --
     * so back off, but cap the wait so a radio that returns is picked up promptly.
     */
    private static final int RECONNECT_FIRST_DELAY_MS = 5000;
    private static final int RECONNECT_MAX_DELAY_MS = 60000;

    private static final String PREF_LAST_RADIO = "meshcore.radio.address";
    private static final String PREF_AUTO_CONNECT = "meshcore.radio.autoconnect";
    private static final String PREF_AUTO_PLI_ON = "meshcore.autopli.enabled";
    private static final String PREF_AUTO_PLI_SECONDS = "meshcore.autopli.seconds";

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
    private final Button tabRadio, tabChannels, tabPosition, tabLog;
    private final View pageRadio, pageChannels, pagePosition, pageLog;
    private final TextView txChannelView;

    private final CheckBox autoPliCheck;
    private final Button autoPliIntervalButton;
    private final TextView autoPliStatusView;
    private final SharedPreferences prefs;
    private boolean autoPliEnabled;
    private int autoPliSeconds = AUTO_PLI_DEFAULT_SECONDS;

    private final LinearLayout channelList;
    private final Button createChanButton;
    private final Button joinChanButton;

    /**
     * Slot we transmit on. Receive works on every slot the radio holds a key for,
     * so this only ever picks the outbound channel.
     */
    private int txChannel = MeshCoreBridge.CHANNEL_PRIVATE;
    private final Map<Integer, String> channelNames = new LinkedHashMap<>();
    private final Set<Integer> configuredSlots = new HashSet<>();

    /** Radio we are attached to, kept so a dropped link can be re-established. */
    private BluetoothDevice lastDevice;
    private String lastDeviceName;
    /** Set when the operator pressed Disconnect: their intent outranks any retry. */
    private boolean userDisconnected;
    private int reconnectAttempt;
    private Runnable pendingReconnect;

    /**
     * Turning the Android adapter off does NOT reliably deliver STATE_DISCONNECTED to a
     * registered GATT callback -- the stack tears down and the callback never arrives, so
     * the session looks alive forever and no retry is ever scheduled. Watching the adapter
     * directly is the only way to notice. (Walking out of range is different: that fires a
     * GATT disconnect via supervision timeout and needs no help.)
     */
    private BroadcastReceiver adapterWatcher;
    private BroadcastReceiver chatSendWatcher;

    /** Which page is showing; drives the [brackets] on the tab row. */
    private int currentPage;

    /**
     * Readiness was only recomputed on discrete events (session up, channel picked), so a
     * GPS fix arriving left the Position tab showing red with a perfectly good fix behind
     * it. Position has no event we can hook cheaply, so tick instead -- repainting four
     * labels every few seconds costs nothing and keeps the dots honest.
     */
    private static final long READINESS_TICK_MS = 5000L;
    private final Runnable readinessTick = new Runnable() {
        @Override
        public void run() {
            refreshTabs();
            templateView.postDelayed(this, READINESS_TICK_MS);
        }
    };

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
        tabRadio = templateView.findViewById(R.id.tabradio);
        tabChannels = templateView.findViewById(R.id.tabchannels);
        tabPosition = templateView.findViewById(R.id.tabposition);
        tabLog = templateView.findViewById(R.id.tablog);
        pageRadio = templateView.findViewById(R.id.pageradio);
        pageChannels = templateView.findViewById(R.id.pagechannels);
        pagePosition = templateView.findViewById(R.id.pageposition);
        pageLog = templateView.findViewById(R.id.pagelog);
        txChannelView = templateView.findViewById(R.id.txchannel);
        wireTabs();

        autoPliCheck = templateView.findViewById(R.id.autopli);
        autoPliIntervalButton = templateView.findViewById(R.id.autoplievery);
        autoPliStatusView = templateView.findViewById(R.id.autoplistatus);
        channelList = templateView.findViewById(R.id.channels);
        createChanButton = templateView.findViewById(R.id.createchan);
        joinChanButton = templateView.findViewById(R.id.joinchan);

        // ATAK's own preferences, so the operator's choice survives a restart. Without
        // persistence "configurable" means "re-configure it every launch".
        prefs = PreferenceManager.getDefaultSharedPreferences(atakContext);
        autoPliEnabled = prefs.getBoolean(PREF_AUTO_PLI_ON, false);
        autoPliSeconds = prefs.getInt(PREF_AUTO_PLI_SECONDS, AUTO_PLI_DEFAULT_SECONDS);
        autoPliCheck.setChecked(autoPliEnabled);
        autoPliIntervalButton.setAllCaps(false);
        updateAutoPliLabels();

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
                userDisconnected = true;
                cancelReconnect();
                prefs.edit().putBoolean(PREF_AUTO_CONNECT, false).apply();
                closeSession("user disconnected");
            }
        });

        sendPliButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bridge == null)
                    append("not connected");
                else
                    bridge.sendSelfPosition(false);
            }
        });

        autoPliCheck.setOnCheckedChangeListener(
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        autoPliEnabled = checked;
                        prefs.edit().putBoolean(PREF_AUTO_PLI_ON, checked).apply();
                        applyAutoPli();
                    }
                });

        autoPliIntervalButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                promptAutoPliInterval();
            }
        });

        createChanButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                promptCreateChannel();
            }
        });

        joinChanButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                promptJoinChannel();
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
            autoConnectSavedRadio();
        }

        watchAdapterState();
        watchOutboundChatToMesh();
        templateView.postDelayed(readinessTick, READINESS_TICK_MS);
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
        cancelReconnect();
        userDisconnected = false;
        lastDevice = device;
        lastDeviceName = name;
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
        createChanButton.setEnabled(false);
        joinChanButton.setEnabled(false);
        channelList.removeAllViews();
        channelNames.clear();
        configuredSlots.clear();
        if (autoPliEnabled)
            setAutoPliStatus("auto position paused — no radio connected");
        refreshTabs();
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
                reconnectAttempt = 0;
                cancelReconnect();
                if (lastDevice != null) {
                    prefs.edit()
                            .putString(PREF_LAST_RADIO, lastDevice.getAddress())
                            .putBoolean(PREF_AUTO_CONNECT, true)
                            .apply();
                }
                disconnectButton.setEnabled(true);
                sendPliButton.setEnabled(true);
                refreshTabs();
                createChanButton.setEnabled(true);
                joinChanButton.setEnabled(true);
                scanButton.setEnabled(true);
                if (bridge != null && self != null)
                    bridge.onReady(self);
                if (bridge != null) {
                    bridge.setAutoPliStatus(new MeshCoreBridge.AutoPliStatus() {
                        @Override
                        public void onAutoPliSent(final long whenMillis) {
                            post(new Runnable() {
                                @Override
                                public void run() {
                                    setAutoPliStatus("auto position sent "
                                            + stamp.format(new Date(whenMillis)));
                                }
                            });
                        }
                    });
                }
                applyAutoPli();
                if (client != null) {
                    // Read every slot so the operator can see which is Public and
                    // which holds a private key before transmitting.
                    for (int i = 0; i < CHANNEL_SLOTS; i++)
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
                if (bridge != null)
                    bridge.onContactAdvert(contact);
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
                String name = (channel.name != null && !channel.name.isEmpty())
                        ? channel.name
                        : (configured ? "(unnamed)" : "(empty)");
                channelNames.put(channel.channelIdx, name);
                if (configured)
                    configuredSlots.add(channel.channelIdx);
                else
                    configuredSlots.remove(channel.channelIdx);

                addChannelRow(channel.channelIdx, name, configured,
                        configured ? keyFingerprint(channel.secret) : null);
                refreshTabs();
                append("channel " + channel.channelIdx + ": " + name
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
                refreshTabs();
                scheduleReconnect();
                disconnectButton.setEnabled(false);
                sendPliButton.setEnabled(false);
                createChanButton.setEnabled(false);
                joinChanButton.setEnabled(false);
            }
        });
    }

    /* ------------------------------- tabs ------------------------------- */

    /**
     * Readiness colours. Green means "this page is done and the next thing will work";
     * red means something here still needs the operator. Deliberately only two states --
     * an amber tier invites arguing about what it means mid-task.
     */
    private static final int READY_GREEN = 0xFF3ED66B;
    private static final int NOT_READY_RED = 0xFFE5484D;

    private void wireTabs() {
        tabRadio.setAllCaps(false);
        tabChannels.setAllCaps(false);
        tabPosition.setAllCaps(false);
        tabLog.setAllCaps(false);

        tabRadio.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { showPage(0); }
        });
        tabChannels.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { showPage(1); }
        });
        tabPosition.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { showPage(2); }
        });
        tabLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { showPage(3); }
        });

        showPage(0);
    }

    private void showPage(int which) {
        currentPage = which;
        pageRadio.setVisibility(which == 0 ? View.VISIBLE : View.GONE);
        pageChannels.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        pagePosition.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        pageLog.setVisibility(which == 3 ? View.VISIBLE : View.GONE);
        refreshTabs();
    }

    /**
     * Repaint the tab labels. Called after anything that could change readiness, so the
     * operator can answer "what still needs doing" from the tab row alone.
     */
    private void refreshTabs() {
        boolean radioReady = client != null && client.isReady();

        // A channel is "ready" only if we are transmitting on a real, configured, private
        // slot. Slot 0 is Public and slot contents can be empty, and either would silently
        // send nowhere useful.
        boolean channelReady = radioReady
                && txChannel != MeshCoreBridge.CHANNEL_PUBLIC
                && configuredSlots.contains(txChannel);

        // Position is ready when a send would actually carry a fix.
        boolean positionReady = radioReady && haveSelfFix();

        paintTab(tabRadio, "Radio", radioReady, currentPage == 0);
        paintTab(tabChannels, "Channel", channelReady, currentPage == 1);
        paintTab(tabPosition, "Position", positionReady, currentPage == 2);
        tabLog.setText(currentPage == 3 ? "[ Log ]" : "Log");

        if (txChannelView != null) {
            StringBuilder sb = new StringBuilder();
            if (radioReady) {
                String n = channelNames.get(txChannel);
                sb.append("transmitting on slot ").append(txChannel);
                if (n != null)
                    sb.append(" (").append(n).append(")");
            }
            // Show the position that would actually go out. ATAK keeps the last known or
            // manually-entered point when GPS drops, so "valid" is not the same as
            // "current" -- without seeing the numbers the operator cannot tell a live fix
            // from one they typed in an hour ago, and a stale position is worse than none.
            try {
                com.atakmap.android.maps.Marker self = getMapView().getSelfMarker();
                if (self != null && MeshCoreBridge.isUsableFix(self.getPoint())) {
                    if (sb.length() > 0)
                        sb.append('\n');
                    sb.append(String.format(Locale.US, "would send %.5f, %.5f",
                            self.getPoint().getLatitude(), self.getPoint().getLongitude()));
                } else {
                    if (sb.length() > 0)
                        sb.append('\n');
                    sb.append("no position — nothing to send");
                }
            } catch (Exception ignored) {
                // cosmetic only
            }
            txChannelView.setText(sb.toString());
        }
    }

    /** Label with a leading dot coloured by readiness; brackets mark the open tab. */
    private void paintTab(Button tab, String label, boolean ready, boolean selected) {
        String text = "\u25cf " + (selected ? "[" + label + "]" : label);
        android.text.SpannableString sp = new android.text.SpannableString(text);
        sp.setSpan(new android.text.style.ForegroundColorSpan(
                        ready ? READY_GREEN : NOT_READY_RED),
                0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tab.setText(sp);
    }

    private boolean haveSelfFix() {
        try {
            com.atakmap.android.maps.Marker self = getMapView().getSelfMarker();
            return self != null && MeshCoreBridge.isUsableFix(self.getPoint());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Handle ATAK asking us to deliver a message to a mesh contact.
     *
     * <p>Registering the contact made mesh peers addressable; this is what happens when
     * the operator actually addresses one. ATAK fires the intent named by the peer's
     * PluginConnector and expects the plugin to carry the message.
     *
     * <p>The extras ATAK supplies are not documented in the SDK javadoc, so every key is
     * logged on the first send rather than guessed at. A message that cannot be parsed is
     * reported loudly — silently dropping an operator's direct message is the worst
     * possible failure here.
     */
    private void watchOutboundChatToMesh() {
        chatSendWatcher = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null)
                    return;
                android.os.Bundle b = i.getExtras();
                StringBuilder keys = new StringBuilder();
                String message = null, target = null;
                if (b != null) {
                    for (String k : b.keySet()) {
                        Object v = b.get(k);
                        if (keys.length() > 0)
                            keys.append(", ");
                        keys.append(k).append('=').append(v);
                        String lk = k.toLowerCase(Locale.US);
                        if (message == null && (lk.contains("message") || lk.equals("text")))
                            message = String.valueOf(v);
                        if (target == null && (lk.contains("uid") || lk.contains("contact")))
                            target = String.valueOf(v);
                    }
                }
                Log.d(TAG, "SEND_CHAT extras: " + keys);

                if (message == null || message.trim().isEmpty()) {
                    append("ATAK asked to send to a mesh contact but no message was found");
                    append("  extras: " + keys);
                    return;
                }
                if (bridge == null) {
                    append("cannot send \"" + message + "\" — no radio connected");
                    return;
                }
                // Addressed to one peer, so scope 1 — which is also the only scope that
                // gets a delivered receipt back.
                Integer dest = senderFromUid(target);
                long ts = System.currentTimeMillis() / 1000L;
                int msgId = (int) ts;
                boolean ok = bridge.sendChat(dest != null
                        ? com.atakmap.android.meshcore.mctak.GeoChat.direct(ts, msgId, dest, message)
                        : com.atakmap.android.meshcore.mctak.GeoChat.broadcast(ts, msgId, message));
                append((ok ? "mesh tx" : "mesh tx FAILED")
                        + (dest != null ? " direct" : " broadcast") + ": " + message);
            }
        };
        try {
            com.atakmap.android.ipc.AtakBroadcast.DocumentedIntentFilter f =
                    new com.atakmap.android.ipc.AtakBroadcast.DocumentedIntentFilter();
            f.addAction(MeshContacts.SEND_CHAT);
            com.atakmap.android.ipc.AtakBroadcast.getInstance()
                    .registerReceiver(chatSendWatcher, f);
        } catch (Exception e) {
            Log.w(TAG, "could not listen for outbound mesh chat", e);
            chatSendWatcher = null;
        }
    }

    /** Recover the mesh sender id from a uid we minted ("meshcore-XXXXXXXX"). */
    private static Integer senderFromUid(String uid) {
        if (uid == null)
            return null;
        int i = uid.lastIndexOf('-');
        if (i < 0 || i + 1 >= uid.length())
            return null;
        try {
            return (int) Long.parseLong(uid.substring(i + 1), 16);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /* ---------------------------- reconnect ---------------------------- */
    /** Notice the adapter being switched off, which GATT will not tell us about. */
    private void watchAdapterState() {
        adapterWatcher = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction()))
                    return;
                int state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_TURNING_OFF
                        || state == BluetoothAdapter.STATE_OFF) {
                    if (client != null) {
                        append("Bluetooth turned off — link is down");
                        closeSession("Bluetooth off");
                        scheduleReconnect();
                    }
                } else if (state == BluetoothAdapter.STATE_ON) {
                    // Come back promptly rather than sitting out the remaining backoff.
                    if (!userDisconnected && lastDevice != null && client == null) {
                        append("Bluetooth back on — reconnecting");
                        cancelReconnect();
                        reconnectAttempt = 0;
                        scheduleReconnect();
                    }
                }
            }
        };
        try {
            atakContext.registerReceiver(adapterWatcher,
                    new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        } catch (Exception e) {
            Log.w(TAG, "could not watch adapter state", e);
            adapterWatcher = null;
        }
    }



    /*
     * A BLE link drops for ordinary reasons -- the operator walks out of range, the radio
     * browns out, Android reclaims the connection. Before this, a drop was silent and
     * permanent: the pane said "Disconnected" and sat there until somebody noticed and
     * reconnected by hand. In the field that means position reports and chat quietly stop.
     */

    /** Schedule another attempt at the radio we were last attached to. */
    private void scheduleReconnect() {
        if (userDisconnected || lastDevice == null)
            return;
        // One drop reaches us twice: the adapter watcher sees it, and tearing the session
        // down then raises onDisconnected as well. Without this guard each drop bumps the
        // backoff twice, so a blip that should retry in 5 s waits 20 s instead.
        if (pendingReconnect != null)
            return;

        reconnectAttempt++;
        // Exponential, capped: a radio that is off will not answer sooner for being asked
        // more often, but one that comes back should be picked up without a long wait.
        int delay = RECONNECT_FIRST_DELAY_MS << Math.min(reconnectAttempt - 1, 4);
        if (delay > RECONNECT_MAX_DELAY_MS)
            delay = RECONNECT_MAX_DELAY_MS;

        final BluetoothDevice device = lastDevice;
        final String name = lastDeviceName;
        pendingReconnect = new Runnable() {
            @Override
            public void run() {
                pendingReconnect = null;
                if (userDisconnected)
                    return;
                if (adapter == null || !adapter.isEnabled()) {
                    setStatus("Bluetooth is off — reconnect paused");
                    scheduleReconnect();
                    return;
                }
                append("reconnecting to " + describe(device, name)
                        + " (attempt " + reconnectAttempt + ")");
                connectToKeepingAttempts(device, name);
            }
        };

        setStatus("Reconnecting in " + (delay / 1000) + "s…");
        append("link lost — retrying in " + (delay / 1000) + "s");
        templateView.postDelayed(pendingReconnect, delay);
    }

    private void cancelReconnect() {
        if (pendingReconnect != null) {
            templateView.removeCallbacks(pendingReconnect);
            pendingReconnect = null;
        }
    }

    /**
     * Reconnect without resetting the attempt counter -- {@link #connectTo} zeroes it
     * because a hand-picked radio is a fresh intent, but a retry is a continuation.
     */
    private void connectToKeepingAttempts(BluetoothDevice device, String name) {
        int keep = reconnectAttempt;
        connectTo(device, name);
        reconnectAttempt = keep;
    }

    /**
     * Re-attach to the radio from last time when the pane comes up, so ATAK restarting
     * does not mean re-running the whole scan/connect/pick-a-channel dance.
     */
    private void autoConnectSavedRadio() {
        if (adapter == null || !adapter.isEnabled())
            return;
        if (!prefs.getBoolean(PREF_AUTO_CONNECT, false))
            return;
        String addr = prefs.getString(PREF_LAST_RADIO, null);
        if (addr == null)
            return;
        try {
            BluetoothDevice d = adapter.getRemoteDevice(addr);
            if (d == null)
                return;
            append("reconnecting to the last radio (" + addr + ")");
            connectTo(d, d.getName());
        } catch (Exception e) {
            Log.w(TAG, "could not auto-connect to " + addr, e);
        }
    }

    /* ---------------------------- auto position ---------------------------- */

    /**
     * Push the operator's saved choice into the bridge. Called both when the setting
     * changes and whenever a new session comes up, because the bridge is created fresh
     * per connection and would otherwise start with beaconing off.
     */
    private void applyAutoPli() {
        updateAutoPliLabels();
        if (bridge != null)
            bridge.setAutoPli(autoPliEnabled, autoPliSeconds);
        else if (autoPliEnabled)
            setAutoPliStatus("auto position will start when a radio is connected");
    }

    private void updateAutoPliLabels() {
        autoPliIntervalButton.setText("every "
                + MeshCoreBridge.describeInterval(autoPliSeconds));
        if (!autoPliEnabled)
            setAutoPliStatus("");
    }

    private void setAutoPliStatus(String text) {
        if (autoPliStatusView != null)
            autoPliStatusView.setText(text);
    }

    private void promptAutoPliInterval() {
        // NOTE: setMessage() and setItems() both own the AlertDialog content area and the
        // message silently wins -- the list simply never renders. Since the airtime caution
        // is the whole point of making the operator choose, build the list as a custom view.
        Context ctx = getMapView().getContext();

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * ctx.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);

        TextView caution = new TextView(ctx);
        caution.setText("This is shared LoRa airtime. A rate that is fine for two people is "
                + "antisocial on a busy channel — pick the slowest one that still tells your "
                + "team what they need.");
        caution.setPadding(0, 0, 0, pad);
        box.addView(caution);

        // The pane runs on a short landscape screen: without a scroller only the first
        // two intervals are reachable and the rest are silently cut off.
        android.widget.ScrollView scroller = new android.widget.ScrollView(ctx);
        scroller.addView(box);

        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(ctx)
                .setTitle("Send my position…")
                .setView(scroller)
                .setNegativeButton("Cancel", null)
                .create();

        for (int i = 0; i < AUTO_PLI_CHOICES.length; i++) {
            final int seconds = AUTO_PLI_CHOICES[i];
            Button b = new Button(ctx);
            b.setAllCaps(false);
            b.setText((seconds == autoPliSeconds ? "\u25cf  " : "\u25cb  ")
                    + "every " + MeshCoreBridge.describeInterval(seconds));
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    autoPliSeconds = seconds;
                    prefs.edit().putInt(PREF_AUTO_PLI_SECONDS, seconds).apply();
                    applyAutoPli();
                    dialog.dismiss();
                }
            });
            box.addView(b);
        }

        dialog.show();
    }

    /* ------------------------------ channels ------------------------------ */

    /*
     * A channel's identity is its KEY, not its slot number. The firmware decrypts
     * an inbound packet and then looks up whichever local slot holds that key
     * (findChannelIdx), so two operators never have to agree on a slot index --
     * only on the 128-bit key. That is why "Join by key" takes a key and puts it
     * wherever there is room.
     */

    /** One tappable row per slot; tapping selects the slot we transmit on. */
    private void addChannelRow(final int idx, final String name,
            final boolean configured, final String fp) {
        for (int i = 0; i < channelList.getChildCount(); i++) {
            if (Integer.valueOf(idx).equals(channelList.getChildAt(i).getTag())) {
                channelList.removeViewAt(i);
                break;
            }
        }

        Button row = new Button(channelList.getContext());
        row.setAllCaps(false);
        row.setTag(Integer.valueOf(idx));
        row.setText(channelRowText(idx, name, fp));
        row.setEnabled(configured);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectTxChannel(idx, name);
            }
        });

        // Keep the list in slot order regardless of reply arrival order.
        int at = channelList.getChildCount();
        for (int i = 0; i < channelList.getChildCount(); i++) {
            Object t = channelList.getChildAt(i).getTag();
            if (t instanceof Integer && (Integer) t > idx) {
                at = i;
                break;
            }
        }
        channelList.addView(row, at);
    }

    private void selectTxChannel(int idx, String name) {
        if (idx == MeshCoreBridge.CHANNEL_PUBLIC) {
            // Slot 0 is the shared regional mesh. Broadcasting position and chat
            // there would put our traffic in front of every MeshCore node in range.
            append("slot 0 is Public — refusing to transmit MCTAK there");
            return;
        }
        txChannel = idx;
        if (bridge != null)
            bridge.setChannel(idx);
        append("transmitting on slot " + idx + " (" + name + ")");
        setStatus("TX on " + describeTxChannel());
        refreshChannelMarkers();
        refreshTabs();
    }

    private String describeTxChannel() {
        String n = channelNames.get(txChannel);
        return "slot " + txChannel + (n != null ? " (" + n + ")" : "");
    }

    private String channelRowText(int idx, String name, String fp) {
        StringBuilder sb = new StringBuilder();
        sb.append(idx == txChannel ? "●  " : "○  ");
        sb.append(idx).append(": ").append(name);
        if (idx == MeshCoreBridge.CHANNEL_PUBLIC)
            sb.append("   (public — not used)");
        else if (fp != null)
            sb.append("   fp ").append(fp);
        return sb.toString();
    }

    /** Repaint just the selection dot, so the fingerprints stay put. */
    private void refreshChannelMarkers() {
        for (int i = 0; i < channelList.getChildCount(); i++) {
            View v = channelList.getChildAt(i);
            if (!(v instanceof Button) || !(v.getTag() instanceof Integer))
                continue;
            int idx = (Integer) v.getTag();
            String text = ((Button) v).getText().toString();
            ((Button) v).setText((idx == txChannel ? "●" : "○")
                    + text.substring(1));
        }
    }

    /** Mint a fresh 128-bit key and write it to a slot. */
    private void promptCreateChannel() {
        final android.widget.EditText nameIn = newInput("channel name");
        new android.app.AlertDialog.Builder(getMapView().getContext())
                .setTitle("New encrypted channel")
                .setMessage("A random 128-bit key is generated and written to the "
                        + "radio. Give that key to the other operator so they can "
                        + "Join by key — their slot number does not have to match "
                        + "yours.")
                .setView(nameIn)
                .setPositiveButton("Create",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(
                                    android.content.DialogInterface d, int w) {
                                byte[] key = new byte[CHANNEL_KEY_LEN];
                                new java.security.SecureRandom().nextBytes(key);
                                chooseSlotAndWrite(nameIn.getText().toString(), key);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Adopt someone else's channel by pasting its key. */
    private void promptJoinChannel() {
        final android.widget.EditText nameIn = newInput("channel name");
        final android.widget.EditText keyIn = newInput("key: 32 hex characters");

        LinearLayout box = new LinearLayout(getMapView().getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(nameIn);
        box.addView(keyIn);

        new android.app.AlertDialog.Builder(getMapView().getContext())
                .setTitle("Join channel by key")
                .setMessage("Paste the 128-bit key from the operator who created "
                        + "the channel. Compare fingerprints afterwards: both "
                        + "radios must show the same fp for traffic to pass.")
                .setView(box)
                .setPositiveButton("Join",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(
                                    android.content.DialogInterface d, int w) {
                                byte[] key = parseHexKey(keyIn.getText().toString());
                                if (key == null) {
                                    append("key must be "
                                            + (CHANNEL_KEY_LEN * 2)
                                            + " hex characters ("
                                            + CHANNEL_KEY_LEN + " bytes)");
                                    return;
                                }
                                chooseSlotAndWrite(nameIn.getText().toString(), key);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Write into the first empty slot, or -- if all are taken -- make the operator
     * pick which existing key to destroy. Slot 0 is never a candidate.
     */
    private void chooseSlotAndWrite(final String name, final byte[] key) {
        if (client == null) {
            append("not connected");
            return;
        }
        for (int i = 1; i < CHANNEL_SLOTS; i++) {
            if (!configuredSlots.contains(i)) {
                writeChannel(i, name, key);
                return;
            }
        }

        final int[] slots = new int[CHANNEL_SLOTS - 1];
        final String[] labels = new String[CHANNEL_SLOTS - 1];
        for (int i = 1; i < CHANNEL_SLOTS; i++) {
            slots[i - 1] = i;
            labels[i - 1] = i + ": " + channelNames.get(i);
        }
        new android.app.AlertDialog.Builder(getMapView().getContext())
                .setTitle("All slots in use — overwrite which?")
                .setItems(labels,
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(
                                    android.content.DialogInterface d, int which) {
                                confirmOverwrite(slots[which], name, key);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmOverwrite(final int slot, final String name,
            final byte[] key) {
        new android.app.AlertDialog.Builder(getMapView().getContext())
                .setTitle("Overwrite slot " + slot + "?")
                .setMessage("\"" + channelNames.get(slot) + "\" will be replaced. "
                        + "Its key is not stored anywhere else — if you have not "
                        + "written it down, that channel is gone.")
                .setPositiveButton("Overwrite",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(
                                    android.content.DialogInterface d, int w) {
                                writeChannel(slot, name, key);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void writeChannel(int slot, String name, byte[] key) {
        if (client == null) {
            append("not connected");
            return;
        }
        String label = (name == null || name.trim().isEmpty())
                ? "ch" + slot : name.trim();
        if (!client.setChannel(slot, label, key)) {
            append("radio rejected the channel write");
            return;
        }
        // The key has to leave the device to be useful, so it is shown once here
        // deliberately -- there is no other way to hand it to the second operator.
        append("slot " + slot + " = \"" + label + "\"");
        append("key " + Wire.toHex(key) + "  — give this to the other operator");
        // Read it back so the row and fingerprint reflect the radio, not our hope.
        client.requestChannel(slot);
        selectTxChannel(slot, label);
    }

    private android.widget.EditText newInput(String hint) {
        android.widget.EditText e =
                new android.widget.EditText(getMapView().getContext());
        e.setHint(hint);
        e.setSingleLine(true);
        return e;
    }

    private static byte[] parseHexKey(String s) {
        if (s == null)
            return null;
        String h = s.replaceAll("[^0-9a-fA-F]", "");
        if (h.length() != CHANNEL_KEY_LEN * 2)
            return null;
        byte[] b = new byte[CHANNEL_KEY_LEN];
        for (int i = 0; i < CHANNEL_KEY_LEN; i++)
            b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return b;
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
        userDisconnected = true;
        cancelReconnect();
        templateView.removeCallbacks(readinessTick);
        if (chatSendWatcher != null) {
            try {
                com.atakmap.android.ipc.AtakBroadcast.getInstance()
                        .unregisterReceiver(chatSendWatcher);
            } catch (Exception ignored) {
                // already gone
            }
            chatSendWatcher = null;
        }
        if (adapterWatcher != null) {
            try {
                atakContext.unregisterReceiver(adapterWatcher);
            } catch (Exception ignored) {
                // already gone; nothing to undo
            }
            adapterWatcher = null;
        }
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
