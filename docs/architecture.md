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

## Roadmap — v1 milestones (2026-07-27)

Build order chosen so each milestone is independently testable and everything downstream plugs
into the one before it:

- [x] **M1 — MCTAK codec + golden fixtures.** Pure-JVM (Java 8, zero Android deps)
      implementation of docs/payload-spec.md: header, all kinds, fountain code, compression,
      ENC/OBJENC. Golden fixtures (§13.2) generated from it; spec leaves draft when they pass.
      Unit-tested without hardware or a device.
      *(Done 2026-07-27: `app/src/main/java/com/atakmap/android/meshcore/mctak/`, 41 tests,
      fixtures in `docs/payload-spec-fixtures/` enforced by `FixtureVerifyTest`.)*
- [x] **M2 — BLE companion-protocol client.** The transport layer per
      docs/protocol-notes.md: Nordic UART GATT, 176 B framing, connect/bond, `SELF_INFO`,
      `CMD_SEND_CHANNEL_DATA` / `RESP_CODE_CHANNEL_DATA_RECV`, offline-queue drain.
      Abstracted so USB serial can follow post-v1.
      *(Done 2026-07-27: `companion/` pure-JVM core + `companion/ble/` Android transport,
      31 new tests. Bluetooth/location permissions are inherited from the ATAK host process —
      no plugin manifest entries needed. Known firmware interop limit: ESP32 companions cap
      ATT MTU at 176, so device→phone frames of 174–176 B are truncated on air — max-payload
      inbound channel datagrams (≥165 B MCTAK datagram) are affected on ESP32 only; nRF52
      (MTU 247) is clean. Track upstream; consider capping inbound-sensitive payloads or
      preferring nRF52 for dev testing.)*
- [ ] **M3 — CoT tap + runtime glue.** `registerPreSendProcessor()` outbound, internal
      dispatcher inbound, `<__meshcore/>` loop guard, outbound classification (§10), dedup
      tables (§9), airtime governor + priority queues (§8), transfer FSM (§6.4), prefs UI.
- [ ] **M4 — On-air testing.** Two companion devices (bench), then field: PLI both ways,
      direct chat + receipt, 4 KiB CoT at real loss, governor pacing/ETA — the §13.3 smoke
      test, minus the second independent implementation.

Post-v1 candidates live in their own section above; changelog policy: git history is the
changelog until the first tagged release, then CHANGELOG.md starts.

## Open questions

- [x] SDK pin: **ATAK-CIV 5.6.0** (tak.gov, account required). Originally pinned to 4.6.0.5,
      the newest 4.x on public GitHub; the 5.x port replaced the deleted `transapps` layer with
      the `gov.tak.api.plugin.IPlugin` model and every functional class compiled unchanged. The
      floor is 5.6 because tak.gov retail goes no further back, and ATAK's loader is a
      *minimum*-version gate, so one artifact covers 5.6 and newer.
      See docs/reference/atak/plugin-anatomy.md and docs/DEVELOPING.md.
- [x] Wire format: **docs/payload-spec.md (MCTAK v0.1 draft)** — 10 B common header,
      kind registry, 28 B PLI, GeoChat + gated receipts, systematic LT fountain
      (S=149, K≤220, m*-calibrated schedule), raw-DEFLATE with reserved dictionary/zstd
      schemes, normative airtime governor, dedup/loop rules, IDENT/WHO identity kinds.
      Draft until golden fixtures (§13.2) are generated during implementation.
- [x] Golden fixture files (`datagrams/*.hex`, CDF vectors) — generated 2026-07-27 into
      `docs/payload-spec-fixtures/` by `FixtureGen` and byte-verified against the reference
      implementation on every test run; spec v0.1 promoted draft → normative. Caveat: fixtures
      come from a single implementation until the §13.3 interop smoke test runs.
