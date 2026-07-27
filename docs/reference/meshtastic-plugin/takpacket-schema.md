# Meshtastic TAKPacket / TAKPacketV2 schema (prior art for our payload design)

Sources: `meshtastic/protobufs` `meshtastic/atak.proto`; plugin `meshtastic/ATAK-Plugin`
@ `784530f` (2026-06-04), which consumes protos via `meshtastic-android-proto:v2.7.14`.
Both GPL-3.0 — compatible with our license; we may adapt these schemas directly.

## TAKPacket (v1)

Envelope: `is_compressed` flag + `Contact{callsign, device_callsign}` + `Group{Team, MemberRole}`
+ `Status{battery}` + oneof `{PLI, GeoChat, bytes detail}`. PLI: `latitude_i/longitude_i`
(sfixed32, ×1e-7), altitude, speed, course. Strings optionally compressed ("unishox2-style"
per upstream docs) when `is_compressed` set.

## TAKPacketV2 — the interesting one

Wire format: `[1 byte flags][zstd-compressed TAKPacketV2 protobuf]`; flags bits 0–5 =
**zstd dictionary ID**, bits 6–7 reserved. Trained dictionaries make zstd effective on tiny
payloads — key trick for fitting CoT into LoRa frames.

Common envelope fields (all payloads): `CotType` enum (~500 well-known CoT types; `cot_type_str`
fallback for `CotType_Other`), `CotHow`, callsign, `Team`, `MemberRole`, `latitude_i/longitude_i`
(sfixed32 ×1e-7), altitude (sint32 HAE, sentinel 9999999 = none), speed (cm/s), course (deg×100),
battery, geo/alt source, uid, device_callsign, stale_seconds, tak_version/device/platform/os,
endpoint, phone, remarks, optional `TAKEnvironment` (weather), optional `SensorFov`,
optional `Marti` (directed-routing recipient callsign list — dropping it breaks directed
chat/voice TTS gating).

Payload variants (oneof):
- **(none) = implicit PLI** — position beacons carry zero variant bytes (highest-frequency
  packet fully optimized; deliberate design lesson)
- `GeoChat` (message, to/to_callsign, message_id, room ids, **ReceiptType** enum for
  delivered/read receipts b-t-f-d / b-t-f-r)
- `AircraftTrack` (ADS-B), `DrawnShape` (circle/rect/polygon/polyline/telestration/bullseye),
  `Marker` (spot/waypoint/2525/custom icon), `RangeAndBearing`, `Route` (ordered waypoints),
  `CasevacReport` (9-line + ZMIST), `EmergencyAlert`, `TaskRequest`,
  `TakTalkMessage` (text/STT transcript; `from_voice` flag — **audio itself never crosses the
  mesh**, TAKTALK RTP audio stays off-mesh; plugin runs local Vosk STT, `models/` en-us model),
  `TakTalkRoomData` (room roster broadcasts)
- `bytes raw_detail` — generic fallback for unmapped CoT detail XML

## Lessons for meshcore-TAK

1. **Typed-variant-first, raw-fallback-second** is the proven shape for "full CoT forwarding":
   ~14 typed codecs cover the traffic that matters; everything else goes through
   compressed raw detail.
2. **Dictionary-trained zstd** on the whole packet beats field-level tricks; dictionary ID
   travels in a 1-byte prefix (self-describing, upgradeable).
3. **Implicit PLI** (empty variant = position report) minimizes the most frequent packet.
4. Receipts (delivered/read) are worth first-class schema support.
5. Voice: transcript-over-mesh (STT) is their primary "voice" answer; codec2 voice memos are
   a separate explicit-PTT feature (see plugin-architecture notes).

**Caveat:** as of `784530f`, TAKPacketV2 is *specification only* on Android — the plugin ships
TAKPacket v1 + zlib'd raw XML, with no zstd/dictionary code at all (see plugin-architecture.md).
So V2 is a well-designed schema, not battle-tested wire practice yet.

Open question for us: adopt/adapt the TAKPacketV2 *schema* inside MeshCore datagrams (max reuse,
GPL-clean, typed variants already thought through) vs. define a trimmed schema. Compression
choice (zstd-with-dictionaries vs zlib) is ours to benchmark against real CoT fixtures either way.
