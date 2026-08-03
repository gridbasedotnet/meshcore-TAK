// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_SELF_INFO (5), reply to CMD_APP_START (§3, MyMesh.cpp:1029-1070):
 * {@code {code, adv_type, tx_power_dbm, max_tx_power, pub_key[32], lat i32×1e6, lon i32×1e6,
 * multi_acks, advert_loc_policy, telemetry_modes, manual_add_contacts, freq_khz u32,
 * bw_hz u32, sf, cr, node_name…}}.
 *
 * The radio parameters (freq/bw/sf/cr) feed the airtime governor.
 */
public final class SelfInfo {

    /** Fixed frame length before the variable node_name tail. */
    public static final int MIN_LEN = 58;

    public final int advType;
    /**
     * TX power in dBm — signed: the firmware field is {@code int8_t} (NodePrefs.h) and
     * CMD_SET_RADIO_TX_POWER accepts −9..MAX_LORA_TX_POWER (MyMesh.cpp:1401-1407).
     */
    public final int txPowerDbm;
    /** MAX_LORA_TX_POWER — genuinely non-negative, parsed unsigned. */
    public final int maxTxPower;
    /** Our node's 32-byte public key. */
    public final byte[] pubKey;
    public final int latMicroDeg;
    public final int lonMicroDeg;
    public final int multiAcks;
    public final int advertLocPolicy;
    public final int telemetryModes;
    public final int manualAddContacts;
    /** LoRa centre frequency in kHz. */
    public final long freqKhz;
    /** LoRa bandwidth in Hz. */
    public final long bwHz;
    /** LoRa spreading factor. */
    public final int sf;
    /** LoRa coding rate denominator (4/cr). */
    public final int cr;
    public final String nodeName;

    private SelfInfo(int advType, int txPowerDbm, int maxTxPower, byte[] pubKey,
            int latMicroDeg, int lonMicroDeg, int multiAcks, int advertLocPolicy,
            int telemetryModes, int manualAddContacts, long freqKhz, long bwHz,
            int sf, int cr, String nodeName) {
        this.advType = advType;
        this.txPowerDbm = txPowerDbm;
        this.maxTxPower = maxTxPower;
        this.pubKey = pubKey;
        this.latMicroDeg = latMicroDeg;
        this.lonMicroDeg = lonMicroDeg;
        this.multiAcks = multiAcks;
        this.advertLocPolicy = advertLocPolicy;
        this.telemetryModes = telemetryModes;
        this.manualAddContacts = manualAddContacts;
        this.freqKhz = freqKhz;
        this.bwHz = bwHz;
        this.sf = sf;
        this.cr = cr;
        this.nodeName = nodeName;
    }

    public double latDeg() {
        return latMicroDeg / 1e6;
    }

    public double lonDeg() {
        return lonMicroDeg / 1e6;
    }

    public static SelfInfo parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_SELF_INFO, "SELF_INFO");
        CompanionFrames.checkMinLen(f, MIN_LEN, "SELF_INFO");
        return new SelfInfo(
                f[1] & 0xFF,
                f[2],  // signed, like snrRaw: tx_power_dbm is int8_t and may be negative
                f[3] & 0xFF,
                Wire.slice(f, 4, 32),
                Wire.getI32(f, 36),
                Wire.getI32(f, 40),
                f[44] & 0xFF,
                f[45] & 0xFF,
                f[46] & 0xFF,
                f[47] & 0xFF,
                Wire.getU32(f, 48),
                Wire.getU32(f, 52),
                f[56] & 0xFF,
                f[57] & 0xFF,
                Wire.utf8Lenient(f, MIN_LEN, f.length - MIN_LEN));
    }
}
