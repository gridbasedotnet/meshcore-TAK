// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.mctak;

import com.atakmap.android.meshcore.mctak.MctakParseException.Reason;

/**
 * PLI (kind 0x01), body 18 B (§5.1). Fields are held in wire units; conversion helpers give
 * human units. No callsign here — identity lives in IDENT.
 */
public final class Pli {

    public static final int BODY_LEN = 18;
    public static final int ALT_UNKNOWN = 0xFFFF;
    public static final int COURSE_UNKNOWN = 0xFF;
    public static final int SPEED_UNKNOWN = 0xFF;
    public static final int SPEED_CLAMPED = 254;
    public static final int BATTERY_UNKNOWN = 0xFF;
    public static final int TEAM_UNKNOWN = 15;
    public static final int ROLE_UNKNOWN = 15;

    public final long ts;       // u32 epoch seconds
    public final int lat7;      // i32, degrees × 1e7
    public final int lon7;      // i32, degrees × 1e7
    public final int alt;       // u16 = HAE m + 1000; 0xFFFF unknown
    public final int course;    // u8 = degrees / 2; 0–179 valid; 0xFF unknown
    public final int speed;     // u8 = m/s × 2; 254 clamped; 0xFF unknown
    public final int battery;   // u8 %; 0xFF unknown
    public final int teamRole;  // hi nibble team, lo nibble role

    public Pli(long ts, int lat7, int lon7, int alt, int course, int speed, int battery,
            int teamRole) {
        this.ts = ts & 0xFFFFFFFFL;
        this.lat7 = lat7;
        this.lon7 = lon7;
        this.alt = alt & 0xFFFF;
        this.course = course & 0xFF;
        this.speed = speed & 0xFF;
        this.battery = battery & 0xFF;
        this.teamRole = teamRole & 0xFF;
    }

    /** Build from human units, clamping/encoding per §5.1. */
    public static Pli of(long ts, double latDeg, double lonDeg, double altHaeM,
            double courseDeg, double speedMps, int batteryPct, int team, int role) {
        int alt = (altHaeM < -1000 || altHaeM > 64534 || Double.isNaN(altHaeM))
                ? ALT_UNKNOWN : (int) Math.round(altHaeM) + 1000;
        int course = (Double.isNaN(courseDeg))
                ? COURSE_UNKNOWN : ((int) Math.round(((courseDeg % 360) + 360) % 360 / 2.0)) % 180;
        int speed;
        if (Double.isNaN(speedMps) || speedMps < 0)
            speed = SPEED_UNKNOWN;
        else if (speedMps >= 127)
            speed = SPEED_CLAMPED;
        else
            speed = (int) Math.round(speedMps * 2);
        int battery = (batteryPct < 0 || batteryPct > 100) ? BATTERY_UNKNOWN : batteryPct;
        return new Pli(ts,
                (int) Math.round(latDeg * 1e7), (int) Math.round(lonDeg * 1e7),
                alt, course, speed, battery, ((team & 0x0F) << 4) | (role & 0x0F));
    }

    public double latDeg() {
        return lat7 * 1e-7;
    }

    public double lonDeg() {
        return lon7 * 1e-7;
    }

    /** HAE metres, or NaN if unknown. */
    public double altHaeM() {
        return alt == ALT_UNKNOWN ? Double.NaN : alt - 1000;
    }

    public double courseDeg() {
        return course >= 180 ? Double.NaN : course * 2.0;
    }

    public double speedMps() {
        return speed == SPEED_UNKNOWN ? Double.NaN : speed / 2.0;
    }

    public int team() {
        return (teamRole >>> 4) & 0x0F;
    }

    public int role() {
        return teamRole & 0x0F;
    }

    public byte[] encodeBody() {
        byte[] b = new byte[BODY_LEN];
        Wire.putU32(b, 0, ts);
        Wire.putI32(b, 4, lat7);
        Wire.putI32(b, 8, lon7);
        Wire.putU16(b, 12, alt);
        b[14] = (byte) course;
        b[15] = (byte) speed;
        b[16] = (byte) battery;
        b[17] = (byte) teamRole;
        return b;
    }

    /** Trailing bytes beyond the 18 parsed are ignored (§4.3 trailing-append). */
    public static Pli decodeBody(byte[] body) throws MctakParseException {
        if (body.length < BODY_LEN)
            throw new MctakParseException(Reason.TRUNCATED, "PLI body " + body.length + " B");
        return new Pli(Wire.getU32(body, 0), Wire.getI32(body, 4), Wire.getI32(body, 8),
                Wire.getU16(body, 12), body[14] & 0xFF, body[15] & 0xFF, body[16] & 0xFF,
                body[17] & 0xFF);
    }
}
