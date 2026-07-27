# Meshtastic ATAK plugin — outbound CoT pipeline (prior art)

Source: `meshtastic/ATAK-Plugin` @ `784530f`. Companion doc to plugin-architecture.md.

## The CoT tap (correction to earlier assumption)

- **Primary: `CommsMapComponent.getInstance().registerPreSendProcessor(this)`**
  (`MeshtasticMapComponent.java:256`). Every CoT event ATAK is about to send arrives at
  `processCotEvent(CotEvent, String[])`. This is the proven hook for map→mesh — not
  `CotServiceRemote`.
- Secondary (off by default, pref `plugin_meshtastic_from_server`): `CotServiceRemote` +
  `CotEventListener` relays TAK-server traffic onto the mesh — gateway mode only.

## Dispatch table (`processCotEvent`, MeshtasticMapComponent.java:350-448)

1. Drop if `detail/__meshtastic` present (loop guard) — and strip marker from the MapItem so
   later local edits still forward.
2. Drop if mesh service disconnected, or a fountain transfer is in flight.
3. If extra-encryption pref: whole event → zlib → AES-GCM → port 257 (bypasses protobuf paths).
4. Route: self-marker UID → PLI · "All Chat Rooms" UID → group chat · `b-t-f` → DM ·
   `b-t-f-d`/`b-t-f-r` → receipts · else → generic CoT (unless "PLI/chat only" pref).

## Self-PLI handling

- Position read live from `MapView.getSelfMarker().getPoint()` at encode time, not from the
  CoT event; callsign/team/role/battery/course/speed parsed from event detail XML.
- Rate limit: on by default, **default 300 s**, choices 30/60/300/600/1200/1800 s. Timer updates
  only after successful send. Separately, a pref rewrites ATAK's own location-reporting rate
  (`locationReportingStrategy=Constant`) to throttle at the source. Copy both ideas.

## Sends and addressing

- Almost everything is **broadcast** (`DataPacket.ID_BROADCAST`); DMs to ATAK peers are also
  broadcast on port 72 (a TODO admits unicast "doesn't work"). Receipts likewise broadcast.
- Group chat is **dual-sent**: TAKPacket on port 72 + plain text on TEXT_MESSAGE_APP (port 1)
  so vanilla Meshtastic app users see it. Nice interop touch — MeshCore analog: also send a
  normal channel text message so MeshCore app users see TAK chat.
- hopLimit: pref, default 3, clamped ≤ 8. wantAck: pref, default false; forced false for
  fountain (own ACKs) and audio.

## Size gates — including a bug to not replicate

- `MeshServiceManager.sendToMesh` silently drops payloads > **231 B** ("app rejects 233").
- Generic path branches at `< 233` → single packet, else fountain. **Payloads of 231-232 B
  fall between the two gates and are silently dropped** (branch says "small", guard says "too
  big"). Lesson: single authoritative MTU constant, and never silently drop — surface to UX.
- TAKPacket paths have no size check at all before the 231 B guard (long chat = silent drop).
- Fountain cap: 64 KB, K ≤ 255 blocks of 214 B.

## Threading / queueing

- Generic/encrypted sends on an unbounded cached thread pool; PLI/chat synchronous on caller
  thread; no bounded queue, fire-and-forget AIDL `send()`. The only pacing anywhere is the
  fountain inter-packet delay (modem-preset-derived). Our airtime governor must be central,
  not per-path like this.

## Service glue (analog of our BLE layer)

`MeshServiceManager` binds `com.geeksville.mesh` AIDL `IMeshService`; 30 s health-check timer
pings and rebinds on failure. Our equivalent owns the BLE GATT connection with the same
watchdog/reconnect duty, plus the MeshCore session handshake (DEVICE_QUERY/APP_START) and
offline-queue drain on reconnect.
