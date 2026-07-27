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

## Open questions

- [ ] Exact 4.x SDK release to pin (and resulting min/max ATAK version window).
- [ ] MeshCore companion protocol: exact framing, and does firmware offer a raw/app payload path?
- [ ] Does the MeshCore Android app expose *any* integration surface (intents, content provider)
      worth using instead of direct radio ownership?
- [ ] Fragmentation design for the generic CoT path: max fragments per event, reassembly timeout,
      retransmit strategy (if any), and a hard size cap above which events are dropped with UX
      feedback rather than flooding the mesh.
