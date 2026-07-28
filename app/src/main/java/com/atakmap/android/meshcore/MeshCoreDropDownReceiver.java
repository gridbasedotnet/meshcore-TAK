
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
import com.atakmap.android.meshcore.companion.CompanionTransport;
import com.atakmap.android.meshcore.companion.ble.BleCompanionTransport;
import com.atakmap.android.meshcore.companion.ble.BleScanner;
import com.atakmap.android.meshcore.plugin.R;
import com.atakmap.coremap.log.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Plugin UI: find MeshCore radios over BLE, connect to one, and watch traffic.
 *
 * <p>Deliberately thin — it drives {@link BleScanner} and {@link BleCompanionTransport}
 * and reports what they do. Protocol decode and the transfer engine live below this
 * layer; this pane exists so the radio link can be established and observed.
 */
public class MeshCoreDropDownReceiver extends DropDownReceiver implements
        OnStateListener, CompanionTransport.Listener {

    public static final String TAG = MeshCoreDropDownReceiver.class
            .getSimpleName();

    public static final String SHOW_PLUGIN = "com.atakmap.android.meshcore.SHOW_PLUGIN";

    /** Keep the on-screen log bounded; this pane is a status view, not a capture tool. */
    private static final int MAX_LOG_LINES = 40;

    private final View templateView;
    private final Context pluginContext;
    /** Host app context: the plugin context cannot register receivers or reach system services. */
    private final Context atakContext;

    private final TextView statusView;
    private final TextView logView;
    private final LinearLayout deviceList;
    private final Button scanButton;
    private final Button disconnectButton;

    private final BluetoothAdapter adapter;
    private BleScanner scanner;
    private BleCompanionTransport transport;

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

        // ATAK's context, not the plugin context: the plugin context has no system services.
        BluetoothManager bm = (BluetoothManager) mapView.getContext()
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
                closeTransport("user disconnected");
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
                        if (transport == null || !transport.isConnected())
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

    /* ----------------------------- connection ----------------------------- */

    private void connectTo(BluetoothDevice device, String name) {
        if (scanner != null)
            scanner.stopScan();
        closeTransport(null);

        setStatus("Connecting to " + describe(device, name) + "…");
        append("connecting to " + describe(device, name));

        transport = new BleCompanionTransport(atakContext, device);
        transport.setListener(this);
        transport.connect();
    }

    private void closeTransport(String reason) {
        if (transport != null) {
            try {
                transport.disconnect();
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
    }

    /* ------------------ CompanionTransport.Listener ------------------ */

    @Override
    public void onConnected() {
        post(new Runnable() {
            @Override
            public void run() {
                setStatus("Connected"
                        + (transport != null ? " — " + transport.describe() : ""));
                append("connected");
                disconnectButton.setEnabled(true);
                scanButton.setEnabled(true);
            }
        });
    }

    @Override
    public void onFrameReceived(final byte[] frame) {
        post(new Runnable() {
            @Override
            public void run() {
                append("rx " + frame.length + "B  " + hexPreview(frame));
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
            }
        });
    }

    /* -------------------------------- util -------------------------------- */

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

    private static String hexPreview(byte[] b) {
        int n = Math.min(b.length, 12);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++)
            sb.append(String.format(Locale.US, "%02X ", b[i]));
        if (b.length > n)
            sb.append("…");
        return sb.toString().trim();
    }

    private void post(Runnable r) {
        templateView.post(r);
    }

    private void setStatus(String s) {
        statusView.setText(s);
    }

    private void append(String line) {
        logLines.add(stamp.format(new Date()) + "  " + line);
        while (logLines.size() > MAX_LOG_LINES)
            logLines.remove(0);
        StringBuilder sb = new StringBuilder();
        for (String l : logLines)
            sb.append(l).append('\n');
        logView.setText(sb.toString());
        Log.d(TAG, line);
    }

    /* ------------------------- DropDownReceiver ------------------------- */

    public void disposeImpl() {
        closeTransport(null);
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
