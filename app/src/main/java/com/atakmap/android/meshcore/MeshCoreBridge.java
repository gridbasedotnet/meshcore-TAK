// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore;

import com.atakmap.android.cot.CotMapComponent;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.meshcore.companion.ChannelDataRecv;
import com.atakmap.android.meshcore.companion.CompanionClient;
import com.atakmap.android.meshcore.companion.ContactFrame;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.engine.CotOutboundClassifier;
import com.atakmap.android.meshcore.engine.DatagramSink;
import com.atakmap.android.meshcore.engine.EngineClock;
import com.atakmap.android.meshcore.engine.EngineCounter;
import com.atakmap.android.meshcore.engine.EngineListener;
import com.atakmap.android.meshcore.engine.FountainTransferEngine;
import com.atakmap.android.meshcore.engine.LruDedupTables;
import com.atakmap.android.meshcore.engine.EngineParams;
import com.atakmap.android.meshcore.engine.MctakEngine;
import com.atakmap.android.meshcore.engine.PriorityClass;
import com.atakmap.android.meshcore.engine.SendRequest;
import com.atakmap.android.meshcore.engine.TokenBucketGovernor;
import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.Pli;
import com.atakmap.android.meshcore.mctak.Receipt;
import com.atakmap.android.meshcore.mctak.Wire;
import com.atakmap.coremap.cot.event.CotDetail;
import com.atakmap.coremap.cot.event.CotEvent;
import com.atakmap.coremap.cot.event.CotPoint;
import com.atakmap.coremap.log.Log;
import com.atakmap.coremap.maps.time.CoordinatedTime;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Bridges a MeshCore companion session into ATAK.
 *
 * <p>Assembles {@link MctakEngine} with its collaborators, feeds it the channel
 * datagrams drained from the radio, and turns inbound position reports into CoT
 * events dispatched onto the ATAK map.
 *
 * <p>Injection uses {@code CotMapComponent.getInternalDispatcher()} — the inbound
 * path, so mesh contacts appear locally without being echoed back out to a TAK
 * server. Gateway behaviour (re-broadcasting mesh traffic upstream) would use the
 * external dispatcher and is deliberately not done here.
 */
public final class MeshCoreBridge implements EngineListener {

    public static final String TAG = "MeshCoreBridge";

    /** How long a mesh contact stays on the map after its last report. */
    private static final long STALE_SECONDS = 300L;

    /** Reported by the plugin so mesh contacts are distinguishable from TAK-server tracks. */
    private static final String COT_TYPE_FRIEND = "a-f-G-U-C";

    /** ATAK's chat CoT type; ChatManagerMapComponent listens for these. */
    private static final String COT_TYPE_CHAT = "b-t-f";

    /** ATAK's name for the broadcast conversation. Must match exactly. */
    private static final String ALL_CHAT_ROOMS = "All Chat Rooms";

    /** Chat is a discrete event, not a track -- it should not linger as "current". */
    private static final int CHAT_STALE_SECONDS = 60;

    /**
     * Channel slot 0 is Public (standard key) on the shared regional mesh. MCTAK
     * datagrams are a private protocol -- nobody else can decode them, but every
     * repeater still relays them, so transmitting on Public burns shared airtime
     * with traffic that is junk to everyone but us.
     *
     * <p>Default to slot 1 (private). Change deliberately, never by accident.
     */
    public static final int CHANNEL_PRIVATE = 1;
    public static final int CHANNEL_PUBLIC = 0;

    /** Text surfaced to the pane's log. */
    public interface Events {
        void onLine(String line);
    }

    private final MctakEngine engine;
    private final ScheduledExecutorService timers;
    private final Events events;

    /**
     * Callsigns learned from IDENT, so a chat shows a name instead of a hex id. Written
     * from the engine thread and read when a chat or position arrives -- concurrent.
     */
    private final Map<Integer, String> callsigns = new ConcurrentHashMap<>();

    /** Last position per sender, so a chat event carries a location ATAK can anchor to. */
    private final Map<Integer, CotPoint> lastPoints = new ConcurrentHashMap<>();

    /** Nodes already announced to the log, so re-adverts do not spam it. */
    private final java.util.Set<String> mappedNodes =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** Carries chat typed in ATAK back out over the mesh. Armed once a session is up. */
    private final ChatRelay chatRelay;

    /** Repeating position beacon; null when auto position is off. */
    private ScheduledFuture<?> autoPliTask;
    private int autoPliSeconds;
    private long lastAutoPliMillis;
    private AutoPliStatus autoPliStatus;

    /** §5.4 periodic IDENT, every {@link EngineParams#IDENT_PERIOD_MS}. */
    private ScheduledFuture<?> identTask;
    /** Callsign in the last IDENT we sent, so a rename can re-announce early (§5.4). */
    private String lastIdentCallsign;
    private long lastIdentMillis;

