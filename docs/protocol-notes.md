# MeshCore companion protocol — reverse-engineering notes

Source of truth: `meshcore-dev/MeshCore` @ `a3a1aa5` (2026-07-19), firmware `v1.16.0`,
companion protocol version **13** (`FIRMWARE_VER_CODE`, `examples/companion_radio/MyMesh.h:8`).
All numbers little-endian unless noted. File references are relative to the MeshCore repo
(local checkout: `upstream/MeshCore/`).

The companion protocol is what the phone app speaks to a MeshCore "companion radio" over BLE or
USB serial. It is implemented in `examples/companion_radio/MyMesh.cpp` (the entire command
dispatcher is `handleCmdFrame()`). This is the interface our ATAK plugin implements as a client.

## 1. Transport framing

Frames are ≤ **176 bytes** (`MAX_FRAME_SIZE`, `src/helpers/BaseSerialInterface.h:5`).

### BLE (v1 target)

- Standard **Nordic UART Service** (`src/helpers/esp32/SerialBLEInterface.cpp:7-9`):
  - Service `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`
  - RX characteristic `6E400002-…` (phone **writes** command frames)
  - TX characteristic `6E400003-…` (device **notifies** response/push frames)
- **One frame per GATT write / notify** — no length prefix or delimiter at the BLE layer
  (`onWrite()` treats each write as a complete frame). Device requests MTU = 176.
- Pairing: **static PIN**, Secure Connections + MITM bonding
  (`sec.setStaticPIN(pin_code)`, `SerialBLEInterface.cpp:32-33`). PIN is in device prefs and is
  echoed in the `DEVICE_INFO` response. Settable via `CMD_SET_DEVICE_PIN` (37).
- Advertised name: configurable prefix + node name (or MAC).

### USB serial (later)

3-byte header then body (`src/helpers/ArduinoSerialInterface.cpp`):
- phone → device: `'<'` + `len` (u16 LE) + body
- device → phone: `'>'` + `len` (u16 LE) + body
Parser scans for the header byte; frames over 176 B are truncated.

## 2. Frame model

First byte of every frame is a code:

- **Commands** (phone → device): `CMD_*` 1–65
- **Responses** (device → phone, solicited): `RESP_CODE_*` 0–28
- **Pushes** (device → phone, unsolicited): `PUSH_CODE_*` 0x80–0x90

Opcode tables: `MyMesh.cpp:6-135`. Highlights (full list in the source):

| Command | # | Notes |
|---|---|---|
| `CMD_DEVICE_QUERY` | 22 | first frame after connect; carries app's protocol version |
| `CMD_APP_START` | 1 | starts session; returns `SELF_INFO` |
| `CMD_SEND_TXT_MSG` | 2 | direct text to a contact |
| `CMD_SEND_CHANNEL_TXT_MSG` | 3 | text to a group channel |
| `CMD_GET_CONTACTS` | 4 | iterator, optional `since` filter |
| `CMD_SYNC_NEXT_MESSAGE` | 10 | drain device's offline message queue |
| `CMD_SET_ADVERT_LATLON` | 14 | set node position (i32 lat/lon ×1e6) |
| `CMD_SEND_SELF_ADVERT` | 7 | broadcast advert (flood or zero-hop) |
| `CMD_GET_CHANNEL` / `CMD_SET_CHANNEL` | 31/32 | channel config (name + PSK) |
| **`CMD_SEND_CHANNEL_DATA`** | 62 | **v8+, opaque datagram + `data_type` — our CoT path** |
| `CMD_SEND_RAW_DATA` | 25 | raw payload, direct-routed only (flood unsupported) |
| `CMD_SEND_RAW_PACKET` | 65 | inject raw on-air packet |
| `CMD_SEND_BINARY_REQ` | 50 | binary request/response to a contact (telemetry etc.) |

Error frame: `RESP_CODE_ERR` (1) + error byte (`ERR_CODE_*`: 1 unsupported, 2 not found,
3 table full, 4 bad state, 5 file I/O, 6 illegal arg).

## 3. Session establishment

1. App sends `CMD_DEVICE_QUERY` = `{22, app_target_ver}`. Device stores the app's protocol
   version (gates v3/v7/v8/v9/v10 format differences) and replies `RESP_CODE_DEVICE_INFO` (13):
   `{code, fw_ver_code, max_contacts/2, max_channels, ble_pin u32, build_date[12],
   manufacturer[40], fw_version[20], client_repeat, path_hash_mode}` (`MyMesh.cpp:1009-1028`).
2. App sends `CMD_APP_START` = `{1, reserved[7], app_name…}` → `RESP_CODE_SELF_INFO` (5):
   `{code, adv_type, tx_power_dbm, max_tx_power, pub_key[32], lat i32×1e6, lon i32×1e6,
   multi_acks, advert_loc_policy, telemetry_modes, manual_add_contacts, freq_khz u32,
   bw_hz u32, sf, cr, node_name…}` (`MyMesh.cpp:1029-1070`).

Our plugin should target protocol ver ≥ 8 (needs `CMD_SEND_CHANNEL_DATA`) and verify
`fw_ver_code ≥ 8` at connect, degrading gracefully (text-only mode) below that.

## 4. Receiving: offline queue + tickle

The device queues inbound app-bound frames (messages, channel data) in an offline queue. When
connected, it pushes a 1-byte `PUSH_CODE_MSG_WAITING` (0x83) "tickle"; the app then repeatedly
sends `CMD_SYNC_NEXT_MESSAGE` (10) and receives one queued frame per request until
`RESP_CODE_NO_MORE_MESSAGES` (10) (`MyMesh.cpp:1354-1364`). Queued frame types:

