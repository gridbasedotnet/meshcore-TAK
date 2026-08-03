// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

import com.atakmap.android.meshcore.companion.ChannelDataRecv;
import com.atakmap.android.meshcore.companion.CompanionClient.Scheduler;
import com.atakmap.android.meshcore.companion.SelfInfo;
import com.atakmap.android.meshcore.mctak.DeflateCodec;
import com.atakmap.android.meshcore.mctak.Frag;
import com.atakmap.android.meshcore.mctak.FountainMath;
import com.atakmap.android.meshcore.mctak.GeoChat;
import com.atakmap.android.meshcore.mctak.Header;
import com.atakmap.android.meshcore.mctak.Ident;
import com.atakmap.android.meshcore.mctak.Mctak;
import com.atakmap.android.meshcore.mctak.MctakCrypto;
import com.atakmap.android.meshcore.mctak.MctakObject;
import com.atakmap.android.meshcore.mctak.MctakParseException;
import com.atakmap.android.meshcore.mctak.Pli;
import com.atakmap.android.meshcore.mctak.Receipt;
import com.atakmap.android.meshcore.mctak.Who;
import com.atakmap.android.meshcore.mctak.Wire;
import com.atakmap.android.meshcore.mctak.XferStatus;

/**
 * The MCTAK runtime facade: pure composition of {@link AirtimeGovernor},
 * {@link DedupTables} + {@link OutboundClassifier}, and {@link TransferEngine}, plus the
 * mechanical wiring the spec pins to no single component — header stamping and the §3
 * seq counter, the §3/§9 inbound pipeline order, §11.2 ENC seal/open, §6.1 object
 * build/parse, §7 compression, the §5.2 chat-overflow split, the §5.3 delivered-receipt
 * trigger, and the §5.5 WHO-reply orchestration (policy decisions live in
 * {@link DedupTables}; this class only schedules and sends).
 *
 * Sits between {@link com.atakmap.android.meshcore.companion.CompanionClient} and the
 * future ATAK glue: the glue feeds
 * {@link com.atakmap.android.meshcore.companion.CompanionClient.Listener#onChannelData}
 * into {@link #onDatagram}, forwards onReady/onDisconnected, and adapts
 * {@link DatagramSink} onto {@code sendChannelData}. See engine/DESIGN.md.
 *
 * <b>Threading:</b> single-threaded by construction, like
 * {@link com.atakmap.android.meshcore.companion.CompanionClient}: every public entry
 * point synchronizes on this object, and the {@link Scheduler} handed to components is
 * wrapped so their timer tasks synchronize on the same lock before running. Components
 * therefore need no locking and must never block. {@link EngineListener} callbacks are
 * invoked while holding the lock: they may re-enter the engine (the lock is reentrant)
 * but must not block. All engine work — including component internals — happens either
 * on the caller's thread (the companion callback thread) or on scheduler threads, always
 * under this one lock.
 */
public final class MctakEngine implements HeaderSource {

    private final DatagramSink sink;
    private final EngineListener listener;
    private final EngineClock clock;
    /** Lock-wrapping scheduler handed to components; tasks run under the engine lock. */
    private final Scheduler scheduler;
    private final AirtimeGovernor governor;
    private final DedupTables dedup;
    private final OutboundClassifier classifier;
    private final TransferEngine transfer;
    private final SecureRandom random = new SecureRandom();

    private int channelIdx;
    /** §3 per-sender counter over all datagrams; persist via {@link #currentSeq()}. */
    private int seq;
    /** Own sender u32 (pubkey[0..3]); valid once {@link #ready}. */
    private int selfSender;
    private boolean ready;
    /** Template for §5.5 WHO replies; last IDENT the glue sent (ts re-stamped at reply). */
    private Ident selfIdent;
    /** §11.2/§11.3 keys by key_id; sends seal with {@link #encTxKeyId} when ≥ 0. */
    private final Map<Integer, byte[]> encKeys = new HashMap<Integer, byte[]>();
    private int encTxKeyId = -1;
    /** §6.1 sender-side policy cap on the CoT object (pref, default 4 KiB). */
    private int cotObjectCapBytes = EngineParams.COT_OBJECT_CAP_DEFAULT_BYTES;
    /** §5.3 read receipts pref, default OFF. */
    private boolean readReceipts;