    /** Slot the engine is transmitting on, tracked only so sends can be logged usefully. */
    private int channelIdx = CHANNEL_PRIVATE;

    public MeshCoreBridge(final CompanionClient client, Events events) {
        this.events = events;

        this.timers = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "MeshCoreEngine");
                t.setDaemon(true);
                return t;
            }
        });

        // Outbound datagrams go back down to the radio on the same channel.
        DatagramSink sink = new DatagramSink() {
            @Override
            public boolean send(int channelIdx, byte[] datagram) {
                return client.sendChannelData(channelIdx, Mctak.DATA_TYPE_DEV,
                        datagram);
            }
        };

        CompanionClient.Scheduler scheduler = new CompanionClient.Scheduler() {
            @Override
            public Pending schedule(Runnable task, long delayMillis) {
                final ScheduledFuture<?> f = timers.schedule(task, delayMillis,
                        TimeUnit.MILLISECONDS);
                return new Pending() {
                    @Override
                    public void cancel() {
                        f.cancel(false);
                    }
                };
            }
        };

        this.engine = new MctakEngine(sink, this, EngineClock.SYSTEM, scheduler,
                new TokenBucketGovernor(), new LruDedupTables(),
                new CotOutboundClassifier(), new FountainTransferEngine(),
                CHANNEL_PRIVATE, new Random().nextInt(0xFFFF));

        // Arm only with a live bridge: relaying chat with no radio attached would
        // silently swallow the operator's replies.
        this.chatRelay = new ChatRelay(this, events);
        this.chatRelay.register();
    }

    /* --------------------------- session plumbing --------------------------- */

    public void onReady(SelfInfo self) {
        engine.onReady(self);
        // Without this the §10 classifier cannot recognise our own SA marker, and ATAK's
        // routine self-position broadcast would be fountain-coded onto LoRa alongside the
        // PLI beacon that already carries it — the same fix at many times the airtime.
        engine.setSelfMarkerUid(selfUid());
        // The engine rejects sends until it is ready, so the join announce has to happen
        // here as well as in setChannel — the pane may select a channel either side of the
        // session coming up, and whichever lands second is the one that can actually send.
        armIdent();
    }

    public void onDatagram(ChannelDataRecv d) {
        engine.onDatagram(d);
    }

    /**
     * Session lost (link drop, timeout, or local disconnect).
     *
     * <p>Distinct from {@link #shutdown()}: this is recoverable. The engine stops believing it
     * is live — without it {@code ready} stays true through a BLE drop and the engine keeps
     * accepting sends for a radio that is gone. The periodic IDENT is stood down too, so a
     * reconnect re-announces via {@link #onReady} rather than the stale timer firing into a
     * dead transport.
     */
    public synchronized void onSessionDown() {
        engine.onSessionDown();
        if (identTask != null) {
            identTask.cancel(false);
            identTask = null;
        }
        // Force the next announce: a reconnect must re-IDENT even inside the 60 s window,
        // because peers may have aged us out or never heard the first one.
        lastIdentMillis = 0;
    }

    /** Which channel slot outbound MCTAK traffic uses. */
    public void setChannel(int channelIdx) {
        this.channelIdx = channelIdx;
        engine.setChannel(channelIdx);
        armIdent();
    }

    int engineChannel() {
        return channelIdx;
    }

    /**
     * Put a chat message on the mesh. Called by {@link ChatRelay} when the operator
     * types a reply in ATAK, so a conversation started by an inbound mesh message can
     * actually be answered.
     */
    public boolean sendChat(GeoChat chat) {
        try {
            engine.sendChat(chat, null);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "sendChat failed", e);
            emit("chat send failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /* ---------------------------- mesh infrastructure ---------------------------- */

    /** MeshCore advert types (firmware ADV_TYPE_*). */
    private static final int ADV_CHAT = 1;
    private static final int ADV_REPEATER = 2;
    private static final int ADV_ROOM = 3;

    /** Repeaters are fixed infrastructure — they should not vanish between adverts. */
    private static final int NODE_STALE_SECONDS = 24 * 3600;

    /** Amber — infrastructure, deliberately distinct from any team colour. */
    private static final int REPEATER_ARGB = 0xFFFFAA00;

    /**
     * Draw mesh INFRASTRUCTURE on the map from its advert.
     *
     * <p>Repeaters only, deliberately. This is a tactical map, and the only thing an
     * operator needs from a stranger's hardware is "does it extend my coverage" — a
     * repeater answers yes, a passing chat node answers no. Plotting every node that
     * adverts would bury the picture under other people's handhelds.
     *
     * <p>The other half of the picture — people who share our keys — arrives on its own
     * through MCTAK: anyone who can decrypt our channel shows up from their PLI/IDENT as
     * a proper peer with a callsign. That path is unaffected by this filter, which is
     * why it can afford to be strict.
     *
     * <p>A repeater is NOT a peer: it cannot decrypt our channel and will never send a
     * PLI. It is drawn as an installation with a long stale time, because it is bolted
     * to a tower and adverts only occasionally.
     */
    public void onContactAdvert(ContactFrame c) {
        if (c == null || c.pubKey == null || c.pubKey.length < 4)
            return;

        double lat = c.latDeg();
        double lon = c.lonDeg();
        // Most contacts advertise without a position; 0,0 is "unset", not the Atlantic.
        if (Math.abs(lat) < 0.000001d && Math.abs(lon) < 0.000001d)
            return;

        // Repeaters extend coverage; room servers and chat nodes do not. Adding
        // ADV_ROOM here is the one-line change if store-and-forward ever matters
        // operationally.
        if (c.type != ADV_REPEATER)
            return;

        String id = Wire.toHex(new byte[] { c.pubKey[0], c.pubKey[1],
                c.pubKey[2], c.pubKey[3] });
        String uid = "meshcore-node-" + id;
        // Prefix the label so a repeater is identifiable at a glance on the map and in
        // the overlay list, where a 2525 symbol alone is easy to mistake for a unit.
        String raw = (c.name != null && !c.name.isEmpty()) ? c.name : ("node " + id);
        String callsign = raw.toUpperCase(Locale.US).contains("RPT")
                || raw.toUpperCase(Locale.US).contains("REPEATER")
                ? raw : ("RPT " + raw);

        try {
            CotEvent event = new CotEvent();
            event.setUID(uid);
            // Repeaters/rooms as an installation, plain nodes as a unit. Both friendly:
            // everything on this mesh is ours or a neighbour's, not a threat picture.
            event.setType("a-f-G-I-U-T");
            event.setHow("m-g");

            CoordinatedTime now = new CoordinatedTime();
            event.setTime(now);
            event.setStart(now);
            event.setStale(now.addSeconds(NODE_STALE_SECONDS));
            event.setPoint(new CotPoint(lat, lon, CotPoint.UNKNOWN,
                    CotPoint.UNKNOWN, CotPoint.UNKNOWN));

            CotDetail detail = new CotDetail("detail");

            CotDetail contact = new CotDetail("contact");
            contact.setAttribute("callsign", callsign);
            detail.addChild(contact);

            CotDetail group = new CotDetail("__group");
            group.setAttribute("name", "White");
            group.setAttribute("role", "Team Member");
            detail.addChild(group);

            // Amber: infrastructure, deliberately not a team colour. A repeater is not a
            // teammate and should not read as one at a glance.
            CotDetail colour = new CotDetail("color");
            colour.setAttribute("argb", String.valueOf(REPEATER_ARGB));
            detail.addChild(colour);

            CotDetail remarks = new CotDetail("remarks");
            remarks.setInnerText("MeshCore repeater — key " + id
                    + "\nrelays our traffic but cannot read it (no channel key)"
                    + "\nposition from its own advert");
            detail.addChild(remarks);

            event.setDetail(detail);
            dispatchInbound(event);

            if (mappedNodes.add(uid))
                emit("mapped " + describeAdvType(c.type) + " " + callsign
                        + String.format(Locale.US, "  %.5f, %.5f", lat, lon));
        } catch (Exception e) {
            Log.e(TAG, "failed to map node " + uid, e);
        }
    }

    private static String describeAdvType(int t) {
        switch (t) {
            case ADV_REPEATER: return "repeater";
            case ADV_ROOM:     return "room server";
            case ADV_CHAT:     return "node";
            default:           return "node (type " + t + ")";
        }
    }

    /* ------------------------------ auto position ------------------------------ */
    /**
     * Whether a point is worth transmitting.
     *
     * <p>GeoPoint.isValid() accepts 0,0 — and ATAK's self marker sits there before it ever
     * has a fix. Taking isValid() at face value meant the pane showed "ready" and the
     * beacon would have reported the operator in the Gulf of Guinea, every interval, with
     * total confidence. A position that is confidently wrong is worse than none: teammates
     * act on it.
     */
    public static boolean isUsableFix(com.atakmap.coremap.maps.coords.GeoPoint p) {
        if (p == null || !p.isValid())
            return false;
        // Exactly 0,0 is the uninitialised marker, not Null Island. Nobody is there.
        return Math.abs(p.getLatitude()) > 0.000001d
                || Math.abs(p.getLongitude()) > 0.000001d;
    }



    /**
     * Beacon our own position on a timer.
     *
     * <p>Without this the operator only appears to their team in the moments they remember
     * to press a button, which is not what position reporting means. Off by default and the
     * interval is the operator's call: on LoRa this is shared airtime, and a rate that is
     * fine for two people is antisocial on a busy channel.
     *
     * @param enabled whether to beacon at all
     * @param seconds interval between sends
     */
    public synchronized void setAutoPli(boolean enabled, int seconds) {
        if (autoPliTask != null) {
            autoPliTask.cancel(false);
            autoPliTask = null;
        }
        autoPliSeconds = seconds;
        if (!enabled || seconds <= 0) {
            emit("auto position off");
            return;
        }
        // Fixed DELAY, not fixed rate: if the radio stalls we do not want the scheduler
        // catching up by firing a burst of position reports into a congested channel.
        autoPliTask = timers.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    // Cheap rename check: sendIdent() is a no-op unless the operator has
                    // changed callsign, so a rename propagates on the next beacon rather
                    // than waiting out the 1800 s IDENT period (§5.4 change trigger).
                    sendIdent();
                    sendSelfPosition(true);
                } catch (Throwable t) {
                    // Never let one bad tick kill the repeating task.
                    Log.e(TAG, "auto PLI tick failed", t);
                }
            }
        }, 5, seconds, TimeUnit.SECONDS);
        emit("auto position on — every " + describeInterval(seconds));
    }

    public static String describeInterval(int seconds) {
        if (seconds % 60 == 0)
            return (seconds / 60) + " min";
        return seconds + " s";
    }

    /**
     * Read ATAK's own position and put it on the mesh.
     *
     * <p>Shared by the button and the timer so both behave identically. Returns false when
     * there is no usable fix, which is a normal state indoors rather than an error.
     */
    public boolean sendSelfPosition(boolean automatic) {
        com.atakmap.android.maps.Marker self;
        try {
            MapView mv = MapView.getMapView();
            self = (mv != null) ? mv.getSelfMarker() : null;
        } catch (Exception e) {
            Log.w(TAG, "self marker unavailable", e);
            return false;
        }
        if (self == null || !isUsableFix(self.getPoint())) {
            // Quiet when automatic: a stationary indoor device would otherwise fill the log.
            if (!automatic)
                emit("no self position yet (GPS not fixed)");
            return false;
        }

        com.atakmap.coremap.maps.coords.GeoPoint p = self.getPoint();
        double alt = p.isAltitudeValid() ? p.getAltitude() : Double.NaN;
        Pli pli = Pli.of(System.currentTimeMillis() / 1000L,
                p.getLatitude(), p.getLongitude(), alt,
                Double.NaN, Double.NaN, -1, Pli.TEAM_UNKNOWN, Pli.ROLE_UNKNOWN);

        if (!sendPli(pli))
            return false;

        lastAutoPliMillis = System.currentTimeMillis();
        if (automatic) {
            // Reported through the status callback rather than the log: at a 30 s interval
            // this would otherwise push every inbound message out of a 60-line buffer.
            if (autoPliStatus != null)
                autoPliStatus.onAutoPliSent(lastAutoPliMillis);
        } else {
            emit(String.format(Locale.US, "sending PLI %.5f, %.5f on %s",
                    p.getLatitude(), p.getLongitude(), "slot " + engineChannel()));
        }
        return true;
    }

    /** Set by the pane so automatic sends can update a status line instead of the log. */
    public void setAutoPliStatus(AutoPliStatus cb) {
        this.autoPliStatus = cb;
    }

    public interface AutoPliStatus {
        void onAutoPliSent(long whenMillis);
    }

    /** Send our own position out over the mesh. */
    public boolean sendPli(Pli pli) {
        try {
            engine.sendPli(pli);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "sendPli failed", e);
            emit("send failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Put an arbitrary CoT event on the mesh (§6 transfer path, content 0).
     *
     * <p>Called from {@link ChatRelay}'s §10 pre-send tap for everything that is not chat.
     * No filtering happens here on purpose: {@link CotOutboundClassifier} owns that policy
     * and is the tested component. It drops our own SA marker, the chat family, anything
     * carrying the §9.4 loop marker, and everything generic when "PLI/chat only" is set.
     *
     * <p>Deflation and fragmentation happen inside the engine, so a large event costs this
     * caller only the classify-and-enqueue. Return is best-effort: the transfer is paced by
     * the airtime governor and completes long after this returns.
     *
     * @return whether the engine accepted the event for transfer
     */
    public boolean sendCot(byte[] cotXml, String cotType, String cotUid) {
        try {
            return engine.sendCot(cotXml, cotType, cotUid, null).accepted();
        } catch (Exception e) {
            Log.e(TAG, "sendCot failed", e);
            emit("object send failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /* --------------------------------- IDENT --------------------------------- */

    /** §5.4 {@code app_ver}: implementation version, major×16 + minor. Plugin 1.0. */
    private static final int APP_VER = (1 << 4);

    /**
     * Announce who we are on the mesh (§5.4).
     *
     * <p>Without this, peers render us as {@code MC-XXXXXXXX} indefinitely: PLI carries no
     * callsign by design (§5.1 — identity must not be paid for on every position), so a
     * name only ever arrives in IDENT. Sending one also installs the engine's WHO-reply
     * template, which is what makes a late joiner's WHO answerable at all — until the first
     * IDENT is sent, {@code MctakEngine.fireWhoReply} has a null {@code selfIdent} and
     * returns without transmitting.
     *
     * <p>Suppressed within {@code IDENT_REPLY_MIN_SPACING_MS} of the previous send unless the
     * callsign changed, so the join-triggered announce cannot double up when the session and
     * the channel selection land together.
     *
     * @return whether an IDENT was actually handed to the engine
     */
    public synchronized boolean sendIdent() {
        String callsign = selfCallsign();
        long now = System.currentTimeMillis();
        boolean renamed = !callsign.equals(lastIdentCallsign);
        if (!renamed && lastIdentMillis != 0
                && now - lastIdentMillis < EngineParams.IDENT_REPLY_MIN_SPACING_MS)
            return false;
        try {
            Ident ident = new Ident(now / 1000L,
                    SELF_CAPS,
                    APP_VER,
                    (Pli.TEAM_UNKNOWN << 4) | Pli.ROLE_UNKNOWN,
                    callsign,
                    selfUid());
            engine.send(SendRequest.ident(ident));
            lastIdentCallsign = callsign;
            lastIdentMillis = now;
            emit("ident sent as " + (callsign.isEmpty() ? "(no callsign)" : callsign));
            return true;
        } catch (Exception e) {
            Log.e(TAG, "sendIdent failed", e);
            emit("ident send failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Capability bits advertised in IDENT.
     *
     * <p>Capability signalling is advisory (§4) — a bit invites peers to send traffic shaped
     * for it, so a bit set here is a promise that the receive path behind it works.
     *
     * <p>{@code FRAG_RX} is set: {@link #onInboundObject} parses a reassembled object and
     * dispatches it onto the map. {@code ENC} is deliberately not set — {@code setEncKey}
     * still has no caller, so an OBJENC object would arrive undecryptable and be counted
     * away, which is worse for the sender than never being offered the option.
     */
    private static final int SELF_CAPS = Ident.CAP_FRAG_RX;

    /** ATAK's own callsign; {@link Ident} truncates to §5.4's 16-byte limit. */
    private static String selfCallsign() {
        try {
            MapView mv = MapView.getMapView();
            if (mv != null) {
                String cs = mv.getDeviceCallsign();
                if (cs != null && !cs.isEmpty())
                    return cs;
            }
        } catch (Exception e) {
            Log.w(TAG, "device callsign unavailable", e);
        }
        return "";
    }

    /**
     * §5.4 "on channel join": announce now, then hold the {@code IDENT_PERIOD}.
     *
     * <p>Re-armed on every channel change and on session ready, so switching slots
     * re-announces under the new key. Cancelling first keeps the two entry points from
     * stacking two repeating tasks.
     */
    private synchronized void armIdent() {
        if (identTask != null) {
            identTask.cancel(false);
            identTask = null;
        }
        sendIdent();
        long periodSeconds = EngineParams.IDENT_PERIOD_MS / 1000L;
        identTask = timers.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    sendIdent();
                } catch (Throwable t) {
                    // Never let one bad tick kill the repeating task.
                    Log.e(TAG, "periodic IDENT tick failed", t);
                }
            }
        }, periodSeconds, periodSeconds, TimeUnit.SECONDS);
    }

    public void shutdown() {
        if (autoPliTask != null) {
            autoPliTask.cancel(false);
            autoPliTask = null;
        }
        if (identTask != null) {
            identTask.cancel(false);
            identTask = null;
        }
        if (chatRelay != null)
            chatRelay.unregister();
        try {
            engine.shutdown();
        } catch (Exception e) {
            Log.w(TAG, "engine shutdown", e);
        }
        timers.shutdownNow();
    }

    /* ---------------------------- EngineListener ---------------------------- */

    @Override
    public void onInboundPli(int sender, Pli pli) {
        String uid = meshUid(sender);
        String callsign = callsignFor(sender);

        double lat = pli.lat7 / 1e7;
        double lon = pli.lon7 / 1e7;
        double hae = (pli.alt == Pli.ALT_UNKNOWN)
                ? CotPoint.UNKNOWN : (pli.alt - 1000);

        try {
            CotEvent event = new CotEvent();
            event.setUID(uid);
            event.setType(COT_TYPE_FRIEND);
            event.setHow("m-g");

            CoordinatedTime now = new CoordinatedTime();
            event.setTime(now);
            event.setStart(now);
            event.setStale(now.addSeconds((int) STALE_SECONDS));

            CotPoint point = new CotPoint(lat, lon, hae, CotPoint.UNKNOWN,
                    CotPoint.UNKNOWN);
            event.setPoint(point);
            lastPoints.put(sender, point);

            CotDetail detail = new CotDetail("detail");

            CotDetail contact = new CotDetail("contact");
            contact.setAttribute("callsign", callsign);
            detail.addChild(contact);

            CotDetail group = new CotDetail("__group");
            group.setAttribute("name", "Cyan");
            group.setAttribute("role", "Team Member");
            detail.addChild(group);

            if (pli.battery != Pli.BATTERY_UNKNOWN) {
                CotDetail status = new CotDetail("status");
                status.setAttribute("battery", String.valueOf(pli.battery));
                detail.addChild(status);
            }

            CotDetail track = new CotDetail("track");
            if (pli.course != Pli.COURSE_UNKNOWN)
                track.setAttribute("course", String.valueOf(pli.course * 2));
            if (pli.speed != Pli.SPEED_UNKNOWN)
                track.setAttribute("speed", String.valueOf(pli.speed / 2.0));
            detail.addChild(track);

            // Marks the origin so these are distinguishable from server tracks.
            CotDetail remarks = new CotDetail("remarks");
            remarks.setInnerText("via MeshCore");
            detail.addChild(remarks);

            event.setDetail(detail);

            dispatchInbound(event);
            // After dispatch, so the marker exists for the contact to associate with.
            MeshContacts.register(uid, callsign);
            emit(String.format(Locale.US, "PLI %08X -> map  %.5f, %.5f", sender, lat, lon));
        } catch (Exception e) {
            Log.e(TAG, "failed to dispatch CoT for " + uid, e);
            emit("PLI " + String.format(Locale.US, "%08X", sender)
                    + " decode ok, dispatch failed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Put an inbound mesh message into ATAK's own GeoChat, rather than only logging it.
     *
     * <p>ATAK has no injection API for chat -- {@code ChatManagerMapComponent} listens for
     * CoT of type {@code b-t-f} and hands it to {@code ChatMessageParser}, so a well-formed
     * event dispatched inbound is the supported path. The shape below is what that parser
     * reads: the conversation comes from {@code __chat id}/{@code chatroom}, the participants
     * from {@code chatgrp}, and the message body from {@code remarks} inner text.
     */
    @Override
    public void onInboundChat(int sender, GeoChat chat) {
        String senderUid = meshUid(sender);
        String senderCallsign = callsignFor(sender);
        String selfUid = selfUid();

        // Which conversation this lands in depends on scope. Broadcast goes to the room
        // everyone already has open; a room message to that room; a direct message to a
        // 1:1 thread, which from our side is a conversation with the sender.
        final String convId;
        final String convName;
        switch (chat.scope) {
            case GeoChat.SCOPE_ROOM:
                convId = chat.room;
                convName = chat.room;
                break;
            case GeoChat.SCOPE_DIRECT:
                convId = senderUid;
                convName = senderCallsign;
                break;
            default:
                convId = ALL_CHAT_ROOMS;
                convName = ALL_CHAT_ROOMS;
                break;
        }

        try {
            CotEvent event = new CotEvent();
            // Deterministic message id: a retransmit of the same mesh message produces the
            // same uuid, so ATAK collapses it instead of showing the text twice.
            String messageId = UUID.nameUUIDFromBytes(
                    ("MCTAK." + sender + "." + chat.msgId)
                            .getBytes(StandardCharsets.UTF_8)).toString();

            event.setUID("GeoChat." + senderUid + "." + convId + "." + messageId);
            event.setType(COT_TYPE_CHAT);
            event.setHow("h-g-i-g-o");

            // Use the sender's own send time, not ours -- a message queued on the mesh can
            // arrive minutes late and should read that way.
            CoordinatedTime sent = new CoordinatedTime(chat.ts * 1000L);
            event.setTime(sent);
            event.setStart(sent);
            event.setStale(sent.addSeconds(CHAT_STALE_SECONDS));

            CotPoint known = lastPoints.get(sender);
            event.setPoint(known != null ? known : CotPoint.ZERO);

            CotDetail detail = new CotDetail("detail");

            CotDetail chatDetail = new CotDetail("__chat");
            chatDetail.setAttribute("parent", "RootContactGroup");
            chatDetail.setAttribute("groupOwner", "false");
            chatDetail.setAttribute("messageId", messageId);
            chatDetail.setAttribute("chatroom", convName);
            chatDetail.setAttribute("id", convId);
            chatDetail.setAttribute("senderCallsign", senderCallsign);

            CotDetail chatgrp = new CotDetail("chatgrp");
            chatgrp.setAttribute("uid0", senderUid);
            chatgrp.setAttribute("uid1", selfUid);
            chatgrp.setAttribute("id", convId);
            chatDetail.addChild(chatgrp);
            detail.addChild(chatDetail);

            CotDetail link = new CotDetail("link");
            link.setAttribute("uid", senderUid);
            link.setAttribute("type", COT_TYPE_FRIEND);
            link.setAttribute("relation", "p-p");
            detail.addChild(link);

            CotDetail remarks = new CotDetail("remarks");
            remarks.setAttribute("source", "BAO.F.ATAK." + senderUid);
            remarks.setAttribute("to", selfUid);
            remarks.setAttribute("time", sent.toString());
            remarks.setInnerText(chat.text);
            detail.addChild(remarks);

            event.setDetail(detail);

            dispatchInbound(event);
            emit("chat " + senderCallsign + " [" + convName + "]: " + chat.text);
        } catch (Exception e) {
            Log.e(TAG, "failed to dispatch chat from " + senderUid, e);
            // Still surface the text -- a broken bridge should not lose the message.
            emit("chat " + senderCallsign + ": " + chat.text
                    + "  (not delivered to GeoChat: " + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Turn an inbound RECEIPT into ATAK's own delivery/read tick.
     *
     * <p>The engine already sends these correctly — direct-scoped chat only, addressed
     * recipient only, deduped, at P0 — but the inbound half stopped at a log line, so
     * the sender never saw confirmation in the place they were looking: the chat window.
     *
     * <p>There is no radio-level ack for a channel send, and there cannot be: a broadcast
     * has no defined recipient set for the firmware to wait on. This is the application
     * answering that, which is why receipts are scoped to direct messages — the one case
     * where "delivered" has an unambiguous meaning.
     */
    @Override
    public void onInboundReceipt(int sender, Receipt receipt) {
        if (receipt == null) {
            emit("receipt from " + String.format(Locale.US, "%08X", sender) + " (empty)");
            return;
        }
        boolean read = receipt.rtype == Receipt.RTYPE_READ;
        String who = callsignFor(sender);

        try {
            // The original message's uid, so ATAK can match the receipt to the message the
            // operator actually sent. A TYPED message's wire msg_id is a hash of ATAK's
            // own messageId, so the relay's table is the only way back to it; the §5.2
            // MCTAK convention is the fallback for engine-originated messages.
            String messageUid = ChatRelay.atakMessageIdFor(receipt.msgId);
            if (messageUid == null)
                messageUid = "MCTAK." + Mctak.hex8(receipt.origSender)
                        + "." + Mctak.hex8(receipt.msgId);

            CotEvent event = new CotEvent();
            event.setUID(messageUid);
            event.setType(read ? "b-t-f-r" : "b-t-f-d");
            event.setHow("h-g-i-g-o");

            CoordinatedTime now = new CoordinatedTime();
            event.setTime(now);
            event.setStart(now);
            event.setStale(now.addSeconds(CHAT_STALE_SECONDS));
            event.setPoint(CotPoint.ZERO);

            CotDetail detail = new CotDetail("detail");
            CotDetail chatDetail = new CotDetail("__chat");
            chatDetail.setAttribute("messageId", messageUid);
            chatDetail.setAttribute("senderCallsign", who);
            chatDetail.setAttribute("id", meshUid(sender));
            detail.addChild(chatDetail);
            event.setDetail(detail);

            dispatchInbound(event);
        } catch (Exception e) {
            Log.e(TAG, "failed to dispatch receipt", e);
        }

        // Always report it in the pane: the ATAK tick only appears if the message is
        // still in that conversation, and the operator is owed the fact either way.
        emit((read ? "READ" : "delivered") + " — " + who
                + " got msg " + Mctak.hex8(receipt.msgId));
    }

    @Override
    public void onInboundIdent(int sender, Ident ident, String resolvedUid,
            String replacedUid) {
        if (ident != null && ident.callsign != null && !ident.callsign.isEmpty())
            callsigns.put(sender, ident.callsign);
        MeshContacts.register(meshUid(sender), callsignFor(sender));
        emit("ident " + callsignFor(sender)
                + (resolvedUid != null ? " uid " + resolvedUid : ""));
    }

    /**
     * A reassembled generic transfer object (§6). For content 0 this is CoT XML — the
     * engine has already verified the object CRC, decrypted it if it was OBJENC, and
     * inflated it, so what arrives here is the sender's original event.
     *
     * <p>The sender is not authenticated (§11.1) — holding the channel key is the whole
     * of the trust model, exactly as it is for PLI and chat. Malformed XML is dropped
     * rather than thrown: one bad object must not take down the receive path.
     */
    @Override
    public void onInboundObject(int contentType, byte[] payload, int sender) {
        String from = String.format(Locale.US, "%08X", sender);
        int len = (payload != null) ? payload.length : 0;

        if (contentType != Mctak.CONTENT_COT_XML) {
            // Voice (1) and file (2) are wire-reserved for post-v1; nothing can render them.
            emit("object content " + contentType + " " + len + "B from " + from
                    + " — not supported in this release");
            return;
        }
        if (payload == null || len == 0) {
            emit("empty object from " + from);
            return;
        }

        try {
            CotEvent event = CotEvent.parse(new String(payload, StandardCharsets.UTF_8));
            if (event == null || !event.isValid()) {
                emit("object from " + from + " is not valid CoT — dropped");
                return;
            }
            dispatchInbound(event);
            emit("object " + event.getType() + " " + event.getUID()
                    + " (" + len + "B) from " + from + " -> map");
        } catch (Exception e) {
            Log.e(TAG, "failed to dispatch object from " + from, e);
            emit("object from " + from + " decode ok, dispatch failed: "
                    + e.getClass().getSimpleName());
        }
    }

    @Override
    public void onTransferProgress(boolean outbound, int sender, int transferId,
            int have, int goal, long etaMillis) {
        emit((outbound ? "tx" : "rx") + " transfer " + transferId + "  "
                + have + "/" + goal + "  eta " + (etaMillis / 1000) + "s");
    }

    @Override
    public void onTransferDelivered(int transferId, Object tag) {
        emit("transfer " + transferId + " delivered");
    }

    @Override
    public void onTransferFailed(boolean outbound, int sender, int transferId,
            Object tag, String reason) {
        emit("transfer " + transferId + " failed: " + reason);
    }

    @Override
    public void onSendExpired(PriorityClass priority, int kind, Object tag) {
        emit("send expired (kind " + kind + ")");
    }

    @Override
    public void onCongestion(boolean active) {
        emit(active ? "congestion: backing off" : "congestion cleared");
    }

    @Override
    public void onCounter(EngineCounter counter, int detail) {
        // Counters are high-volume; keep them in logcat only.
        Log.d(TAG, "counter " + counter + " " + detail);
    }

    /* -------------------------------- naming -------------------------------- */

    /** Stable map uid for a mesh sender; the chat and the marker must agree on it. */
    /* ----------------------------- §9.4 loop guard ----------------------------- */

    /**
     * Detail child stamped on every event this plugin injects, matched by
     * {@link CotOutboundClassifier}'s first check.
     *
     * <p>Load-bearing once the §10 pre-send tap is armed. ATAK re-emits events it holds —
     * an operator re-sharing a received marker, or SA broadcasting a peer we put on the map
     * — and those re-emissions reach {@link ChatRelay} as ordinary outbound CoT. Without a
     * marker distinguishing "we injected this" from "the operator made this", every object
     * that crosses the mesh comes straight back onto it, multiplied by every node that
     * received it. That is an airtime cascade across the whole net, not just this node.
     */
    private static final String LOOP_MARKER = "__meshcore";

    /**
     * The single inbound path onto the map: stamp the §9.4 origin marker, then dispatch.
     *
     * <p>Every injection goes through here rather than calling the dispatcher directly, so
     * a new inbound kind cannot forget the marker — the failure it would cause is remote,
     * delayed, and hard to attribute back to the omission.
     */
    private static void dispatchInbound(CotEvent event) {
        CotDetail detail = event.getDetail();
        if (detail == null) {
            detail = new CotDetail("detail");
            event.setDetail(detail);
        }
        detail.addChild(new CotDetail(LOOP_MARKER));
        CotMapComponent.getInternalDispatcher().dispatch(event);
    }

    private static String meshUid(int sender) {
        return "meshcore-" + String.format(Locale.US, "%08X", sender);
    }

    /** IDENT callsign if the sender has announced one, else the hex id. */
    private String callsignFor(int sender) {
        String cs = callsigns.get(sender);
        return (cs != null && !cs.isEmpty())
                ? cs
                : "MC-" + String.format(Locale.US, "%08X", sender);
    }

    /**
     * Our own uid, as the chat's other participant. Falls back to a literal rather than
     * throwing: a chat with an odd uid still shows its text, a dropped one shows nothing.
     */
    private static String selfUid() {
        try {
            String uid = MapView.getDeviceUid();
            if (uid != null && !uid.isEmpty())
                return uid;
        } catch (Exception e) {
            Log.w(TAG, "device uid unavailable", e);
        }
        return "ANDROID-meshcore-self";
    }

    private void emit(String line) {
        Log.d(TAG, line);
        if (events != null)
            events.onLine(line);
    }
}
