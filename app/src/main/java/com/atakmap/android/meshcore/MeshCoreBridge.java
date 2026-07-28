
package com.atakmap.android.meshcore;

import com.atakmap.android.cot.CotMapComponent;
import com.atakmap.android.meshcore.companion.ChannelDataRecv;
import com.atakmap.android.meshcore.companion.CompanionClient;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.engine.CotOutboundClassifier;
import com.atakmap.android.meshcore.engine.DatagramSink;
import com.atakmap.android.meshcore.engine.EngineClock;
import com.atakmap.android.meshcore.engine.EngineCounter;
import com.atakmap.android.meshcore.engine.EngineListener;
import com.atakmap.android.meshcore.engine.FountainTransferEngine;
import com.atakmap.android.meshcore.engine.LruDedupTables;
import com.atakmap.android.meshcore.engine.MctakEngine;
import com.atakmap.android.meshcore.engine.PriorityClass;
import com.atakmap.android.meshcore.engine.TokenBucketGovernor;
import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Pli;
import com.atakmap.android.meshcore.mctak.Receipt;
import com.atakmap.coremap.cot.event.CotDetail;
import com.atakmap.coremap.cot.event.CotEvent;
import com.atakmap.coremap.cot.event.CotPoint;
import com.atakmap.coremap.log.Log;
import com.atakmap.coremap.maps.time.CoordinatedTime;

import java.util.Locale;
import java.util.Random;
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
                return client.sendChannelData(channelIdx, com.atakmap.android.meshcore.mctak.Mctak.DATA_TYPE_DEV,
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
    }

    /* --------------------------- session plumbing --------------------------- */

    public void onReady(SelfInfo self) {
        engine.onReady(self);
    }

    public void onDatagram(ChannelDataRecv d) {
        engine.onDatagram(d);
    }

    /** Which channel slot outbound MCTAK traffic uses. */
    public void setChannel(int channelIdx) {
        engine.setChannel(channelIdx);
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

    public void shutdown() {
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
        String uid = "meshcore-" + String.format(Locale.US, "%08X", sender);
        String callsign = "MC-" + String.format(Locale.US, "%08X", sender);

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

            event.setPoint(new CotPoint(lat, lon, hae, CotPoint.UNKNOWN,
                    CotPoint.UNKNOWN));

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

            CotMapComponent.getInternalDispatcher().dispatch(event);
            emit(String.format(Locale.US, "PLI %08X -> map  %.5f, %.5f", sender, lat, lon));
        } catch (Exception e) {
            Log.e(TAG, "failed to dispatch CoT for " + uid, e);
            emit("PLI " + String.format(Locale.US, "%08X", sender)
                    + " decode ok, dispatch failed: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public void onInboundChat(int sender, GeoChat chat) {
        emit("chat from " + String.format(Locale.US, "%08X", sender));
    }

    @Override
    public void onInboundReceipt(int sender, Receipt receipt) {
        emit("receipt from " + String.format(Locale.US, "%08X", sender));
    }

    @Override
    public void onInboundIdent(int sender, Ident ident, String resolvedUid,
            String replacedUid) {
        emit("ident " + String.format(Locale.US, "%08X", sender)
                + (resolvedUid != null ? " uid " + resolvedUid : ""));
    }

    @Override
    public void onInboundObject(int contentType, byte[] payload, int sender) {
        emit("object type " + contentType + " " + (payload != null ? payload.length : 0)
                + "B from " + String.format(Locale.US, "%08X", sender));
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

    private void emit(String line) {
        Log.d(TAG, line);
        if (events != null)
            events.onLine(line);
    }
}
