# Architecture (draft)

Living document. Everything here is provisional until the upstream sources are ingested and the
open questions at the bottom are settled.

## Components

### 1. ATAK plugin shell (`app/`)

Standard ATAK-CIV plugin structure, taken from the official plugin template shipped with the SDK:

- **Lifecycle** class — plugin entry point, registers the MapComponent.
- **MapComponent** — wires up receivers, services, and the settings UI (DropDown pane).
- Built with the `atak-gradle-takdev` Gradle plugin against a pinned ATAK-CIV SDK version.
- Plugin APK must be signed; ATAK-CIV loads plugins whose signing cert is trusted by the build
  it was compiled against.

### 2. MeshCore transport layer

MeshCore companion devices speak a frame-based **companion protocol** over:

- **BLE** (Nordic UART-style service), and/or
- **USB serial** (CDC-ACM).

Unlike Meshtastic — whose ATAK plugin delegates radio I/O to the Meshtastic Android app over an
AIDL/IPC service — MeshCore's Android app (as currently understood) exposes no public IPC API.
So this plugin implements the companion protocol client itself. Consequences:

- The plugin owns the BLE/serial connection; the MeshCore phone app cannot be connected to the
  same radio at the same time (BLE is single-central per peripheral in practice).
- We must track companion protocol changes across MeshCore firmware releases.

To be confirmed against MeshCore sources: frame format, command/response opcodes, contact/channel
model, message send/receive flow, ack semantics, MTU/fragmentation behavior.

### 3. Bridging layer (CoT ⇄ mesh payload)

CoT XML is far too large for LoRa airtime budgets. Plan:

- Define a compact binary payload for PLI (lat/lon/alt, callsign, team/role, timestamp) and
  chat — informed by how the Meshtastic ATAK plugin packs its `TAKPacket` protobuf.
- On receive: reconstruct CoT events and inject into ATAK; on send: subscribe to outgoing
  PLI/chat, encode, and hand to the transport layer.
- Rate limiting / dedup so the mesh isn't flooded by ATAK's default reporting rates.

## Interop question (open)

Two possible on-air strategies:

1. **MeshCore-native:** payloads ride as ordinary MeshCore messages on a dedicated channel.
   Coexists cleanly with the rest of a MeshCore mesh; non-TAK MeshCore users see (or filter)
   the traffic per channel rules.
2. **Opaque app payload:** if MeshCore supports application-specific payload types, use one.
   Cleaner separation, needs firmware cooperation.

Decision deferred until the MeshCore protocol sources are reviewed.

## Decisions (2026-07-27)

- **v1 scope: full CoT forwarding.** Not just PLI/chat — arbitrary CoT events cross the mesh.
  Implementation will be tiered like ATAK-Forwarder: hand-packed compact codecs for the
  high-frequency types (PLI, GeoChat, common markers), and a generic path (compressed CoT +
  fragmentation/reassembly across LoRa frames) for everything else. The generic path is the hard
  part: airtime budgeting, fragment loss handling, and per-type rate limiting are first-class
  design concerns, not afterthoughts.
- **Transport: BLE first.** Companion protocol over BLE; transport abstracted so USB serial can
  follow.
- **License: GPL-3.0** — lets us freely study and derive from the (GPL) Meshtastic ATAK plugin.
- **ATAK baseline: 4.x SDK** for broad compatibility with fielded ATAK builds. Pin the exact
  4.x release once the ATAK sources are ingested; avoid 5.x-only APIs.

## Post-v1 candidates

- **Async voice clips (PTT recordings).** Real-time voice is physically infeasible over MeshCore
  (~1.5–2 kbps PHY, flood routing, duty-cycle caps), but short Codec2-encoded clips (~440 bytes
  for 5 s at 700 bps ≈ 3 packets) can ride the same fragmentation layer as generic CoT. Requires
  hard caps (clip length, rate limit) to protect airtime. Design the fragment layer so a clip is
  just another payload type.

## Answered (from MeshCore @ a3a1aa5 — see docs/protocol-notes.md)

- **App payload path: yes.** `CMD_SEND_CHANNEL_DATA` (v8+) carries opaque datagrams with a
  16-bit app `data_type` on a group channel (≤ 167 B each; `PAYLOAD_TYPE_GRP_DATA` on-air).
  Develop under `DATA_TYPE_DEV` (0xFFFF); request an official TAK allocation before release.
- **Integration surface:** the companion protocol *is* the surface — BLE Nordic UART service,
  one 176 B frame per GATT write/notify, static-PIN bonding. The plugin owns the radio
  connection; framing/opcodes fully documented in protocol-notes.md.
- **Native fragmentation: none usable.** `PAYLOAD_TYPE_MULTIPART` is ACK-bundling only; our
  fragment header lives inside the datagram payload, app-layer.

## Design inputs from the Meshtastic plugin (see docs/reference/meshtastic-plugin/)

- **CoT tap:** `CommsMapComponent.registerPreSendProcessor()` for map→mesh;
  `CotMapComponent.getInternalDispatcher().dispatch()` for mesh→map; `<__meshcore/>` detail
  marker as the loop guard (their `__meshtastic` pattern).
- **Schema:** adapt the TAKPacketV2 typed-variant schema (implicit PLI, ~14 typed codecs,
  raw-detail fallback) — spec-only upstream on Android, but well designed and GPL-compatible.
- **Fragmentation:** LT fountain codes (Robust Soliton) à la their FountainCodec, resized to
  MeshCore's 167 B datagrams minus our inner header — rateless fits lossy flood meshes far
  better than ARQ fragments.
- **Their mistakes to avoid:** dual size-gates that silently drop 231-232 B payloads; no
  central airtime governor (only per-transfer pacing); chat dedup commented out; PSK key
  derivation without KDF; unbounded send threadpool.
- **PLI cadence:** rate-limit self-PLI (default 300 s) *and* turn down ATAK's own reporting rate.

## Open questions

- [x] SDK pin: **ATAK-CIV 4.6.0.5** (newest 4.x on public GitHub; API window 4.6.x).
      See docs/reference/atak/plugin-anatomy.md.
- [ ] Inner payload header layout: magic/version, sender ID (MeshCore channel data has no sender
      field), payload kind, fountain-transfer fields — to be specified before first code.
- [ ] Fountain parameters for 167 B frames: symbol size after header, K cap, overhead schedule,
      ACK strategy (MeshCore group data has no acks — COMPLETE signal must be our own datagram).
- [ ] Airtime governor parameters (token bucket sized to regional duty-cycle limits; MeshCore
      exposes freq/bw/sf/cr in SELF_INFO to derive per-packet airtime).
- [ ] Compression: zlib vs zstd-with-trained-dictionary — benchmark on real CoT fixtures.