- `RESP_CODE_CONTACT_MSG_RECV_V3` (16): direct message
- `RESP_CODE_CHANNEL_MSG_RECV_V3` (17): `{code, snr×4, rsv, rsv, channel_idx,
  path_len (0xFF = direct), TXT_TYPE_PLAIN, sender_timestamp u32, "name: text"…}`
  (`MyMesh.cpp:542-567`)
- `RESP_CODE_CHANNEL_DATA_RECV` (27): see §5

Caveat: queued frames are encoded with the `app_target_ver` the device had **when the message
arrived**, and that is 0 from boot until the first `CMD_DEVICE_QUERY` (`MyMesh.cpp:861`). So a
drain can also return the legacy layouts `RESP_CODE_CONTACT_MSG_RECV` (7) /
`RESP_CODE_CHANNEL_MSG_RECV` (8) (`MyMesh.cpp:432-439,545-552`) for messages that arrived
before we connected. A client must at least skip these without stalling the sync loop.

Other key pushes:

- `PUSH_CODE_NEW_ADVERT` (0x8A): advert from a **previously unknown** contact — carries the
  full contact record incl. position (`writeContactRespFrame`, `MyMesh.cpp:350-352`).
- `PUSH_CODE_ADVERT` (0x80): advert from an **already-known** contact — only
  `{code, pub_key[32]}`, NOT the contact record (`MyMesh.cpp:353-357`); fetch the updated
  record with `CMD_GET_CONTACT_BY_KEY` (30). Fires for every advert heard, so it is frequent.
- `PUSH_CODE_PATH_UPDATED` (0x81): `{code, pub_key[32]}` (`MyMesh.cpp:403-409`).
- `PUSH_CODE_SEND_CONFIRMED` (0x82): ACK arrived, `{code, ack_crc u32, round_trip_millis u32}`.
- `PUSH_CODE_CONTACT_DELETED` (0x8F): `{code, pub_key[32]}`; `PUSH_CODE_CONTACTS_FULL` (0x90):
  `{code}` (`MyMesh.cpp:334-348`).

## 5. Channel datagrams — the CoT transport (`CMD_SEND_CHANNEL_DATA`, v8+)

MeshCore's designed extension point for third-party apps: opaque datagrams on a group channel,
tagged with a 16-bit application `data_type`.

**Send** (`MyMesh.cpp:1137-1176`):
`{62, channel_idx, path_len, [path…], data_type u16, payload…}`
- `path_len = 0xFF` (`OUT_PATH_UNKNOWN`) → flood routing; else explicit direct path.
- Max payload: **167 bytes** (`MAX_CHANNEL_DATA_LENGTH = MAX_FRAME_SIZE − 9`).
- Reply: `RESP_CODE_OK` or error (bad channel, reserved type, too long, table full).

**Receive** (`MyMesh.cpp:589-623`, via offline queue):
`{27, snr×4, rsv, rsv, channel_idx, path_len (0xFF = direct), data_type u16, data_len u8, data…}`

**On-air**, this is `PAYLOAD_TYPE_GRP_DATA` (0x06): channel-hash prefix + MAC, payload encrypted
with the channel PSK; encrypted plaintext is `{timestamp?, data_type u16, blob}` — unverified
(no sender signature), like all group traffic.

**`data_type` namespace** (`src/helpers/TxtDataHelpers.h:9-10`): only `0x0000` (reserved) and
`0xFFFF` (`DATA_TYPE_DEV`, sanctioned experimentation namespace) are allocated. Plan: develop
under `0xFFFF` with an inner magic/versioning header, and request an official TAK `data_type`
allocation upstream before public release.

## 6. Direct messages and ACKs

Send: `CMD_SEND_TXT_MSG` = `{2, txt_type, attempt, timestamp u32, pubkey_prefix[6], text…}`
→ `RESP_CODE_SENT` = `{6, flood_flag, expected_ack u32, est_timeout u32}`; later
`PUSH_CODE_SEND_CONFIRMED` carries the matching ack CRC (`MyMesh.cpp:1071-1116`).
`txt_type`: 0 plain, 1 CLI command, 2 signed plain (`TxtDataHelpers.h:6-8`).
Direct sends are ack'd and can be flood- or path-routed; **channel/group sends have no acks**.

## 7. Contacts

`CMD_GET_CONTACTS {4, [since u32]}` → `RESP_CODE_CONTACTS_START {2, total u32}` →
n × `RESP_CODE_CONTACT` (3) → `RESP_CODE_END_OF_CONTACTS` (4, + most recent lastmod u32).
Contact record (`writeContactRespFrame`, `MyMesh.cpp:166-187`):
`{code, pub_key[32], type, flags, out_path_len, out_path[64], name[32], last_advert u32,
gps_lat i32×1e6, gps_lon i32×1e6, lastmod u32}`
Adverts carry position → MeshCore nodes (repeaters, other users) can be rendered on the TAK map
even when they aren't running the plugin.

## 8. Limits and consequences for the bridge design

- **167 B max app payload per datagram** → fragmentation is mandatory for generic CoT.
  Compact PLI/GeoChat codecs should target single-fragment fit.
- `PAYLOAD_TYPE_MULTIPART` (0x0A) exists at the mesh layer but is currently only used to bundle
  ACKs (`src/Mesh.cpp:283-292,565`) — **not** general fragmentation. Our fragment header lives
  inside the `data_type` payload, entirely at the app layer.
- Group data is unauthenticated (channel PSK only, no sender signature) — spoofable by anyone
  holding the channel key. Fine for v1 (same trust model as Meshtastic channels); note for docs.
- The device queues while the phone is disconnected (offline queue) — good resilience fit for
  ATAK usage, but queue depth is bounded; expect drops under sustained traffic.
- `RESP_CODE_CHANNEL_DATA_RECV` has no sender identity field — sender ID must be part of our
  inner payload header.
