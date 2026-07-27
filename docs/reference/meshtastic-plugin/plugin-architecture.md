# Meshtastic ATAK plugin — architecture notes (prior art)

Source: `meshtastic/ATAK-Plugin` @ `784530f` (2026-06-04). File:line cites refer to that checkout
(`upstream/ATAK-Plugin/`). GPL-3.0.

**Reality check vs the proto docs:** `TAKPacketV2` (zstd + dictionaries) is defined in
`meshtastic/protobufs` but is NOT implemented in this Android plugin — no zstd, no dictionary,
no flags byte anywhere in the repo. What actually ships: `TAKPacket` v1 protobuf on port 72 for
PLI/GeoChat, and zlib-compressed raw CoT XML on port 257 for everything else. Inbound
`TAKPacket.is_compressed == true` is dropped outright (`MeshtasticReceiver.java:984-987`).

## Two-port design

- **Port 72 (`ATAK_PLUGIN`)**: `TAKPacket` protobuf — PLI + GeoChat (+ receipts as `"ACK:D:<id>"`
  / `"ACK:R:<id>"` text smuggled in chat, mapped to `b-t-f-d`/`b-t-f-r` CoT). Chat message IDs
  are smuggled inside `device_callsign` as `"<callsign>|<msgId>"` (`CotEventProcessor.java:270-322`).
- **Port 257 (`ATAK_FORWARDER`)**: everything else, demuxed by leading byte
  (`MeshtasticReceiver.java:864-977`):
  `0xC2` codec2 audio · `"FTN"` fountain block · `"MFT"` file-transfer-complete signal ·
  `0xEE` app-layer-encrypted · else zlib/deflate/plain CoT XML.

## Generic CoT path (their "full CoT forwarding")

Outbound: CoT XML → zlib → if < **233 bytes** send as one DataPacket on port 257, else fountain-
chunk (`MeshtasticMapComponent.java:752-822`). Optional extra encryption (below) inserts
AES-GCM between zlib and send. Inbound reverses; reconstructed events are injected via
`CotMapComponent.getInternalDispatcher().dispatch()` (+ external dispatcher only when the
"server gateway" pref is on).

## Loop prevention & dedup (important — they have NO packet-ID cache)

- Every mesh-received CoT gets an empty `<__meshtastic/>` detail child before injection; the
  outbound tap drops any event carrying it (`MeshtasticMapComponent.java:356-367`). Simple and
  effective — we should replicate (`<__meshcore/>`).
- Self-echo dropped by node ID; text messages from known ATAK nodes dropped to avoid
  double-render. Fountain layer dedups by per-transfer seed set.
- messageId-based chat dedup exists but is commented out — duplicate flood deliveries of the
  same chat can double-render. A real seen-cache is a cheap improvement for us.

## Fountain coding (LT / Luby Transform) — their fragmentation answer

- Block: `"FTN"`(3) + transferId(3) + seed(2) + K(1) + totalLen(2) BE header, then ≤ **214 B**
  symbol (`FountainPacket.java`). ACK frame (19 B): COMPLETE / NEED_MORE + received/needed counts
  + 8-byte SHA-256 prefix.
- Robust Soliton degree distribution (c=0.1, δ=0.5); deterministic per-block seeds
  (`transferId*31337 + i*7919`); block 0 forced degree-1 to bootstrap the peeling decoder.
- Adaptive overhead: K≤10 → +50%, K≤50 → +25%, else +15%. Retries: 3; on timeout resend
  `max(5, K/5)` blocks; receiver sends COMPLETE twice. Inter-packet pacing derived from the
  modem preset's per-packet airtime (100 ms–6.4 s table, `FountainChunkManager.java:50-58`).
- Rationale for us: rateless coding needs **no per-fragment ACK/retransmit** over a lossy flood
  mesh — any K-of-N symbols reconstruct. Strong candidate for our generic-CoT path, with
  MeshCore-adjusted symbol size (≤167 B minus our header) and airtime-governor pacing.
- Cap: 64 KB per transfer; K ≤ 255.

## Voice over the mesh (their actual implementation)

Two separate features:
1. **PTT audio (codec2)**: hardcoded 700C (700 bps, 4-byte/40 ms frames, 8 kHz mono). Frames
   batched 4–12 per packet (≤ 500 ms latency budget), sent as `0xC2` + frames on port 257 with
   **`hopLimit = 0`** (single RF hop only!), no ack, no fountain, no encryption beyond channel
   PSK. Receiver streams into AudioTrack. arm64-only native lib.
2. **"Voice memo" = Vosk STT**: on-device speech-to-text (bundled en-us model, ~50 MB), sends
   the *transcript* as a normal text message.
Lesson: even Meshtastic caps live audio at zero hops — reinforces our assessment that voice
clips over MeshCore must be short, capped, and async (or transcript-based like Vosk).

## Optional app-layer encryption

`[0xEE][12 B IV][AES-256-GCM ciphertext+16 B tag]`, key = bare SHA-256 of a user PSK string
(no KDF/salt — weak against offline guessing; do better if we add this). Applied CoT-wide it
bypasses the port-72 protobuf path entirely (PLI/chat also go as encrypted XML).

## Misc worth copying

- Channel filter pref so the plugin only listens on a designated Meshtastic channel.
- `hopLimit` pref for forwarded traffic.
- Mission Package (file) transfer rides the same fountain machinery (`TRANSFER_TYPE_FILE`,
  always chunked, "MFT" completion sentinel unicast back; 2-min timeout).
- iOS interop quirk: transfer-type bytes have ASCII aliases ('0'/'1') and deflate variant
  differences — cross-platform wire discipline needs explicit test fixtures.