    /**
     * Wires the composition. Components arrive constructed but un-linked; this
     * constructor calls each {@code init} with the shared clock, the lock-wrapped
     * scheduler, and the adapters below, then cross-links governor ↔ transfer.
     *
     * @param initialSeq the persisted §3 seq to resume from (glue loads it; random if
     *        state was lost — receivers resync per §5.1)
     */
    public MctakEngine(DatagramSink sink, EngineListener listener, EngineClock clock,
            Scheduler rawScheduler, AirtimeGovernor governor, DedupTables dedup,
            OutboundClassifier classifier, TransferEngine transfer, int channelIdx,
            int initialSeq) {
        this.sink = sink;
        this.listener = listener;
        this.clock = clock;
        this.governor = governor;
        this.dedup = dedup;
        this.classifier = classifier;
        this.transfer = transfer;
        this.channelIdx = channelIdx;
        this.seq = initialSeq & 0xFFFF;
        this.scheduler = lockWrap(rawScheduler);

        EngineCounter.Sink counters = new EngineCounter.Sink() {
            @Override
            public void increment(EngineCounter counter, int detail) {
                listener.onCounter(counter, detail);
            }
        };
        governor.init(this.clock, this.scheduler, sink, new GovernorEvents(), counters);
        governor.setChannel(channelIdx);
        governor.setTransferSource(transfer);
        dedup.init(counters);
        transfer.init(this.clock, this.scheduler, governor, this, new TransferEvents(), counters);
    }

