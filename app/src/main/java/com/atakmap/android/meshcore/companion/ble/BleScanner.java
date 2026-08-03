// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion.ble;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Minimal MeshCore radio discovery helper: bonded-device lookup by advertised-name prefix,
 * plus a one-shot BLE scan filtered on the Nordic UART service UUID. UI wiring is M3's job.
 *
 * The firmware advertises the NUS service UUID on both radios (esp32/SerialBLEInterface.cpp:53;
 * nrf52/SerialBLEInterface.cpp:193) with a configurable name of prefix + node name (or MAC)
 * (esp32:23-24; nrf52:137-145; default prefix "MeshCore-" in the companion example's prefs).
 * The nRF52 build puts the device name in the scan response only (nrf52:195), so a scan
 * result's name can be null until the scan response arrives — that is why the scan filters on
 * the service UUID, never on the name.
 */
public final class BleScanner {

    private static final String TAG = "BleScanner";

    /** Default advertised-name prefix (companion example prefs default). */
    public static final String DEFAULT_NAME_PREFIX = "MeshCore-";

    /** How long {@link #startScan} runs before it stops itself. */
    public static final long SCAN_TIMEOUT_MS = 15_000L;

    /** Results of a scan; called on the main thread. */
    public interface Callback {
        /**
         * A previously unseen NUS advertiser. {@code name} may be null (see class comment).
         *
         * <p>{@code device} is the scan result's own {@link BluetoothDevice} — hand this
         * exact object to {@code BleCompanionTransport}: it carries the stack's cached
         * {@code DEVICE_TYPE_LE}, which {@code BluetoothAdapter.getRemoteDevice(address)}
         * for an address the stack has never seen does not. An UNKNOWN-typed device makes
         * {@code createBond()} use TRANSPORT_AUTO and possibly page BR/EDR first, which the
         * LE-only radio (nrf52:191 advertises LE-only) can never answer — so for an address
         * persisted across a Bluetooth restart, run a fresh scan before first-time pairing
         * instead of reconstructing the device from the address.
         */
        void onDeviceFound(BluetoothDevice device, String name, int rssi);

        /** Scan ended: timeout, {@link #stopScan()}, or scan failure. */
        void onScanFinished();
    }

    private final BluetoothAdapter adapter;
    private final String namePrefix;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ScanCallback activeScan;               // main thread only
    private Callback activeCallback;               // main thread only
    private final Set<String> seen = new HashSet<String>();  // main thread only

    public BleScanner(BluetoothAdapter adapter) {
        this(adapter, DEFAULT_NAME_PREFIX);
    }

    /** @param namePrefix advertised-name prefix to match in {@link #bondedDevices()}. */
    public BleScanner(BluetoothAdapter adapter, String namePrefix) {
        this.adapter = adapter;
        this.namePrefix = namePrefix;
    }

    /**
     * Bonded devices whose name starts with the MeshCore prefix — the fast path: a radio
     * paired once (bonding is mandatory, see BleCompanionTransport) reappears here forever,
     * no scan or location permission needed.
     */
    public List<BluetoothDevice> bondedDevices() {
        if (adapter == null || !adapter.isEnabled())
            return Collections.emptyList();
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded == null)
            return Collections.emptyList();
        List<BluetoothDevice> out = new ArrayList<BluetoothDevice>();
        for (BluetoothDevice d : bonded) {
            String name = d.getName();
            if (name != null && name.startsWith(namePrefix))
                out.add(d);
        }
        return out;
    }

    /**
     * Start a 15 s BLE scan filtered on the NUS service UUID
     * ({@link BleCompanionTransport#NUS_SERVICE}). Each address is reported once, on the
     * main thread. Call from the main thread.
     *
     * @return false if Bluetooth is off/unavailable or a scan is already running.
     */
    public boolean startScan(final Callback callback) {
        if (activeScan != null)
            return false;
        if (adapter == null || !adapter.isEnabled())
            return false;
        final BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null)
            return false;

        seen.clear();
        activeCallback = callback;
        activeScan = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (activeScan != this)
                    return;  // late result after stop
                BluetoothDevice d = result.getDevice();
                if (!seen.add(d.getAddress()))
                    return;
                // Prefer the name from the advertisement/scan response over the (possibly
                // stale, possibly cache-missing) adapter name.
                String name = result.getScanRecord() == null
                        ? null : result.getScanRecord().getDeviceName();
                if (name == null)
                    name = d.getName();
                callback.onDeviceFound(d, name, result.getRssi());
            }

            @Override
            public void onScanFailed(int errorCode) {
                if (activeScan != this)
                    return;
                Log.w(TAG, "scan failed, errorCode=" + errorCode);
                stopScan();
            }
        };

        List<ScanFilter> filters = new ArrayList<ScanFilter>();
        filters.add(new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(BleCompanionTransport.NUS_SERVICE))
                .build());
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            scanner.startScan(filters, settings, activeScan);
        } catch (IllegalStateException | SecurityException e) {
            // Adapter raced off between the isEnabled() check and here (or the scan
            // permission is missing). Undo the bookkeeping, or every future startScan()
            // would report "scan already running" forever.
            Log.w(TAG, "startScan failed: " + e);
            activeScan = null;
            activeCallback = null;
            return false;
        }
        mainHandler.postDelayed(timeoutRunnable, SCAN_TIMEOUT_MS);
        return true;
    }

    /** Stop an in-progress scan and fire onScanFinished. Idempotent; call from the main thread. */
    public void stopScan() {
        if (activeScan == null)
            return;
        mainHandler.removeCallbacks(timeoutRunnable);
        ScanCallback sc = activeScan;
        Callback cb = activeCallback;
        activeScan = null;
        activeCallback = null;
        try {
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner != null)
                scanner.stopScan(sc);
        } catch (IllegalStateException e) {
            // Bluetooth turned off mid-scan; nothing to stop.
        }
        if (cb != null)
            cb.onScanFinished();
    }

    private final Runnable timeoutRunnable = new Runnable() {
        @Override
        public void run() {
            stopScan();
        }
    };
}
