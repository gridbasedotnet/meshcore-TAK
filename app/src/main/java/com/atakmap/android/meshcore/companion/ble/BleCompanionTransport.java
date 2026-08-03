// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion.ble;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.atakmap.android.meshcore.companion.CompanionTransport;

import java.util.ArrayDeque;
import java.util.UUID;

/**
 * {@link CompanionTransport} over BLE (Nordic UART Service) to a MeshCore companion radio,
 * central role. One GATT write = one command frame; one notification = one response/push frame
 * (protocol-notes.md §1).
 *
 * <h3>MTU vs the firmware's 176-byte frames (the ATT 3-byte overhead finding)</h3>
 *
 * The firmware does NOT account for ATT overhead — on both radios it sizes the link by
 * {@code MAX_FRAME_SIZE} (176), not {@code MAX_FRAME_SIZE + 3}:
 * <ul>
 * <li><b>ESP32</b>: {@code BLEDevice::setMTU(MAX_FRAME_SIZE)}
 *     (esp32/SerialBLEInterface.cpp:29) sets the server's local ATT MTU to 176. The negotiated
 *     MTU is min(client, server), so no matter what we request the ESP32 link lands on
 *     <b>ATT_MTU = 176, usable payload 173</b>. {@code writeFrame} notifies each frame in one
 *     {@code setValue}+{@code notify} with no chunking (esp32:194-195), and the ESP32 Arduino
 *     BLE stack truncates a notification to ATT_MTU-3 — so a 174..176-byte frame from an ESP32
 *     device is <b>truncated on air</b> (firmware limitation; only max-payload
 *     RESP_CODE_CHANNEL_DATA_RECV frames are that large). Client-side we cannot fix this, only
 *     keep our own app payloads small enough that peers' RESP frames stay &le; 173 B.</li>
 * <li><b>nRF52</b>: {@code Bluefruit.configPrphBandwidth(BANDWIDTH_MAX)}
 *     (nrf52/SerialBLEInterface.cpp:134) raises ATT MTU to 247, so a full 176-byte frame fits
 *     in one notification. But its RX side is a raw BLEUart byte stream with no framing: the
 *     firmware treats "bytes available when the RX callback runs" as one frame
 *     (nrf52:360-398), and if coalesced writes exceed 176 B it <b>drains and drops
 *     everything</b> (nrf52:383-391). Frame boundaries therefore only survive if the phone
 *     never lets two writes coalesce.</li>
 * </ul>
 * Consequences implemented here:
 * <ul>
 * <li>We request MTU {@link #REQUEST_MTU} (185 = 176 + 3 ATT + margin). nRF52 grants it (or
 *     caps at 247), ESP32 caps at 176; both are fine because every command we send with flood
 *     routing is &le; 172 B (CMD_SEND_CHANNEL_DATA: 3 + 2 + 167, MyMesh.cpp:1137-1176) and so
 *     fits one ATT Write Request even at MTU 176. We proceed on whatever MTU is granted.</li>
 * <li>Writes are strictly serialized — one in-flight write, next only after
 *     {@code onCharacteristicWrite} — which both matches ESP32's expectation of one frame per
 *     write event (esp32 onWrite, :115-128) and prevents the nRF52 stream-coalescing frame
 *     merge above.</li>
 * <li>Write type is WRITE_TYPE_DEFAULT (with response), never WRITE_TYPE_NO_RESPONSE: the
 *     ESP32 RX characteristic is created with PROPERTY_WRITE only (esp32:49), so
 *     write-without-response is not even permitted there. nRF52 BLEUart accepts both, and the
 *     with-response round trip is what paces our writes for the nRF52 boundary problem.</li>
 * </ul>
 *
 * <h3>Bonding</h3>
 *
 * Both firmwares require encrypted+MITM access to the NUS characteristics with a static PIN
 * (esp32:32-33,46,50; nrf52:168-170,180), so a bond is mandatory before any GATT data op.
 * If the device is already bonded we go straight to GATT; otherwise we {@code createBond()}
 * first and, when a PIN has been configured via {@link #setPin}, answer the
 * {@code ACTION_PAIRING_REQUEST} ordered broadcast programmatically (falling back to the
 * system pairing dialog if the variant is one we cannot answer).
 *
 * <h3>Threading</h3>
 *
 * All GATT callbacks are marshalled onto one {@link HandlerThread} owned by this transport;
 * {@link Listener} callbacks fire there, in order. The Android stack delivers GATT callbacks
 * for one client serially, and {@link Handler#post} preserves arrival order, so listener order
 * matches wire order.
 *
 * <h3>What this layer does NOT do</h3>
 *
 * No traffic-inactivity health check: the companion protocol has no link-level keepalive, so
 * detecting a wedged-but-connected radio is the protocol client's job (it periodically issues a
 * cheap command such as CMD_DEVICE_QUERY and treats silence as failure). This layer only
 * detects GATT-level disconnects, with optional exponential-backoff reconnect
 * ({@link #setAutoReconnect}).
 */
