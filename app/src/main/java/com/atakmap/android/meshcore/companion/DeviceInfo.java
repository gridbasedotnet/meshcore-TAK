// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

import com.atakmap.android.meshcore.mctak.Wire;

/**
 * RESP_CODE_DEVICE_INFO (13), reply to CMD_DEVICE_QUERY (§3, MyMesh.cpp:1009-1028):
 * {@code {code, fw_ver_code, max_contacts/2, max_channels, ble_pin u32, build_date[12],
 * manufacturer[40], fw_version[20], client_repeat, path_hash_mode}}.
 *
 * Parsed leniently beyond {@code fw_ver_code}: older firmware sends shorter frames
 * (client_repeat is v9+, path_hash_mode v10+), and the version gate must still be able to
 * read {@code fwVerCode} from any device so it can report incompatibility. Absent trailing
 * fields read as 0 / "".
 */
public final class DeviceInfo {

    public final int fwVerCode;
    /** Wire carries max_contacts/2; this is the doubled-back value. */
    public final int maxContacts;
    public final int maxChannels;
    public final long blePin;
    public final String buildDate;
    public final String manufacturer;
    public final String fwVersion;
    public final int clientRepeat;   // v9+, 0 if absent
    public final int pathHashMode;   // v10+, 0 if absent

    private DeviceInfo(int fwVerCode, int maxContacts, int maxChannels, long blePin,
            String buildDate, String manufacturer, String fwVersion,
            int clientRepeat, int pathHashMode) {
        this.fwVerCode = fwVerCode;
        this.maxContacts = maxContacts;
        this.maxChannels = maxChannels;
        this.blePin = blePin;
        this.buildDate = buildDate;
        this.manufacturer = manufacturer;
        this.fwVersion = fwVersion;
        this.clientRepeat = clientRepeat;
        this.pathHashMode = pathHashMode;
    }

    public static DeviceInfo parse(byte[] f) throws CompanionParseException {
        CompanionFrames.checkCode(f, CompanionFrames.RESP_CODE_DEVICE_INFO, "DEVICE_INFO");
        CompanionFrames.checkMinLen(f, 2, "DEVICE_INFO");
        int fw = f[1] & 0xFF;
        int maxContacts = f.length >= 3 ? (f[2] & 0xFF) * 2 : 0;
        int maxChannels = f.length >= 4 ? f[3] & 0xFF : 0;
        long blePin = f.length >= 8 ? Wire.getU32(f, 4) : 0;
        String buildDate = f.length >= 20 ? CompanionFrames.cString(f, 8, 12) : "";
        String manufacturer = f.length >= 60 ? CompanionFrames.cString(f, 20, 40) : "";
        String fwVersion = f.length >= 80 ? CompanionFrames.cString(f, 60, 20) : "";
        int clientRepeat = f.length >= 81 ? f[80] & 0xFF : 0;
        int pathHashMode = f.length >= 82 ? f[81] & 0xFF : 0;
        return new DeviceInfo(fw, maxContacts, maxChannels, blePin, buildDate, manufacturer,
                fwVersion, clientRepeat, pathHashMode);
    }
}