    /** Every scheduled task acquires the engine lock first — the single-thread illusion. */
    private Scheduler lockWrap(final Scheduler raw) {
        return new Scheduler() {
            @Override
            public Pending schedule(final Runnable task, long delayMillis) {
                return raw.schedule(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (MctakEngine.this) {
                            task.run();
                        }
                    }
                }, delayMillis);
            }
        };
    }

    // ---- session lifecycle (forwarded by the glue from CompanionClient.Listener) ----

    /** Session READY: learn own identity and give the governor its radio params. */
    public synchronized void onReady(SelfInfo self) {
        this.selfSender = Wire.getSender(self.pubKey, 0);
        this.ready = true;
        governor.onRadioParams(self);
        governor.notifyTransferWork();
    }

    /**
     * Session down. Nothing is torn down: queues age out on their own lifetimes, the
     * sink refuses frames (which the governor must not charge), and transfers keep
     * their timers — a quick reconnect resumes mid-schedule.
     */
    public synchronized void onSessionDown() {
        this.ready = false;
    }

    /** Terminal: cancels all component timers. */
    public synchronized void shutdown() {
        ready = false;
        governor.shutdown();
        transfer.shutdown();
    }

    // ---- inbound (§3 parse order, §9 dedup order, kind dispatch) ----

    /** A channel datagram drained from the companion (CompanionClient.onChannelData). */
    public synchronized void onDatagram(ChannelDataRecv d) {
        if (!ready)
            return;
        long now = clock.nowMillis();
        if (d.channelIdx != channelIdx) {
            count(EngineCounter.RX_WRONG_CHANNEL);
            return;
        }
        if (d.dataType != Mctak.DATA_TYPE_DEV) { // §2 accept set (official value: add here)
            count(EngineCounter.RX_WRONG_DATA_TYPE);
            return;
        }
        Header h;
        try {
            h = Header.parse(d.data);
        } catch (MctakParseException e) {
            count(EngineCounter.forParse(e.reason));
            return;
        }
        if (h.sender == selfSender) {
            count(EngineCounter.RX_SELF_ECHO);
            return;
        }
        if (dedup.checkAndMarkSeen(h.sender, h.seq, now)) {
            count(EngineCounter.RX_SEEN_DUP);
            return;
        }
        dedup.noteTraffic(h.sender, now);
        dispatch(h, Header.body(d.data), now);
        maybeWhoUnknownSender(h.sender, now);
    }

    private void dispatch(Header h, byte[] body, long now) {
        if (h.enc() && h.kind != Mctak.KIND_FRAG) {
            if (body.length < 1 + MctakCrypto.ENC_NONCE_RAND_LEN + MctakCrypto.GCM_TAG_LEN) {
                count(EngineCounter.RX_MALFORMED);
                return;
            }
            int keyId = MctakCrypto.encKeyId(body);
            byte[] key = encKeys.get(keyId);
            if (key == null) {
                count(EngineCounter.RX_ENC_UNDECRYPTABLE, keyId);
                return;
            }
            try {
                body = MctakCrypto.openBody(key, h, body);
            } catch (MctakParseException e) {
                count(EngineCounter.forParse(e.reason), keyId);
                return;
            }
        }
        try {
            switch (h.kind) {
                case Mctak.KIND_PLI: {
                    Pli pli = Pli.decodeBody(body);
                    if (!dedup.acceptPli(h.sender, h.seq, now)) {
                        count(EngineCounter.RX_PLI_WINDOW_DROP);
                        return;
                    }
                    if (!dedup.senderEstablished(h.sender, now)) {
                        count(EngineCounter.RX_PLI_UNESTABLISHED); // §5.5: no marker yet
                        return;
                    }
                    listener.onInboundPli(h.sender, pli);
                    return;
                }
                case Mctak.KIND_GEOCHAT:
                    deliverChat(h.sender, GeoChat.decodeBody(body), now);
                    return;
                case Mctak.KIND_RECEIPT: {
                    Receipt r = Receipt.decodeBody(body);
                    if (!dedup.acceptReceipt(h.sender, r.msgId, r.rtype, now)) {
                        count(EngineCounter.RX_RECEIPT_DUP);
                        return;
                    }
                    listener.onInboundReceipt(h.sender, r);
                    return;
                }
                case Mctak.KIND_FRAG: {
                    Frag f = Frag.decodeBody(body); // size-locked: any other length throws
                    f.validate(h.enc());            // §6.2 gates, no state created
                    transfer.onFrag(h.sender, f, now);
                    return;
                }
                case Mctak.KIND_XFER_STATUS: {
                    XferStatus st = XferStatus.decodeBody(body);
                    if (st.origSender == selfSender)
                        transfer.onFeedback(h.sender, st, now);
                    else
                        transfer.onOverheard(h.sender, st, now);
                    return;
                }
                case Mctak.KIND_IDENT: {
                    Ident ident = Ident.decodeBody(body);
                    DedupTables.IdentUpdate upd = dedup.acceptIdent(h.sender, ident, now);
                    if (upd.uidConflict)
                        count(EngineCounter.RX_UID_CONFLICT);
                    listener.onInboundIdent(h.sender, ident, upd.resolvedUid, upd.replacedUid);
                    return;
                }
                case Mctak.KIND_WHO:
                    onWho(Who.decodeBody(body), now);
                    return;
                default:
                    // §4.1 unknown-kind rule: already in the seen-cache; count, ignore.
                    count(EngineCounter.RX_UNKNOWN_KIND);
            }
        } catch (MctakParseException e) {
            count(EngineCounter.forParse(e.reason));
        }
    }

    /** Chat delivery — one path for datagram chat and reassembled overflow (§5.2/§6.6). */
    private void deliverChat(int sender, GeoChat chat, long now) {
        if (!dedup.acceptChat(sender, chat.msgId, now)) {
            count(EngineCounter.RX_CHAT_DUP);
            return;
        }
        listener.onInboundChat(sender, chat);
        // §5.3: delivered receipt — scope 1 only, addressed recipient only, once.
        if (chat.scope == GeoChat.SCOPE_DIRECT && chat.dest == selfSender
                && dedup.shouldSendDeliveredReceipt(sender, chat.msgId, now)) {
            enqueueKind(PriorityClass.P0, Mctak.KIND_RECEIPT,
                    new Receipt(Receipt.RTYPE_DELIVERED, sender, chat.msgId).encodeBody(), null);
        }
    }

    /** §5.5 late-joiner rule: targeted WHO on the second datagram from an unknown sender. */
    private void maybeWhoUnknownSender(int sender, long now) {
        if (dedup.shouldWhoUnknownSender(sender, now))
            enqueueKind(PriorityClass.P2, Mctak.KIND_WHO, new Who(sender).encodeBody(), null);
    }

    // ---- §5.5 WHO responder (policy in DedupTables; scheduling here) ----

    private void onWho(Who who, long now) {
        boolean broadcast = who.target == Who.TARGET_ALL;
        if (!broadcast && who.target != selfSender)
            return; // aimed at someone else — normal traffic, no counter
        long delay = dedup.whoReplyDelayMillis(broadcast, now);
        if (delay < 0) {
            count(EngineCounter.TX_WHO_REPLY_SUPPRESSED);
            return;
        }
        scheduleWhoReply(delay);
    }

    private void scheduleWhoReply(long delayMillis) {
        scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                fireWhoReply(); // under the engine lock (lock-wrapped scheduler)
            }
        }, delayMillis);
    }

    private void fireWhoReply() {
        long now = clock.nowMillis();
        long gate = dedup.whoReplyGate(now);
        if (gate < 0) {
            count(EngineCounter.TX_WHO_REPLY_SUPPRESSED);
            return;
        }
        if (gate > 0) {
            scheduleWhoReply(gate);
            return;
        }
        if (!ready || selfIdent == null)
            return;
        Ident fresh = new Ident(clock.epochSeconds(), selfIdent.caps, selfIdent.appVer,
                selfIdent.teamRole, selfIdent.callsign, selfIdent.atakUid);
        if (enqueueKind(PriorityClass.P2, Mctak.KIND_IDENT, fresh.encodeBody(), null))
            dedup.noteIdentSent(now);
    }

    // ---- outbound ----

    /** Typed dispatch over one entry point; see {@link SendRequest} for the cases. */
    public synchronized SendResult send(SendRequest req) {
        if (!ready)
            return SendResult.rejected("engine not ready");
        long now = clock.nowMillis();
        switch (req.type) {
            case PLI: {
                // §8.3: PLI is never queued — refusal is a skip, the next beacon supersedes.
                if (enqueueKind(PriorityClass.P2, Mctak.KIND_PLI, req.pli.encodeBody(), req.tag))
                    return SendResult.queued();
                count(EngineCounter.TX_PLI_SKIPPED);
                return SendResult.skipped("airtime limit");
            }
            case CHAT: {
                byte[] body = req.chat.encodeBody();
                int wireLen = Mctak.HDR_LEN + body.length
                        + (encTxKeyId >= 0 ? Mctak.ENC_OVERHEAD : 0);
                if (wireLen <= Mctak.MAX_DATAGRAM) { // the single size authority (§1)
                    if (enqueueKind(PriorityClass.P1, Mctak.KIND_GEOCHAT, body, req.tag))
                        return SendResult.queued();
                    count(EngineCounter.TX_QUEUE_REFUSED, PriorityClass.P1.ordinal());
                    return SendResult.dropped("chat queue full");
                }
                // §5.2 overflow rule: same body rides the transfer path as content 3.
                DeflateCodec.Compressed c = DeflateCodec.compressForSend(body);
                int dest = req.chat.scope == GeoChat.SCOPE_DIRECT ? req.chat.dest : 0;
                return startTransfer(Mctak.CONTENT_CHAT_OVERFLOW, c.scheme, c.data,
                        PriorityClass.P3, dest, Mctak.OBJ_MAX, req.tag, now);
            }
            case RECEIPT: {
                if (req.receipt.rtype == Receipt.RTYPE_READ && !readReceipts)
                    return SendResult.dropped("read receipts disabled"); // §5.3 pref gate
                if (enqueueKind(PriorityClass.P0, Mctak.KIND_RECEIPT,
                        req.receipt.encodeBody(), req.tag))
                    return SendResult.queued();
                count(EngineCounter.TX_QUEUE_REFUSED, PriorityClass.P0.ordinal());
                return SendResult.dropped("P0 queue full");
            }
            case IDENT: {
                this.selfIdent = req.ident; // becomes the WHO-reply template
                if (enqueueKind(PriorityClass.P2, Mctak.KIND_IDENT,
                        req.ident.encodeBody(), req.tag)) {
                    dedup.noteIdentSent(now);
                    return SendResult.queued();
                }
                count(EngineCounter.TX_QUEUE_REFUSED, PriorityClass.P2.ordinal());
                return SendResult.dropped("P2 refused");
            }
            case WHO: {
                if (!dedup.allowWhoRequest(req.who.target, now)) {
                    count(EngineCounter.TX_WHO_LIMITED);
                    return SendResult.dropped("WHO rate limit");
                }
                if (enqueueKind(PriorityClass.P2, Mctak.KIND_WHO, req.who.encodeBody(), req.tag))
                    return SendResult.queued();
                count(EngineCounter.TX_QUEUE_REFUSED, PriorityClass.P2.ordinal());
                return SendResult.dropped("P2 refused");
            }
            case COT: {
                OutboundClassifier.Route route =
                        classifier.classify(req.cotType, req.cotUid, req.cotXml);
                if (route != OutboundClassifier.Route.TRANSFER_COT) {
                    count(EngineCounter.TX_CLASSIFIER_DROP);
                    return SendResult.dropped(route.name());
                }
                DeflateCodec.Compressed c = DeflateCodec.compressForSend(req.cotXml); // §7
                return startTransfer(Mctak.CONTENT_COT_XML, c.scheme, c.data,
                        PriorityClass.P3, 0, cotObjectCapBytes, req.tag, now);
            }
            default:
                return SendResult.rejected("unsupported request type " + req.type);
        }
    }

    // Convenience forms of send() for the glue.

    public SendResult sendPli(Pli pli) {
        return send(SendRequest.pli(pli));
    }

    public SendResult sendChat(GeoChat chat, Object tag) {
        return send(SendRequest.chat(chat, tag));
    }

    public SendResult sendReceipt(Receipt receipt) {
        return send(SendRequest.receipt(receipt));
    }

    public SendResult sendIdent(Ident ident) {
        return send(SendRequest.ident(ident));
    }

    public SendResult sendWho(int target) {
        return send(SendRequest.who(new Who(target)));
    }

    public SendResult sendCot(byte[] cotXml, String cotType, String cotUid, Object tag) {
        return send(SendRequest.cot(cotXml, cotType, cotUid, tag));
    }

    /** Manual re-send of a failed transfer (§6.4 step 6) — reuses its transfer_id. */
    public synchronized SendResult resendTransfer(int transferId) {
        if (!ready)
            return SendResult.rejected("engine not ready");
        if (transfer.resendOutbound(transferId, clock.nowMillis()))
            return SendResult.transfer(transferId, 0);
        return SendResult.rejected("unknown transfer " + transferId);
    }

    /**
     * Object build (§6.1: codec byte + CRC, or OBJENC via §11.3 keys) and FSM start.
     * {@code objectCap} is the sender-side policy cap measured on the object (§6.1).
     */
    private SendResult startTransfer(int contentType, int scheme, byte[] payload,
            PriorityClass priority, int chatDestOrZero, int objectCap, Object tag, long now) {
        boolean objEnc = encTxKeyId >= 0;
        int objLen = payload.length
                + (objEnc ? Mctak.OBJENC_OBJ_OVERHEAD : Mctak.PLAIN_OBJ_OVERHEAD);
        if (objLen > Math.min(objectCap, Mctak.OBJ_MAX)) {
            count(EngineCounter.TX_OBJECT_OVER_CAP);
            return SendResult.rejected("object " + objLen + " B over cap");
        }
        int transferId = transfer.allocateTransferId(now);
        byte[] object;
        if (objEnc) {
            byte[] nonce = new byte[MctakCrypto.OBJENC_NONCE_LEN];
            random.nextBytes(nonce);
            object = MctakCrypto.buildObjEnc(encKeys.get(encTxKeyId), encTxKeyId, selfSender,
                    transferId, scheme, 0, payload, nonce);
        } else {
            object = MctakObject.buildPlain(scheme, 0, payload);
        }
        int content = contentType | (objEnc ? Frag.FLAG_OBJENC : 0);
        transfer.startOutbound(transferId, content, object, priority, chatDestOrZero, tag, now);
        int k = FountainMath.kFor(object.length);
        return SendResult.transfer(transferId, governor.etaMillisForSymbols(FountainMath.r1(k)));
    }

    /** Stamp a header (sealing the body per §11.2 if ENC is on) and offer to the governor. */
    private boolean enqueueKind(PriorityClass priority, int kind, byte[] body, Object tag) {
        if (!ready)
            return false;
        boolean enc = encTxKeyId >= 0 && kind != Mctak.KIND_FRAG; // §11.2: never FRAG
        Header h = new Header(kind, selfSender, nextSeq(), enc);
        byte[] wireBody = body;
        if (enc) {
            byte[] nonceRand = new byte[MctakCrypto.ENC_NONCE_RAND_LEN];
            random.nextBytes(nonceRand);
            wireBody = MctakCrypto.sealBody(encKeys.get(encTxKeyId), encTxKeyId, h, body,
                    nonceRand);
        }
        return governor.enqueue(new OutboundDatagram(priority, kind, h.datagram(wireBody),
                clock.nowMillis(), tag));
    }

    // ---- HeaderSource (used by TransferEngine; same seq stream as everything else) ----

    @Override
    public synchronized Header nextHeader(int kind) {
        return new Header(kind, selfSender, nextSeq(), false);
    }

    private int nextSeq() {
        int s = seq;
        seq = (seq + 1) & 0xFFFF;
        return s;
    }

    // ---- prefs / config (all runtime-changeable) ----

    /** The one configured MCTAK channel (§2); non-matching inbound is counted + ignored. */
    public synchronized void setChannel(int channelIdx) {
        this.channelIdx = channelIdx;
        governor.setChannel(channelIdx);
    }

    /** §10 "PLI/chat only" pref → classifier. */
    public synchronized void setPliChatOnly(boolean enabled) {
        classifier.setPliChatOnly(enabled);
    }

    /** The self marker's CoT uid → classifier (DROP_SELF_MARKER). */
    public synchronized void setSelfMarkerUid(String uid) {
        classifier.setSelfMarkerUid(uid);
    }

    /** §6.1 CoT object cap pref (default 4096; UX should warn above 8192). */
    public synchronized void setCotObjectCapBytes(int bytes) {
        this.cotObjectCapBytes = bytes;
    }

    /** §5.3 read-receipts pref (default false). */
    public synchronized void setReadReceipts(boolean enabled) {
        this.readReceipts = enabled;
    }

    /** §8.2 duty-rate pref override → governor; ≤ 0 restores automatic. */
    public synchronized void setDutyOverride(double dutyFraction) {
        governor.setDutyOverride(dutyFraction);
    }

    /** Install a §11.3-derived key for a key_id (receive always; send per setEncSend). */
    public synchronized void setEncKey(int keyId, byte[] key) {
        encKeys.put(keyId, key);
    }

    /** Enable ENC/OBJENC on sends with this key_id (§11.2/§6.1), or −1 to disable. */
    public synchronized void setEncSend(int keyId) {
        if (keyId >= 0 && !encKeys.containsKey(keyId))
            throw new IllegalArgumentException("no key installed for key_id " + keyId);
        this.encTxKeyId = keyId;
    }

    /** The WHO-reply IDENT template, without sending (also set by any sendIdent). */
    public synchronized void setSelfIdent(Ident ident) {
        this.selfIdent = ident;
    }

    // ---- queries for the glue ----

    /** The §3 seq to persist (glue stores it and passes it back as initialSeq). */
    public synchronized int currentSeq() {
        return seq;
    }

    /** Own sender u32 once ready, else 0. */
    public synchronized int selfSender() {
        return selfSender;
    }

    public synchronized boolean isReady() {
        return ready;
    }

    /** Resolved CoT uid for a sender (§5.4 re-key rules applied; never null). */
    public synchronized String uidFor(int sender) {
        return dedup.uidFor(sender, clock.nowMillis());
    }

    /** Sender bound to an atak_uid (for direct-chat addressing), or null. */
    public synchronized Integer senderForUid(String atakUid) {
        return dedup.senderForUid(atakUid, clock.nowMillis());
    }

    /** Cached IDENT for a sender, or null. */
    public synchronized Ident identFor(int sender) {
        return dedup.identFor(sender, clock.nowMillis());
    }

    /** Governor bucket fill fraction, for the congestion/diagnostics UI. */
    public synchronized double bucketFraction() {
        return governor.bucketFraction();
    }

    // ---- component event adapters (invoked under the engine lock) ----

    private final class GovernorEvents implements AirtimeGovernor.Listener {
        @Override
        public void onExpired(OutboundDatagram d) {
            count(EngineCounter.TX_QUEUE_EXPIRED, d.priority.ordinal());
            listener.onSendExpired(d.priority, d.kind, d.tag);
        }

        @Override
        public void onCongestion(boolean active) {
            listener.onCongestion(active);
        }
    }

    private final class TransferEvents implements TransferEngine.Events {
        @Override
        public void onObjectComplete(int sender, int transferId, int content, byte[] object) {
            long now = clock.nowMillis();
            int contentType = content & Frag.CONTENT_TYPE_MASK;
            try {
                MctakObject obj;
                if ((content & Frag.FLAG_OBJENC) != 0) {
                    int keyId = MctakCrypto.objEncKeyId(object);
                    byte[] key = encKeys.get(keyId);
                    if (key == null) {
                        count(EngineCounter.RX_ENC_UNDECRYPTABLE, keyId);
                        return;
                    }
                    obj = MctakCrypto.openObjEnc(key, sender, transferId, object);
                } else {
                    obj = MctakObject.parsePlain(object);
                }
                byte[] payload = DeflateCodec.decodePayload(obj, EngineParams.INFLATE_MAX_BYTES);
                if (contentType == Mctak.CONTENT_CHAT_OVERFLOW)
                    deliverChat(sender, GeoChat.decodeBody(payload), now); // §6.6 content 3
                else
                    listener.onInboundObject(contentType, payload, sender);
            } catch (MctakParseException e) {
                count(EngineCounter.forParse(e.reason));
            }
        }

        @Override
        public void onOutboundDelivered(int transferId, Object tag) {
            listener.onTransferDelivered(transferId, tag);
        }

        @Override
        public void onOutboundFailed(int transferId, Object tag, String reason) {
            count(EngineCounter.TX_TRANSFER_ABORTED);
            listener.onTransferFailed(true, selfSender, transferId, tag, reason);
        }

        @Override
        public void onInboundFailed(int sender, int transferId, String reason) {
            listener.onTransferFailed(false, sender, transferId, null, reason);
        }

        @Override
        public void onProgress(boolean outbound, int sender, int transferId, int have,
                int goal, long etaMillis) {
            listener.onTransferProgress(outbound, sender, transferId, have, goal, etaMillis);
        }
    }

    private void count(EngineCounter counter) {
        count(counter, 0);
    }

    private void count(EngineCounter counter, int detail) {
        listener.onCounter(counter, detail);
    }
}