public final class BleCompanionTransport implements CompanionTransport {

    private static final String TAG = "BleCompanionTransport";

    /** Nordic UART Service (esp32/SerialBLEInterface.cpp:7-9; identical UUIDs in Bluefruit's BLEUart). */
    public static final UUID NUS_SERVICE = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");
    /** Phone writes command frames here (esp32:8,49). */
    public static final UUID NUS_RX_CHAR = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");
    /** Device notifies response/push frames here (esp32:9,45). */
    public static final UUID NUS_TX_CHAR = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E");
    /** Client Characteristic Configuration descriptor (ESP32 adds it explicitly, esp32:47). */
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    /** 176-byte frame + 3 ATT overhead + margin; see class comment for what each radio grants. */
    static final int REQUEST_MTU = 185;

    /** Outbound queue bound; sendFrame returns false when full (mirrors firmware's small FRAME_QUEUE_SIZE). */
    static final int WRITE_QUEUE_DEPTH = 32;

    /** Covers connectGatt through CCCD write; bonding (user-paced) is excluded. */
    private static final long CONNECT_TIMEOUT_MS = 30_000L;

    private static final long BACKOFF_MIN_MS = 1_000L;
    private static final long BACKOFF_MAX_MS = 60_000L;

    // States. All transitions happen on the handler thread; reads take `lock`.
    private static final int IDLE = 0;
    private static final int BONDING = 1;      // createBond issued, waiting for BOND_BONDED
    private static final int CONNECTING = 2;   // connectGatt through CCCD write
    private static final int CONNECTED = 3;

    private final Context context;
    private final BluetoothDevice device;
    private final HandlerThread thread;
    private final Handler handler;

    private final Object lock = new Object();
    private int state = IDLE;                          // guarded by lock
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<byte[]>();  // guarded by lock
    private boolean writeInFlight;                     // guarded by lock

    // Handler-thread-only state below.
    private Listener listener;
    private String pin;                                // null = rely on system pairing dialog
    private volatile boolean autoReconnect;
    private long backoffMs = BACKOFF_MIN_MS;
    private boolean userDisconnect;                    // suppresses reconnect for deliberate teardown
    private boolean receiverRegistered;
    private boolean shutdown;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic rxChar;
    private BluetoothGattCharacteristic txChar;
    private boolean cccdRequested;                     // CCCD subscribe already issued this attempt
    private int negotiatedMtu = 23;

