# MeshCore packet & routing layer (what the bridge must respect)

Source: `meshcore-dev/MeshCore` @ `a3a1aa5`. The plugin never touches this layer directly —
the companion radio does — but its limits and semantics shape the bridge design.

## Packet structure (`src/Packet.h`, `src/MeshCore.h`)

- `header` (u8): 2-bit route type | 4-bit payload type | 2-bit payload version.
- `path[64]` (`MAX_PATH_SIZE`): grows one hash byte per hop in flood mode; supplied up-front
  for direct routing.
- `payload[184]` (`MAX_PACKET_PAYLOAD`) — on-air ceiling; the companion-protocol app payload
  ceiling (167 B) is lower and is the binding one for us.
- Route types: `TRANSPORT_FLOOD` 0, `FLOOD` 1, `DIRECT` 2, `TRANSPORT_DIRECT` 3
  ("transport" variants add 2×u16 transport codes for region scoping).

## Payload types

| Type | # | Relevance to bridge |
|---|---|---|
| `REQ`/`RESPONSE` | 0/1 | binary req/resp between contacts (telemetry path) |
| `TXT_MSG` | 2 | direct chat; encrypted per-contact (ECDH), MAC'd, ack'd |
| `ACK` | 3 | ack CRCs for direct sends |
| `ADVERT` | 4 | identity+position beacons → feeds contact list (map markers) |
| `GRP_TXT` | 5 | channel chat: `"name: msg"`, channel-PSK encrypted, unverified |
| **`GRP_DATA`** | 6 | **channel datagram with u16 `data_type` — our CoT carrier** |
| `PATH` | 8 | route discovery returns |
| `MULTIPART` | 0x0A | currently ACK-bundling only (`Mesh.cpp:283`), NOT general fragmentation |
| `RAW_CUSTOM` | 0x0F | app-defined raw packets (custom crypto); needs firmware-side handling |

## Routing behavior

- **Flood**: every node rebroadcasts unseen packets (dedup via seen-tables), path accumulates
  hop hashes. Default for channel traffic and when no route is known.
- **Direct**: source-routed via known path (from a prior flood exchange or `PATH` discovery);
  cheaper airtime, used automatically for contacts with `out_path_len != 0xFF`.
- Channel (group) traffic we send is **flood** unless we supply an explicit path per datagram
  (`CMD_SEND_CHANNEL_DATA` accepts one — potential future optimization for repeater-backboned
  deployments).

## Radio / airtime

- Default presets ~1.5–2 kbps effective PHY (SF8/62.5 kHz root `platformio.ini`; companion
  default SF10/250 kHz `MyMesh.h:42-46`). A full packet ≈ 1 s airtime; every flood hop re-spends it.
- Regulatory duty cycle (EU 868: 1–10%) is the hard budget. The bridge needs a token-bucket
  airtime governor, per-CoT-type rate limits, and drop-with-feedback behavior — not best-effort
  flooding.

## Trust model notes

- Direct messages: per-contact ECDH encryption + MAC, sender-authenticated, ack'd.
- Channel traffic (incl. `GRP_DATA`): symmetric channel PSK, no sender authentication, no acks.
  A TAK channel's integrity = secrecy of its PSK. v1 ships with this model (parity with
  Meshtastic channels); sender identity goes in our inner header, unauthenticated.