    public BleCompanionTransport(Context context, BluetoothDevice device) {
        this.context = context.getApplicationContext();
        this.device = device;
        this.thread = new HandlerThread("MeshCoreBle");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    /** Must be set before {@link #connect()}. */
    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /**
     * Static BLE PIN as decimal digits (device prefs; echoed in DEVICE_INFO, protocol-notes §3).
     * Optional: without it, initial pairing falls back to the system dialog where the user
     * types the PIN. Set before {@link #connect()}; wired to prefs in M3.
     */
    public void setPin(String pin) {
        this.pin = pin;
    }

    /**
     * Enable/disable the reconnect watchdog: on an unexpected drop, retry with exponential
     * backoff 1 s, 2 s, 4 s, ... capped at 60 s, reset on success or explicit
     * {@link #connect()}. Deliberate {@link #disconnect()} never reconnects.
     *
     * <p>Contract while enabled: a failed connect attempt does NOT emit
     * {@code onDisconnected} (the watchdog is still retrying; the terminal outcome is the
     * eventual {@code onConnected}). Only a drop of an established link emits
     * {@code onDisconnected}. Because the watchdog may restore the link before the session
     * layer reacts to that, {@link #connect()} on an already-connected transport re-emits
     * {@code onConnected} — a session layer (CompanionClient) that went DISCONNECTED and
     * later calls connect() is guaranteed to get the callback that starts its handshake.
     * With the watchdog disabled (default), every attempt ends in exactly one
     * {@code onConnected} or {@code onDisconnected}.
     */
    public void setAutoReconnect(boolean enable) {
        this.autoReconnect = enable;
    }

    @Override
    public void connect() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                userDisconnect = false;
                backoffMs = BACKOFF_MIN_MS;
                doConnect();
            }
        });
    }

    @Override
    public void disconnect() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                userDisconnect = true;
                handler.removeCallbacks(reconnectRunnable);
                teardown("disconnect requested", stateIs(CONNECTED));
            }
        });
    }

    /**
     * Final teardown: disconnects, unregisters the pairing receiver and quits the handler
     * thread. The instance is unusable afterwards. Call from onDestroyView/onDestroy so
     * nothing leaks across rotate/destroy.
     */
    public void shutdown() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                userDisconnect = true;
                shutdown = true;
                handler.removeCallbacks(reconnectRunnable);
                teardown("shutdown", stateIs(CONNECTED));
                thread.quitSafely();
            }
        });
    }

    @Override
    public boolean isConnected() {
        synchronized (lock) {
            return state == CONNECTED;
        }
    }

    @Override
    public boolean sendFrame(byte[] frame) {
        if (frame == null || frame.length < 1 || frame.length > MAX_FRAME_SIZE)
            return false;
        synchronized (lock) {
            if (state != CONNECTED)
                return false;
            if (writeQueue.size() >= WRITE_QUEUE_DEPTH)
                return false;
            writeQueue.add(frame.clone());
        }
        handler.post(drainRunnable);
        return true;
    }

    @Override
    public String describe() {
        return "BLE " + device.getAddress();
    }

    // ------------------------------------------------------------------ connect sequence

    private boolean stateIs(int s) {
        synchronized (lock) {
            return state == s;
        }
    }

    private void setState(int s) {
        synchronized (lock) {
            state = s;
        }
    }

    /** Handler thread only. Idempotent while a connect attempt or link is active. */
    private void doConnect() {
        if (shutdown)
            return;
        if (stateIs(CONNECTED)) {
            // Already connected — e.g. the reconnect watchdog restored the link before the
            // session layer called connect() again. Re-acknowledge so a session layer that
            // missed (dropped) the earlier onConnected can start its handshake now; a
            // spurious onConnected is harmless to a session that saw it already.
            if (listener != null)
                listener.onConnected();
            return;
        }
        if (!stateIs(IDLE))
            return; // a BONDING/CONNECTING attempt is already in flight
        if (listener == null) {
            Log.e(TAG, "connect() without setListener(); ignoring");
            return;
        }

        registerReceiver();

        // Bond first when we still need one: the NUS chars require encryption+MITM
        // (esp32:46,50; nrf52:180), so the CCCD write would stall on pairing anyway.
        // Doing it explicitly makes ACTION_PAIRING_REQUEST arrive at a predictable point.
        // createBond() is API 19+, fine at minSdk 21.
        int bond = device.getBondState();
        if (bond == BluetoothDevice.BOND_BONDING) {
            // Pairing already in flight (e.g. the user is mid-PIN-entry from an earlier
            // attempt). Opening a GATT client during SMP commonly fails with status 133
            // and can dismiss the pairing dialog on some stacks — wait for the bond
            // receiver instead (BOND_BONDED -> startGatt, BOND_NONE -> failConnect).
            setState(BONDING);
            Log.i(TAG, "bonding already in progress with " + device.getAddress() + ", waiting");
            return;
        }
        if (bond == BluetoothDevice.BOND_NONE) {
            setState(BONDING);
            Log.i(TAG, "not bonded, creating bond with " + device.getAddress());
            if (!device.createBond()) {
                setState(IDLE);
                failConnect("createBond refused");
            }
            // else: continue in the ACTION_BOND_STATE_CHANGED receiver. No timeout here —
            // pairing is user-paced (system dialog) unless the PIN receiver answers it.
            return;
        }
        startGatt();
    }

    /** Handler thread only. */
    private void startGatt() {
        setState(CONNECTING);
        Log.i(TAG, "connectGatt " + device.getAddress());
        // autoConnect=false: we want a fast direct connect with a deterministic failure;
        // our own watchdog handles retries. TRANSPORT_LE (API 23+) avoids the dual-mode
        // BR/EDR fallback that breaks bonded LE-only peripherals; below 23 the 3-arg
        // overload is the only option.
        if (Build.VERSION.SDK_INT >= 23) {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } else {
            gatt = device.connectGatt(context, false, gattCallback);
        }
        if (gatt == null) {
            failConnect("connectGatt returned null");
            return;
        }
        handler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS);
    }

    private final Runnable connectTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (stateIs(CONNECTING))
                failConnect("connect timeout");
        }
    };

    /** Handler thread only: a connect attempt died before reaching CONNECTED. */
    private void failConnect(String reason) {
        Log.w(TAG, "connect failed: " + reason);
        // The transport contract promises a terminal outcome via listener callbacks. Emit
        // onDisconnected unless the reconnect watchdog is about to retry — then the outcome
        // is still pending (an eventual onConnected). The session layer dedups repeats.
        boolean willRetry = autoReconnect && !userDisconnect && !shutdown;
        teardown(reason, !willRetry);
        if (willRetry)
            maybeScheduleReconnect();
    }

    /** Handler thread only: the established link died. */
    private void linkFailure(String reason) {
        Log.w(TAG, "link failure: " + reason);
        teardown(reason, true);
        maybeScheduleReconnect();
    }

    /**
     * Handler thread only. Closes GATT, clears queues, optionally emits onDisconnected.
     * Safe in any state.
     */
    private void teardown(String reason, boolean emitDisconnected) {
        handler.removeCallbacks(connectTimeoutRunnable);
        BluetoothGatt g = gatt;
        gatt = null;
        rxChar = null;
        txChar = null;
        cccdRequested = false;
        synchronized (lock) {
            state = IDLE;
            writeQueue.clear();
            writeInFlight = false;
        }
        if (g != null) {
            try {
                g.disconnect();
            } catch (Exception ignored) {
            }
            try {
                g.close();  // always close: leaked BluetoothGatt clients exhaust the stack's ~32 slots
            } catch (Exception ignored) {
            }
        }
        // Keep the receiver only if a reconnect attempt may still need it (re-pairing).
        if (userDisconnect || shutdown || !autoReconnect)
            unregisterReceiver();
        if (emitDisconnected && listener != null)
            listener.onDisconnected(reason);
    }

    /** Handler thread only. */
    private void maybeScheduleReconnect() {
        if (!autoReconnect || userDisconnect || shutdown)
            return;
        long delay = backoffMs;
        backoffMs = Math.min(backoffMs * 2, BACKOFF_MAX_MS);
        Log.i(TAG, "reconnecting in " + delay + " ms");
        handler.removeCallbacks(reconnectRunnable);
        handler.postDelayed(reconnectRunnable, delay);
    }

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (autoReconnect && !userDisconnect && !shutdown && stateIs(IDLE))
                doConnect();
        }
    };

    // ------------------------------------------------------------------ GATT callback

    /**
     * All bodies just marshal onto the handler thread. The stack invokes callbacks for one
     * client serially, so post order == event order. (API 26's connectGatt(..., Handler)
     * overload could deliver directly, but a single explicit path covers minSdk 21 too.)
     */
    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(final BluetoothGatt g, final int status, final int newState) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (g != gatt)
                        return;  // stale callback from a closed client
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        Log.i(TAG, "GATT connected, discovering services");
                        if (!g.discoverServices())
                            failConnect("discoverServices refused");
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        if (stateIs(CONNECTED))
                            linkFailure("GATT disconnected, status=" + status);
                        else
                            failConnect("GATT disconnected during connect, status=" + status);
                    }
                }
            });
        }

        @Override
        public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (g != gatt)
                        return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failConnect("service discovery failed, status=" + status);
                        return;
                    }
                    BluetoothGattService nus = g.getService(NUS_SERVICE);
                    if (nus == null) {
                        failConnect("NUS service not found (not a MeshCore companion?)");
                        return;
                    }
                    rxChar = nus.getCharacteristic(NUS_RX_CHAR);
                    txChar = nus.getCharacteristic(NUS_TX_CHAR);
                    if (rxChar == null || txChar == null) {
                        failConnect("NUS characteristics missing");
                        return;
                    }
                    // WRITE_TYPE_DEFAULT always: ESP32's RX char is PROPERTY_WRITE only
                    // (esp32:49), and the with-response pacing protects nRF52 stream
                    // framing (see class comment). Log if no-response would have been
                    // available (it is on nRF52 BLEUart) purely for field diagnostics.
                    rxChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    if ((rxChar.getProperties()
                            & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                        Log.d(TAG, "RX char also supports write-no-response (nRF52 build); using default writes anyway");

                    // requestMtu is API 21+ == minSdk; no guard needed. ESP32 will cap the
                    // grant at 176 (esp32:29) — that is fine, see class comment.
                    if (!g.requestMtu(REQUEST_MTU)) {
                        Log.w(TAG, "requestMtu refused, continuing on default MTU");
                        enableNotifications();
                    }
                    // else continue in onMtuChanged; a stall is caught by the connect timeout.
                }
            });
        }

        @Override
        public void onMtuChanged(final BluetoothGatt g, final int mtu, final int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    // Beyond staleness: the stack delivers onMtuChanged to ALL clients on
                    // the shared ACL when ANY app renegotiates MTU, so this can arrive
                    // before our service discovery set txChar (NPE risk in
                    // enableNotifications) or again after we already issued the CCCD
                    // subscribe (double writeDescriptor aborts a healthy connect).
                    if (g != gatt || !stateIs(CONNECTING) || txChar == null || cccdRequested)
                        return;
                    negotiatedMtu = mtu;
                    Log.i(TAG, "MTU negotiated: " + mtu + " (status=" + status + ")");
                    if (mtu < MAX_FRAME_SIZE + 3)
                        Log.w(TAG, "MTU " + mtu + " < 179: max-size (" + (mtu - 3)
                                + "+ B) frames will not fit one ATT PDU"
                                + (mtu == 176 ? " (expected on ESP32 devices)" : ""));
                    enableNotifications();
                }
            });
        }

        @Override
        public void onDescriptorWrite(final BluetoothGatt g, final BluetoothGattDescriptor descriptor,
                final int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (g != gatt || !stateIs(CONNECTING))
                        return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        // 5 = insufficient authentication, 15 = insufficient encryption:
                        // the encrypted-MITM perms (esp32:46) rejected us — bond is bad/stale.
                        failConnect("CCCD write failed, status=" + status
                                + (status == 5 || status == 15 ? " (pairing/bond problem — re-pair the radio)" : ""));
                        return;
                    }
                    handler.removeCallbacks(connectTimeoutRunnable);
                    backoffMs = BACKOFF_MIN_MS;
                    setState(CONNECTED);
                    Log.i(TAG, "connected, mtu=" + negotiatedMtu);
                    if (listener != null)
                        listener.onConnected();
                }
            });
        }

        @Override
        public void onCharacteristicWrite(final BluetoothGatt g, final BluetoothGattCharacteristic ch,
                final int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (g != gatt)
                        return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        linkFailure("frame write failed, status=" + status);
                        return;
                    }
                    synchronized (lock) {
                        writeInFlight = false;
                    }
                    drainWrites();
                }
            });
        }

        @Override
        public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic ch) {
            // Copy on the binder thread: the stack may reuse the characteristic's buffer
            // before our posted runnable runs.
            byte[] value = ch.getValue();
            final byte[] frame = value == null ? new byte[0] : value.clone();
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (g != gatt || !stateIs(CONNECTED))
                        return;
                    // One notification == one complete frame, no length prefix
                    // (esp32:194-195 notifies each queued frame whole; protocol-notes §1).
                    if (frame.length < 1 || frame.length > MAX_FRAME_SIZE) {
                        Log.w(TAG, "dropping out-of-range notification, len=" + frame.length);
                        return;
                    }
                    if (listener != null)
                        listener.onFrameReceived(frame);
                }
            });
        }
    };

    /** Handler thread only: subscribe to TX notifications (CCCD 0x2902). */
    private void enableNotifications() {
        if (gatt == null || txChar == null || cccdRequested)
            return; // MTU callback raced ahead of service discovery, or a duplicate
        if (!gatt.setCharacteristicNotification(txChar, true)) {
            failConnect("setCharacteristicNotification refused");
            return;
        }
        BluetoothGattDescriptor cccd = txChar.getDescriptor(CCCD);
        if (cccd == null) {
            failConnect("TX CCCD missing");
            return;
        }
        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        cccdRequested = true;
        if (!gatt.writeDescriptor(cccd))
            failConnect("CCCD write refused");
        // else continue in onDescriptorWrite.
    }

    // ------------------------------------------------------------------ writes

    private final Runnable drainRunnable = new Runnable() {
        @Override
        public void run() {
            drainWrites();
        }
    };

    /**
     * Handler thread only. Issues at most one GATT write; the next starts from
     * onCharacteristicWrite. Serialization rationale in the class comment (ESP32 one-frame-
     * per-write-event, esp32:115-128; nRF52 stream coalescing drop, nrf52:383-391).
     */
    private void drainWrites() {
        byte[] frame;
        synchronized (lock) {
            if (state != CONNECTED || writeInFlight)
                return;
            frame = writeQueue.poll();
            if (frame == null)
                return;
            writeInFlight = true;
        }
        rxChar.setValue(frame);
        if (!gatt.writeCharacteristic(rxChar))
            linkFailure("writeCharacteristic refused");
    }

    // ------------------------------------------------------------------ pairing / bonding

    private void registerReceiver() {
        if (receiverRegistered)
            return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
        // ACTION_PAIRING_REQUEST is an ordered broadcast; high priority lets us answer it
        // (and abort it) before the system pairing dialog appears.
        filter.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY);
        // Deliver on our handler thread so all state stays single-threaded.
        context.registerReceiver(pairingReceiver, filter, null, handler);
        receiverRegistered = true;
    }

    private void unregisterReceiver() {
        if (!receiverRegistered)
            return;
        receiverRegistered = false;
        try {
            context.unregisterReceiver(pairingReceiver);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private final BroadcastReceiver pairingReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null || !device.getAddress().equals(d.getAddress()))
                return;
            String action = intent.getAction();
            if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(action)) {
                if (onPairingRequest(intent))
                    abortBroadcast();  // answered programmatically; suppress the system dialog
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                onBondStateChanged(bond);
            }
        }
    };

    /**
     * Handler thread (receiver scheduler). MeshCore uses static-passkey Secure Connections
     * MITM pairing (esp32:32-33; nrf52:168-170): Android surfaces that as
     * PAIRING_VARIANT_PIN (answerable with setPin) on most stacks. Confirmation variants
     * need BLUETOOTH_PRIVILEGED to answer programmatically, so anything we cannot answer is
     * left to the system dialog where the user enters/confirms the radio's PIN.
     *
     * @return true if answered programmatically (caller then aborts the broadcast).
     */
    private boolean onPairingRequest(Intent intent) {
        if (pin == null)
            return false;  // no PIN configured: let the system dialog handle it
        int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
        Log.i(TAG, "pairing request, variant=" + variant);
        if (variant == BluetoothDevice.PAIRING_VARIANT_PIN) {
            if (device.setPin(pin.getBytes()))
                return true;
            Log.w(TAG, "setPin refused, deferring to system dialog");
        } else if (variant == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION) {
            // Numeric comparison. setPairingConfirmation needs BLUETOOTH_PRIVILEGED on
            // API 23+ (SecurityException for normal apps) — try, else system dialog.
            try {
                if (device.setPairingConfirmation(true))
                    return true;
            } catch (SecurityException e) {
                Log.i(TAG, "cannot auto-confirm pairing, deferring to system dialog");
            }
        }
        // Other variants: system dialog.
        return false;
    }

    /** Handler thread (receiver scheduler). */
    private void onBondStateChanged(int bond) {
        Log.i(TAG, "bond state -> " + bond);
        if (!stateIs(BONDING))
            return;  // bond changes outside our explicit createBond are informational
        if (bond == BluetoothDevice.BOND_BONDED) {
            startGatt();
        } else if (bond == BluetoothDevice.BOND_NONE) {
            setState(IDLE);
            failConnect("bonding failed (wrong PIN or user cancelled)");
        }
        // BOND_BONDING: still in progress.
    }
}
