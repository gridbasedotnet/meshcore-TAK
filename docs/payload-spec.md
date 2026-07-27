# MCTAK wire specification v0.1 (draft)

Status: **draft** — normative once golden fixtures (§13.2) are generated and checked in.
Scope: the application payload format ("MCTAK") carried inside MeshCore
`CMD_SEND_CHANNEL_DATA` group datagrams by the meshcore-TAK ATAK plugin and any
interoperating implementation (iOS, desktop). This document plus the golden fixtures is
intended to be sufficient for a clean-room implementation.

Companion documents: `docs/protocol-notes.md` (transport), `docs/architecture.md`
(plugin architecture), `docs/reference/` (prior art).

---

## 1. Conventions and authoritative constants

- All multi-byte integers are **little-endian** (MeshCore convention).
- All strings are **UTF-8**, no BOM, no NUL terminator, always preceded by an explicit
  length byte (there are no implicit run-to-end strings anywhere in this spec — this is
  what makes the trailing-append evolution rule of §4.3 safe). Every string length cap
  in this spec is a **byte** count; when clamping to a cap, senders MUST truncate at
  the largest UTF-8 codepoint boundary ≤ the cap (never mid-codepoint) — receivers
  render invalid UTF-8 as U+FFFD (§13.1), but senders must not emit it.
- Bit 0 = least-significant bit.
- "Datagram" = the app payload handed to / received from the companion radio
  (`CMD_SEND_CHANNEL_DATA` payload = inner header + kind body).
- RFC 2119 keywords (MUST/SHOULD/MAY) are used normatively.

There is exactly **one** authoritative size constant; every other size is derived from it.
Implementations MUST NOT introduce a second independent size gate (lesson: the Meshtastic
plugin's 231/233 dual gate silently dropped 231–232 B payloads).

| Constant | Value | Derivation |
|---|---|---|
| `MAX_DATAGRAM` | **167** | MeshCore `MAX_CHANNEL_DATA_LENGTH` |
| `HDR_LEN` | 10 | §3 |
| `BODY_MAX` | 157 | `MAX_DATAGRAM − HDR_LEN` |
| `FRAG_SUBHDR` | 8 | §6.2 |
| `SYMBOL_LEN` (S) | **149** | `MAX_DATAGRAM − HDR_LEN − FRAG_SUBHDR` |
| `OBJ_MAX` | 32768 | spec cap (§6.1); 220 × 149 = 32 780 ≥ 32 768 ✓ |
| `K_MAX` | 220 | `⌈OBJ_MAX / S⌉` |

CRC-32 throughout means **CRC-32/ISO-HDLC** (poly 0x04C11DB7 reflected, init 0xFFFFFFFF,
xorout 0xFFFFFFFF, i.e. `java.util.zip.CRC32` / zlib `crc32()`).
Check value: `CRC32("123456789") = 0xCBF43926`.

---

## 2. Transport binding

- Datagrams are sent with `CMD_SEND_CHANNEL_DATA` (62): `{62, channel_idx,
  path_len = 0xFF (flood), data_type u16, payload…}` and received via the offline queue as
  `RESP_CODE_CHANNEL_DATA_RECV` (27).
- `data_type` = **0xFFFF** (`DATA_TYPE_DEV`) during development. When an official TAK
  `data_type` is allocated upstream, the wire format is unchanged (the magic in §3 is the
  discriminator); implementations MUST accept both the old and new `data_type` for at
  least one release cycle. Receive predicate (normative): accept `data_type` ∈
  {0xFFFF, the official value once allocated}; any other value → drop + counter (the
  2-byte magic alone is too weak a filter once the channel is shared with another
  application). Senders MUST keep emitting 0xFFFF until the spec revision recording
  the official allocation defines the switch (that revision will allocate an IDENT
  caps bit for it).
- All MCTAK traffic for one TAK net rides **one configured channel** (`channel_idx`
  pref). Receivers MUST ignore MCTAK datagrams arriving on other channels unless a
  monitor pref is enabled.
- The transport provides **no acks, no sender identity, no fragmentation**; delivery is
  flood-routed and lossy (design basis: up to 50% datagram loss) and duplicate delivery
  is possible. Everything below is designed against that.
- Per received datagram the app also sees SNR, `channel_idx`, `path_len`; these MAY feed
  UX (link quality) but are never part of the wire format.
- Senders SHOULD pace successive frames to the companion by ≥ `PACING_MIN` = **250 ms**
  (protects the device's BLE/offline queue).

### 2.1 Encoding: packed binary, not protobuf

All kinds are hand-packed binary per the byte tables below. Rationale (measured): a
TAKPacket-v1-style protobuf PLI runs 48–90 B on air (nested Contact/Group/Status, tag +
varint overhead, callsign every beacon); the packed PLI below is **28 B total** — ≥ 2×
smaller on the highest-frequency packet — is byte-deterministic (dedup hashes raw bytes),
needs zero codegen/runtime deps on Java 8 / ATAK 4.6, and is the easier clean-room
target. Forward evolution comes from the kind registry + trailing-append rules (§4), not
from a schema language. The generic path forwards compressed CoT XML, which needs no
schema at all.

---

## 3. Common header (10 B, every datagram)

| Off | Sz | Field | Definition |
|---|---|---|---|
| 0 | 2 | `magic` | `0x54 0x4B` ("TK") — required while squatting `DATA_TYPE_DEV`; retained after official allocation |
| 2 | 1 | `ver_flags` | bits 7–4 **version** = 0 (this spec); bit 0 **ENC** (§11.2); bits 1–3 reserved: send 0, **ignore on receive** |
| 3 | 1 | `kind` | registry §4.1 |
| 4 | 4 | `sender` | u32 = first 4 bytes of the node's 32-B public key (from `SELF_INFO`), byte order as they appear in the key |
| 8 | 2 | `seq` | u16 per-sender counter over **all** datagrams this sender transmits; wraps mod 2¹⁶; MUST be persisted across restarts; if state is lost (wipe/reinstall), re-seed random — receivers resync per §5.1 |

Payload ("body") budget = `BODY_MAX` = 157 B.

Parse rules (in order): wrong magic → drop silently (+counter). Version nibble >
supported → drop (+counter, surfaced in a debug UI). `kind` = 0x00 or 0xF0–0xFF → drop
(guards zeroed / 0xFF-filled buffers). Then the dedup check of §9.1, then kind dispatch.

**Sender identity.** 4-byte prefix collision among 100 nodes ≈ 1.2 × 10⁻⁶ — acceptable;
spoofing, not collision, is the real limit (§11.1). Derived stable TAK UID:
`"MCTAK-" + lowercase hex8(sender bytes in wire order)`. Full pubkey / callsign
resolution comes from IDENT (§5.4) and the MeshCore contact list (adverts).

**Timestamps.** `ts` fields are u32 Unix epoch seconds. They exist because the
companion's offline queue can delay datagrams by hours — receive-time rendering would
show stale blue-force positions as fresh, which is dangerous in TAK. Rendering rule:
`time = ts` if `|now − ts| ≤ 86400 s`, else `time = now` (clock-insane sender); PLI
`stale = time + PLI_STALE` (600 s).

---

## 4. Kind registry, versioning, evolution contract

### 4.1 Registry (append-only)

| Kind | Name | § | Body size |
|---|---|---|---|
| 0x00 | invalid | — | — |
| 0x01 | PLI | 5.1 | 18 |
| 0x02 | GEOCHAT | 5.2 | variable |
| 0x03 | RECEIPT | 5.3 | 9 |
| 0x04 | FRAG | 6.2 | 157 exact |
| 0x05 | XFER_STATUS | 6.5 | 13 |
| 0x06 | IDENT | 5.4 | 10–74 |
| 0x07 | WHO | 5.5 | 4 |
| 0x08–0x7F | reserved, append-only standard | | |
| 0x80–0xEF | experimental / vendor (never standardized) | | |
| 0xF0–0xFF | never allocated (buffer guards) | | |

**Unknown-kind rule:** enter seen-cache, increment a counter, ignore. No error UX, never
abort a session.

### 4.2 Version rules

The header version nibble bumps **only** for header-layout breaks (never expected).
Unknown version → drop + counter. All other evolution happens at kind level.

### 4.3 Evolution contract (normative)

1. Shipped kind body layouts are **frozen**; incompatible changes take a **new kind
   number** (registry is append-only).
2. **Trailing append:** receivers MUST ignore body bytes beyond the fields they parse;
   senders MAY append optional trailing fields (defined by later spec revisions) that
   are never required for base semantics. This is safe because every variable-length
   field has an explicit length prefix. Exception: **FRAG is size-locked** (its symbol
   field consumes the body exactly, §6.2) — FRAG evolution requires a new kind.
3. Reserved bits/fields: send 0, ignore on receive.
4. Unknown `kind` / `content` / compression `scheme` / chat `scope` / receipt `rtype` →
   ignore that unit, count, no error.
5. Capability signaling is **advisory only** (IDENT `caps`, §5.4). On a broadcast
   channel a sender MUST NOT assume uniform capability; v0.1 senders always use
   compression schemes ≤ 1 and MAY gate voice/file sends on at least one advertised
   capable peer.

---

## 5. Single-datagram kinds

### 5.1 PLI (kind 0x01) — body 18 B, datagram 28 B

The hot path. No callsign (that lives in IDENT — one packet must not pay for every
packet), but a timestamp is mandatory (offline-queue staleness, §3).

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 4 | `ts` | u32 epoch s |
| 4 | 4 | `lat` | i32 × 1e-7 ° (±90e7 fits i32) |
| 8 | 4 | `lon` | i32 × 1e-7 ° (±180e7 fits i32) |
| 12 | 2 | `alt` | u16 = HAE m + 1000; range −1000…**64534** m; 0xFFFF = unknown |
| 14 | 1 | `course` | u8 = ° / 2; valid 0–179; 180–254 reserved; 0xFF = unknown |
| 15 | 1 | `speed` | u8 = m/s × 2 (0.5 m/s steps); 0–253 (→126.5 m/s); 254 = clamped ≥127 m/s; 0xFF = unknown |
| 16 | 1 | `battery` | u8 %; 0–100; 0xFF = unknown |
| 17 | 1 | `team_role` | hi nibble team, lo nibble role (tables below) |

Team (hi nibble): 0 White, 1 Yellow, 2 Orange, 3 Magenta, 4 Red, 5 Maroon, 6 Purple,
7 Dark Blue, 8 Blue, 9 Cyan, 10 Teal, 11 Green, 12 Dark Green, 13 Brown, 14 reserved,
15 unknown.
Role (lo nibble): 0 Team Member, 1 Team Lead, 2 HQ, 3 Sniper, 4 Medic,
5 Forward Observer, 6 RTO, 7 K9, 8–14 reserved, 15 unknown.

Precision rationale: 1e-7 ° = 1.1 cm (TAKPacket parity); 2 ° course and 0.5 m/s speed
suffice for map arrows; anything finer is airtime waste on a preamble-dominated frame.

Cadence: default **300 s** (pref choices 30/60/120/300/600/1200/1800 s, floor 30 s).
Additionally a pref throttles ATAK's own `locationReportingStrategy` at the source (both
prior-art lessons). Ordering: receiver drops a PLI if `(seq − last_accepted_seq) mod
65536 ≥ 32768` for that sender (reordered flood copies); `ts` is **not** used for drop
decisions (a stepped-back clock must not black-hole a sender), only for rendering.
Window state (normative): `last_accepted_seq` is per-sender, updated **only** by
accepted PLIs, and forgotten after **3600 s** (2 × max PLI interval) without one.
After **3 consecutive** window-drops from one sender the receiver MUST reset
`last_accepted_seq` to the received `seq` (+resync counter) — reorder rarely exceeds a
couple of flood copies, so 3 distinguishes it from a re-seed (§3), which must not
black-hole a sender's position forever.

CoT mapping: type `a-f-G-U-C`, how `m-g`, uid per §3 (or IDENT-supplied uid, §5.4),
`time` per §3, `stale = time + 600 s`; team/role → `__group`, battery → `status`,
course/speed → `track`.

### 5.2 GEOCHAT (kind 0x02)

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 4 | `ts` | u32 epoch s |
| 4 | 4 | `msg_id` | u32 random nonzero, scoped per sender |
| 8 | 1 | `scope` | 0 = All Chat Rooms; 1 = direct; 2 = named room; 3–255 reserved (ignore datagram) |
| 9 | 4 | `dest` | **only if scope = 1**: recipient's sender u32 |
| 9 | 1+r | `room` | **only if scope = 2**: `room_len` u8 (≤32) + room name |
| … | 1 | `text_len` | u8 |
| … | n | `text` | UTF-8 |

No callsign on the wire — receivers render from IDENT cache, falling back to the hex
UID (and firing WHO, §5.5). Text is **never compressed** at this kind. **Overflow
rule:** if the encoded datagram would exceed `MAX_DATAGRAM`, the same body layout
(`ts` through `text`) is carried through the transfer path as content type 3 (§6.6)
instead — never silently dropped, no second size gate — so addressing and `msg_id`
survive the overflow. For scope 1 the sender treats the transfer as delivered **only**
on a COMPLETE whose header `sender` equals `dest` (any other COMPLETE → "sent,
unconfirmed"), and the addressed recipient emits RECEIPT echoing the carried `msg_id`
under §5.3 gating, exactly as for a small direct chat.

Max text: broadcast 147 B; direct 143 B; room 146 − room_len B. (With ENC, §11.2:
subtract 23.)

CoT mapping: `b-t-f`; GeoChat message uid = `"MCTAK." + hex8(sender) + "." +
hex8(msg_id)` (no callsign/msgId smuggling à la Meshtastic); scope 0 ↔ "All Chat
Rooms".

**Chat mirror pref** (also send as plain `CMD_SEND_CHANNEL_TXT_MSG` so vanilla MeshCore
app users see TAK chat): supported, default **OFF** — it doubles the hottest
interactive traffic. The governor charges both when enabled.

### 5.3 RECEIPT (kind 0x03) — body 9 B, datagram 19 B

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 1 | `rtype` | 1 = delivered → `b-t-f-d`; 2 = read → `b-t-f-r`; else reserved (ignore) |
| 1 | 4 | `orig_sender` | u32 — chat author (disambiguates msg_id space; lets non-parties filter) |
| 5 | 4 | `msg_id` | echo of GEOCHAT `msg_id` |

**Gating (anti-implosion):** receipts are generated **only** for scope-1 (direct) chat,
**only** by the addressed recipient, delivered receipts sent **once** (advisory; loss
tolerable), read receipts pref-gated default OFF. Broadcast and room chat never generate
receipts — five receivers must not storm the channel per group message.

### 5.4 IDENT (kind 0x06) — body 10–74 B, datagram ≤ 84 B

Identity and capabilities, off the hot path.

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 4 | `ts` | u32 epoch s |
| 4 | 2 | `caps` | bit0 FRAG-rx; bit1 voice-rx; bit2 file-rx; bit3 ENC supported; bit4 DEFLATE-dict-rx (reserved); bit5 zstd-dict-rx (reserved); rest reserved send-0 |
| 6 | 1 | `app_ver` | implementation version (major×16 + minor), informational |
| 7 | 1 | `team_role` | as PLI |
| 8 | 1 | `cs_len` | u8 ≤ 16 |
| 9 | c | `callsign` | UTF-8 |
| 9+c | 1 | `uid_len` | u8 ≤ 48; 0 ⇒ derived UID (§3) |
| 10+c | u | `atak_uid` | UTF-8 — the node's real ATAK uid, if the operator wants cross-net continuity |

Send triggers: on channel join; on change of callsign/team/role/caps; every
`IDENT_PERIOD` = **1800 s**; and in reply to WHO (min 60 s between WHO-replies).
Receivers cache IDENT by `sender`: LRU **256** entries, TTL 2 × `IDENT_PERIOD` since
that sender's last traffic (no per-sender table in this spec is unbounded — `sender`
is unauthenticated, §11.1).

Re-keying (normative): when `atak_uid` is present, receivers SHOULD re-key the
contact's CoT uid to it, first emitting a stale/remove event for the old uid (no ghost
marker); a later IDENT with `uid_len` = 0 MUST NOT revert an established uid (a uid
change requires a new non-empty `atak_uid`); an `atak_uid` already bound to a
different `sender` is rejected (+counter, the newcomer keeps the derived UID). The
resolved contact uid applies to **all** kinds' CoT mappings (PLI, chat attribution,
receipts); GeoChat *message* uids keep `hex8(sender)` (§5.2) so message identity
survives a re-key.

### 5.5 WHO (kind 0x07) — body 4 B, datagram 14 B

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 4 | `target` | sender u32 being asked to IDENT; 0x00000000 = all MCTAK peers |

Late-joiner discovery: on the **second** datagram (or a valid IDENT) from an unknown
`sender`, a node MAY send a targeted WHO; a single datagram from an unknown sender
creates neither a map marker nor a WHO (resists fabricated-sender floods and map
pollution, §11.1). Requester limits: ≤ 1 WHO per unknown sender per **120 s** (limiter
table LRU 128); ≤ 1 WHO of any kind per **30 s** aggregate; ≤ 1 broadcast WHO per
**600 s** (broadcast WHO SHOULD only be used on channel join). Responder: targeted →
IDENT after jitter U(0, 5) s; broadcast → IDENT after jitter
U(0, max(30 s, 2 s × known-peer count)), deferred a further U(0, 120) s if ≥ 3 IDENT
replies are overheard during the jitter window (implosion suppression — a late joiner
still learns from periodic IDENT); either reply suppressed if the responder already
sent IDENT in the last 60 s.

---

## 6. Generic transfer path (FRAG / XFER_STATUS)

Everything that is not PLI/GEOCHAT/RECEIPT/IDENT/WHO rides **one** mechanism: arbitrary
CoT (compressed XML), oversize GeoChat, and future voice clips and files. Even a
single-datagram-sized CoT is a K=1 transfer — one codepath, no size-gate gap, and small
events inherit the loss-protection schedule (a lone CoT is sent 3× at R1; fixes the
"lone small CoT is a coin flip at 50% loss" defect).

### 6.1 Object format (what gets fountain-coded)

The **object** is the byte string that is split into blocks and reassembled. Two forms:

**Plain object** (FRAG `content` bit 4 OBJENC = 0):

| Off | Sz | Field |
|---|---|---|
| 0 | 1 | `codec` — lo nibble scheme: 0 none, 1 raw DEFLATE, 2 DEFLATE+preset dict (reserved), 3 zstd+dict (reserved), 4–15 reserved; hi nibble dictionary id (0 for schemes 0/1) |
| 1 | n | `payload` (content-typed, §6.6) |
| 1+n | 4 | `crc32` — CRC-32 over object bytes 0 … n (i.e. everything preceding) |

**Encrypted object** (OBJENC = 1) — *encrypt-then-fountain*: encryption is applied once
to the whole object before symbolization, so it costs 0 bytes per symbol and keeps the
full 16-B GCM tag:

| Off | Sz | Field |
|---|---|---|
| 0 | 1 | `key_id` |
| 1 | 12 | `nonce` (random) |
| 13 | m | `ct` = AES-256-GCM ciphertext of (`codec` u8 ‖ `payload`), AAD = `sender`(4) ‖ `transfer_id`(2), key per §11.3 |
| 13+m | 16 | `tag` |
| 29+m | 4 | `crc32` — CRC-32 over object bytes 0 … 29+m−1 |

The trailing CRC-32 is the universal decode-verification (and the COMPLETE anti-spoof
token, §6.5) and requires no key. `obj_len` = total object length including the
trailer; `obj_len ≤ OBJ_MAX` (32 768). The CRC is paid once per object (4/K per
symbol), not once per symbol.

Policy caps (sender-side, measured on the **object**): CoT compressed object ≤ 4 KiB
by default pref; voice ≤ 8 s; every object ≤ `OBJ_MAX` — i.e. max payload =
`OBJ_MAX` − 5 (plain) or `OBJ_MAX` − 34 (OBJENC); UX warns above 8 KiB (airtime,
§8.3).

### 6.2 FRAG (kind 0x04) — datagram exactly 167 B

Subheader (8 B, after common header):

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 2 | `transfer_id` | u16 random nonzero, scoped per sender |
| 2 | 1 | `content` | bits 0–3 content type: 0 CoT-XML, 1 voice clip, 2 file, 3 GeoChat overflow, 4–15 reserved; bit 4 **OBJENC**; bits 5–7 reserved send-0 |
| 3 | 2 | `obj_len` | u16, 1 … 32768 |
| 5 | 1 | `K` | u8 = ⌈obj_len / 149⌉, 1 … 220 |
| 6 | 2 | `sym_idx` | u16, 0-based |
| 8 | 149 | `symbol` | always exactly `SYMBOL_LEN` bytes |

Fit: 10 + 8 + 149 = **167 exact**. Every FRAG datagram is exactly 167 B; receivers MUST
drop FRAG datagrams of any other length (malformed). The header ENC bit MUST be 0 on
FRAG (object encryption is OBJENC only).

First-symbol validation (MUST; violation → drop + count, **no state created**):
`K` == ⌈`obj_len` / 149⌉; 1 ≤ `obj_len` ≤ `OBJ_MAX`; known content type; header ENC
bit == 0. `sym_idx` MUST be < R3 + ⌈0.5·m*⌉ computed from `K` (§6.4) — that bound also
sizes the symbol bitmap (§6.7); higher indices → drop + count.

transfer_id reuse: a sender MUST NOT reuse a transfer_id within **1800 s** of its last
use (persistent counter with random start, or draw-and-reject, suffices).
Parameter-mismatch rule: within one (sender, transfer_id), the first accepted symbol
fixes (`content`, `obj_len`, `K`); later symbols disagreeing on any of them are dropped
and counted as anomalies — but after **3 consecutive** mutually-consistent mismatching
symbols the receiver MUST treat the entry as a reused transfer_id: purge it and admit
the new parameters (+counter).

### 6.3 Fountain code (normative math)

Systematic LT code, Robust Soliton **c = 0.1, δ = 0.5**, deterministic seeds.

**Blocks.** Split the object into K blocks of S = 149 bytes; the last block is
zero-padded to S. (The trailing CRC of §6.1 is *inside* obj_len; padding bytes beyond
obj_len are zeros and are discarded after decode.)

**Systematic prefix.** `sym_idx < K` ⇒ symbol = block[`sym_idx`] verbatim (degree-1;
generalizes prior art's "block-0 degree-1" bootstrap: zero decode cost at zero loss).

**Coded symbols** (`sym_idx ≥ K`):

- Seed: `seed = (transfer_id × 31337 + sym_idx × 7919) mod 2³²`; if `seed == 0`,
  use `0x6D2B79F5`.
- PRNG: xorshift32 over the seed state. One step:
  `x ^= x << 13; x ^= x >>> 17; x ^= x << 5;` with every operation on 32-bit values,
  `>>>` = logical (zero-fill) right shift (Java semantics; C: cast to `uint32_t`).
  Each step's resulting state is the next output `next_u32()`.
  Vector: seed 1 → first output `0x00042021`.
- Degree distribution (spelled out; K ≥ 2 — for **K = 1 the degree is always 1**, no
  draw is made):
  - ρ(1) = 1/K; ρ(d) = 1/(d·(d−1)) for d = 2 … K.
  - R = c · ln(K/δ) · √K.
  - d* = min(⌈K/R⌉, K).
  - τ(d) = R/(d·K) for d = 1 … d*−1; τ(d*) = max(0, R · ln(R/δ)/K); τ(d) = 0 for
    d > d*. (The max(0, ·) clamp matters for small K where R < δ.)
  - β = Σ_{d=1..K} (ρ(d) + τ(d)); μ(d) = (ρ(d) + τ(d)) / β.
  - CDF(d) = Σ_{j=1..d} μ(j). Draw `u = next_u32() / 2³²` (double); degree = smallest d
    with CDF(d) ≥ u. All floating-point per IEEE-754 double (Java `double` /
    `strictfp`-equivalent results verified by the CDF fixtures, §13.2).
- Neighbors: repeat `idx = next_u32() mod K`, discarding duplicates, until `degree`
  distinct block indices are drawn (same PRNG stream, continuing after the degree
  draw). Order is irrelevant (XOR commutes).
- Symbol = XOR of the chosen blocks.

Any implementation can regenerate any symbol from (`transfer_id`, `sym_idx`, `K`) and
the spec alone. **Decoder:** belief-propagation peeling is REQUIRED; a
Gaussian-elimination fallback over received symbols is RECOMMENDED (decodes closer to K
received). Attempt decode after each new symbol; on success, verify the trailing CRC-32
before acting. CRC failure after a successful solve (normative): do **not** act and do
**not** tombstone; count a `crc_fail` anomaly, keep the transfer's state, keep
collecting, and re-attempt over a different symbol subset (e.g. excluding the most
recently added symbol, or GE over the systematic prefix only — one forged symbol must
not permanently poison the solution). After **3** CRC failures on one
(sender, transfer_id), purge all symbols and re-admit from scratch (evidence of
transfer_id reuse or a forged symbol, §6.2).

### 6.4 Sender schedule and FSM

Engineering decode target `m*` = symbols **received** for P(decode) ≳ 0.99:

- ε = 0.5 for K ≤ 10; ε = 0.35 for K ≤ 50; ε = 0.28 for K > 50; `m* = ⌈(1+ε)·K⌉`.

Cumulative send targets (fresh, monotonically increasing `sym_idx`; symbols are sent in
index order 0, 1, 2, …):

- **R1 = ⌈1.25·m*⌉** (covers ≈ 20% loss)
- **R2 = ⌈2.1·m*⌉** (≈ 52% loss)
- **R3 = ⌈3.0·m*⌉** (≈ 67% loss) — hard cap of the fixed schedule
- **R4** (optional): up to ⌈0.5·m*⌉ additional fresh symbols, permitted **only** if a
  progress STATUS arrived during round 3. Absolute cap: R3 + ⌈0.5·m*⌉ symbols.

Worked table (S = 149; obj_len includes the 5-B plain-object overhead; max plain
payload = `OBJ_MAX` − 5 = 32 763 B, max OBJENC payload = `OBJ_MAX` − 34 = 32 734 B):

| Payload | obj_len | K | m* | R1 | R2 | R3 |
|---|---|---|---|---|---|---|
| tiny CoT (≤144 B) | ≤149 | 1 | 2 | 3 | 5 | 6 |
| 512 B | 517 | 4 | 6 | 8 | 13 | 18 |
| 1 KiB | 1029 | 7 | 11 | 14 | 24 | 33 |
| 4 KiB | 4101 | 28 | 38 | 48 | 80 | 114 |
| 16 KiB | 16389 | 110 | 141 | 177 | 297 | 423 |
| 32 763 B (max) | 32768 | 220 | 282 | 353 | 593 | 846 |

FSM (timer-driven; feedback only tunes batch size or exits early — **no deadlock by
construction**):

1. Send round 1 = symbols 0 … R1−1, paced by the governor (§8).
2. After the round's last symbol is accepted by the radio (`RESP_CODE_OK`), wait
   `T_ROUND` = **20 s**.
3. If a valid COMPLETE arrived (§6.5) → done (mark delivered, UX). For a scope-1
   GeoChat overflow, "valid" additionally requires the COMPLETE's header `sender` to
   equal the chat's `dest` (§5.2).
4. Else if fresh progress feedback arrived (aggregation below): `nextR` = the smallest
   of {R1, R2, R3, R3 + ⌈0.5·m*⌉} strictly greater than `sent` (R3 + ⌈0.5·m*⌉ counts
   only if the R4 gate is earned; none left → go to 6). Next batch =
   `min(max(⌈(m* − received)/(1 − p̂)⌉, 5), nextR − sent)` — the upper bound wins over
   the floor of 5, and a batch of 0 is legal — where
   `p̂ = clamp(1 − received/sent, 0, 0.9)`; send it (still counting toward the R
   targets), go to 2.
5. Else (silence): assume 50% loss, send up to the next R target, go to 2.
6. After R3 (or R4 if earned) with no COMPLETE → abort; UX "delivery unconfirmed" with
   manual re-send offered (a re-send MUST reuse the original transfer_id, §6.7). No
   automatic retries (duty cycle).

Sender airtime is hard-bounded at R3 + ⌈0.5·m*⌉ symbols regardless of any feedback, and
the FSM advances on timers alone; loss of every STATUS/COMPLETE merely walks the fixed
schedule.

**STATUS aggregation (normative):** progress reports are tracked per reporting node
(header `sender`); a report that does not increase that node's previous `received` is
ignored (monotonicity — defeats replayed/stale reports); step 4 uses the minimum
`received` among nodes that reported during the current round. The R4 gate requires a
*new* qualifying report during round 3 — dedup by (reporter, transfer_id, `received`).

**Starvation guard:** the transfer aborts into step 6 (counter + failure UX) when
wall-clock elapsed exceeds 2 × the ETA the UX displayed at start (§8.3) — a round
stalled behind higher-priority traffic must not hang forever, and the round timer alone
starts only on round completion (see also the P3/P4 refill floor, §8.3). Post-abort the
sender retains (transfer_id, object CRC) for **600 s**: a late matching COMPLETE flips
the UX from "delivery unconfirmed" to delivered; any later STATUS is ignored.

### 6.5 XFER_STATUS (kind 0x05) — body 13 B, datagram 23 B

Receiver → sender feedback; COMPLETE is a flag on it.

| Off | Sz | Field | Encoding |
|---|---|---|---|
| 0 | 4 | `orig_sender` | u32 — the transfer's sender |
| 4 | 2 | `transfer_id` | u16 |
| 6 | 4 | `crc_echo` | COMPLETE: the decoded object's trailing CRC-32 (MUST match). Progress: 0 |
| 10 | 1 | `flags` | bit0 COMPLETE; bits 1–7 reserved send-0 |
| 11 | 2 | `received` | u16 — distinct symbols held for this transfer |

**COMPLETE** (on decode + CRC pass): schedule at jitter U(0, 3) s; send; second copy
3 s later. The **first** copy is cancelled if a COMPLETE for the same
(orig_sender, transfer_id, crc) from another node is overheard first (implosion
suppression); the **second copy is never suppressed** — it is the loss redundancy on
the sender's only feedback path (the tombstone re-answer below is the further
backstop). The sender stops on the first COMPLETE whose `crc_echo` matches its own
object's trailing CRC — because forging that requires actually decoding the transfer,
the stop-transfer DoS is not cheaply spoofable. (Other receivers ride whatever symbols
remain in flight or lose — accepted group semantics.) Tombstoned transfers (§6.7)
re-answer COMPLETE at most once per 10 s if symbols keep arriving.

**Progress STATUS** (coverage-triggered, implosion-limited): the receiver schedules a
progress STATUS when `received` first crosses ⌈0.5·m*⌉ and again at ⌈0.9·m*⌉ (m*
computed from `K` per §6.4). Coverage triggers fire while the sender is still
transmitting — a stall timer alone never would (T_STALL ≈ 8 × the ~100 s governor gap,
far above `T_ROUND` = 20 s), which would leave §6.4 step 4 and the R4 gate dead code.
Backstop: a STATUS is also scheduled when an incomplete transfer sees no new symbol
for `T_STALL = max(30 s, 8 × EWMA_gap)` (EWMA of inter-symbol gaps, α = 0.25, seeded
by the first observed gap; before two symbols the gap estimate is 30 s). Every trigger
schedules at jitter U(0, 5) s, **suppressed** if any XFER_STATUS for the same transfer
is overheard during the jitter window. Per transfer: minimum 60 s between progress
STATUS, maximum **3** total. STATUS is priority P0 but is never governor-exempt.

### 6.6 Content types

- **0 CoT-XML**: `payload` = the CoT event XML bytes (raw; compression per the object
  `codec` field, §7). Inbound: decompress, verify well-formedness, apply loop guard
  (§9.4), dispatch internally.
- **1 voice clip** (post-v1; wire reserved now): `payload` = `vcodec` u8 (0 = codec2
  700C, else reserved) ‖ `duration` u8 (units 0.1 s, cap 80 = 8 s) ‖ codec frames
  (700C: 4 B / 40 ms frame per prior art). 8 s ≈ 800 B → K = 6. Compression scheme 0
  (codec2 does not deflate). Caps-gated (IDENT bit1), priority P4.
- **2 file** (post-v1; wire reserved now): `payload` = `name_len` u8 (≤ 64) ‖ name ‖
  file bytes (mission package etc.). Caps-gated (bit2), P4.
- **3 GeoChat overflow**: `payload` = the §5.2 body layout verbatim (`ts` through
  `text`; text bounded only by the object cap). Delivery confirmation and RECEIPT per
  the §5.2 overflow rule; compression per the object `codec`. Priority P3.
- Unknown content type → ignore the whole transfer (no state, no COMPLETE), count.

### 6.7 Receiver state, TTLs, dedup

- Reassembly table keyed **(sender, transfer_id)**: symbol bitmap sized to the
  `sym_idx` bound of §6.2, decoder state, params from first symbol (§6.2). Full-size
  object buffers and decoder state are committed only after **2** distinct symbols
  have arrived — one unauthenticated datagram must not reserve 32 KiB.
- Idle eviction: **600 s** since last new symbol (must exceed worst-case
  governor-paced inter-symbol gaps of ~100 s at 1% duty — a 60 s TTL would kill large
  transfers by construction). Absolute cap: **max(1800 s, 4 × R3 × T_FRAG / duty)**,
  computed at first symbol from `K` (§6.4), the §8.1 FRAG airtime for the current
  preset, and the §8.2 duty rate — a flat 1800 s sits below the governor-paced
  delivery time of any transfer beyond ~1 KiB at 1% duty and would evict every large
  transfer by construction.
- Concurrency: ≤ **2** transfers per sender, ≤ **8** global. At a cap the newcomer is
  **rejected** (+counter); the only permitted eviction is of an entry whose decode
  progress (`received`/m*) is lower than the newcomer's — never plain LRU (a transfer
  at 95% of m* must not die to a one-symbol newcomer, and nine cheap forged datagrams
  must not flush every transfer in progress).
- Duplicate symbols (same `sym_idx`) are ignored via the bitmap.
- **Tombstones:** completed set (sender, transfer_id, pinned §6.2 params, crc32), 64
  entries, TTL **1800 s** — absorbs late symbols without recreating state, and answers
  the re-COMPLETE rule (§6.5). A symbol disagreeing with the tombstone's params is
  **not** a late symbol: it admits new state (transfer_id reuse, §6.2).
- **Delivered set** (object idempotency): keyed (sender, object crc32), 64 entries
  LRU, TTL **24 h**, checked before internal dispatch — the same object is never
  delivered (or dispatched) twice, even under a fresh transfer_id or after tombstone
  expiry; a matching entry still answers COMPLETE. Manual re-sends reuse the original
  transfer_id (§6.4 step 6) so tombstones absorb them.

---

## 7. Compression

v0.1 default: **raw DEFLATE** (RFC 1951, no zlib wrapper, `Deflater(BEST_COMPRESSION,
nowrap=true)` / zlib windowBits −15). In-platform on Java 8/Android, trivial on iOS,
zero native deps, no dictionary governance before the first field test. Achieves
~3–5× on CoT XML (typ. 1.5 KiB marker → ~400–500 B → K = 3–4).

Sender rule (content 0): compress with scheme 1; if the result is not smaller than the
input, send scheme 0. The `codec` byte (§6.1) is the single wire authority for the
scheme.

Reserved upgrades (allocated now, zero cost until used): scheme 2 = DEFLATE + preset
dictionary (`Deflater.setDictionary`; dictionary bytes will be published frozen in this
repo, identified by the hi-nibble dict id); scheme 3 = zstd + trained dictionary
(TAKPacketV2's key trick — plausibly another 30–50% on tiny payloads, but costs a
native lib and dictionary versioning; Meshtastic itself never shipped it). Flip only
after benchmarking real CoT fixtures; receivers advertise via IDENT caps bits 4/5. No
XML canonicalization anywhere — raw bytes round-trip.

---

## 8. Airtime governor

### 8.1 Cost model (normative for governor accounting)

Per-datagram cost = LoRa airtime of the node's **own** transmission, from `SELF_INFO`
radio params (freq_khz, bw_hz, sf, cr):

```
T_sym  = 2^SF / BW
T_pre  = (N_PRE + 4.25) · T_sym                    (N_PRE = 8 unless config says else)
N_pay  = 8 + max( ⌈(8·PL − 4·SF + 28 + 16) / (4·(SF − 2·DE))⌉ · (CR + 4), 0 )
         (explicit header, CRC on; DE = 1 iff T_sym ≥ 16.4 ms; CR = 1 for 4/5)
T_pkt  = T_pre + N_pay · T_sym
PL     = datagram_len + MESH_OVERHEAD          MESH_OVERHEAD = 13 B
         (MeshCore GRP_DATA framing: hdr 1 + path_len 1 + 2-hop path 2 + chan hash 1
          + MAC 2 + timestamp 4 + data_type 2 — a normative accounting allowance)
```

Reference table (both MeshCore default presets have T_sym = 4.096 ms; CR 4/5, N_PRE 8):

| Datagram | Bytes | SF8 / 62.5 kHz | SF10 / 250 kHz |
|---|---|---|---|
| PLI | 28 | 308 ms | 267 ms |
| IDENT (8-char callsign) | 28 | 308 ms | 267 ms |
| GEOCHAT (40 chars, bcast) | 60 | 472 ms | 390 ms |
| RECEIPT | 19 | 267 ms | 226 ms |
| XFER_STATUS | 23 | 288 ms | 247 ms |
| FRAG symbol (full) | 167 | 1025 ms | 841 ms |

These rows are governor-normative (all conforming implementations pace identically);
absolute PHY truth may differ slightly with radio config.

### 8.2 Token bucket

- Duty rate `r` derived from `freq_khz`: 869 400–869 650 kHz → **10%** (EU g3 sub-band;
  MeshCore's EU default 869.525 MHz lands here); other 868 000–870 000 → **1%**;
  902 000–928 000 (US915) → no legal duty limit, self-cap 10% (mesh courtesy);
  otherwise default 1%. Pref override allowed, surfaced in UI.
- Tokens are milliseconds of airtime. Refill = `r` × 1000 ms per second. Capacity
  `C = clamp(600·r s, 5 s, 60 s)` (1% → 6 s; 10% → 60 s).
- A datagram is sent iff `tokens ≥ cost` (per §8.1) and no higher class is queued;
  cost is debited on send. Flood re-transmissions by other nodes are their duty, not
  ours.

### 8.3 Priority classes and drop policy

| Class | Kinds | Queue / lifetime | Empty-bucket behavior |
|---|---|---|---|
| P0 | RECEIPT, XFER_STATUS | depth 8, lifetime 30 s | queue; expire → drop + counter |
| P1 | GEOCHAT | depth 8, lifetime 60 s | queue; expire → ATAK failed-message state + toast "airtime limit" |
| P2 | PLI, IDENT, WHO | PLI: **never queued** — if unaffordable at beacon tick, **skip** (the next beacon supersedes; counter + congestion icon). IDENT/WHO: depth 1 each, lifetime 60 s | skip / drop + counter |
| P3 | FRAG content 0/3 (CoT + chat-overflow transfers) | round-bounded (§6.4) | pause — rateless coding makes pausing free; resume by continuing `sym_idx` |
| P4 | FRAG content 1/2 (voice/file) | round-bounded | pause; additionally a P4 transfer may only **start** when the bucket is > 50% full |

Strict-priority drain, with one exception: while a P3/P4 transfer is active it is
guaranteed a **20% floor** of the token refill (P0–P2 share the rest) — pure strict
priority would let steady chat traffic starve a transfer forever, and the transfer's
round timer only starts on round completion (the transfer-level deadline is §6.4's
starvation guard). ≥ 250 ms between frames (§2). **Never silent-drop:** every
drop/skip/abort increments a visible counter and, where a user artifact exists, surfaces
in UX (failed chat state, transfer progress + failure dialog, congestion icon).

Budget sanity: PLI @300 s, SF10 = 12 × 0.267 s ≈ 3.2 s/h (9% of the 1% budget of
36 s/h). A 4 KiB CoT (R1 = 48 symbols ≈ 40 s airtime) exceeds the whole hourly 1%
budget → the governor stretches it (~67 min at 1%); the UX MUST state the ETA up front,
and the pref default caps CoT objects at 4 KiB. Transfer-heavy ops should use the 10%
sub-band (869.4–869.65 MHz).

---

## 9. Dedup, loops, self-echo

1. **Seen-cache** (checked before kind parse, after header sanity): key =
   (`sender`, `seq`); 512-entry LRU; TTL 600 s. Duplicate → drop. Deliberate re-sends
   (COMPLETE second copy, K=1 repeats) carry fresh `seq` and pass; mesh-level flood
   duplicates of one datagram carry the same `seq` and collapse.
2. **Self-echo:** drop if `sender` == own pubkey[0..3].
3. **Second-stage content dedup:** chat by (`sender`, `msg_id`) and receipts by
   (`sender`, `msg_id`, `rtype`), TTL 600 s, ≤ 512 entries LRU — catches app-level resends where `seq`
   differs (the dedup Meshtastic left commented out). PLI seq-window rule per §5.1.
   FRAG by per-transfer bitmap + tombstones (§6.7).
4. **CoT loop guard:** every mesh-received CoT event gets an empty `<__meshcore/>`
   detail child before internal dispatch. The outbound pre-send tap drops any event
   carrying it **and strips the marker from the MapItem** so later local edits still
   forward. Mesh→ATAK uses the internal dispatcher only; TAK-server gateway relay is
   behind an explicit pref, default OFF.

---

## 10. Outbound classification (informative)

At the ATAK pre-send tap: self-marker uid → PLI · "All Chat Rooms" → GEOCHAT scope 0 ·
`b-t-f` to a known MCTAK peer → GEOCHAT scope 1 · `b-t-f-d`/`b-t-f-r` for a direct
MCTAK chat → RECEIPT · everything else → transfer path content 0 (unless the
"PLI/chat only" pref is set). Self-PLI reads position live from the self marker at
encode time; callsign/team/role/battery from event detail feed PLI/IDENT fields.

---

## 11. Security

### 11.1 Threat model (v0.1, stated loudly)

The MeshCore channel PSK is the **entire** integrity boundary. `GRP_DATA` is encrypted
with the channel PSK but carries no sender signature; any key-holder can spoof any
`sender` (blue-force spoofing included), forge PLI/chat/receipts, and replay within the
dedup TTL. This is parity with MeshCore group traffic and Meshtastic channels, and is
accepted for v0.1. Mitigations that exist: COMPLETE must echo the decoded object's CRC
(§6.5) — the one cheap-spoof DoS is closed; everything else is documented, not
defended. A PSK holder can jam outright anyway.

**Non-goals (explicit):** per-sender authentication (future kind: node-key-signed
PLI), forward secrecy, key rotation protocol, anti-jamming, traffic-analysis
resistance, replay protection beyond the seen-cache TTL.

### 11.2 Optional app-layer encryption — single-datagram kinds (header ENC bit)

For kinds 0x01–0x03, 0x05–0x07 (never FRAG). The body is replaced by:

| Off | Sz | Field |
|---|---|---|
| 0 | 1 | `key_id` |
| 1 | 6 | `nonce_rand` (random) |
| 7 | m | `ct` = AES-256-GCM ciphertext of the plaintext body |
| 7+m | 16 | `tag` |

Nonce (12 B) = `sender`(4, wire order) ‖ `seq`(2 LE) ‖ `nonce_rand`(6). AAD = the full
10-B common header. Overhead +23 B; max ENC body = 134 B (GEOCHAT broadcast text limit
drops to 124). Fit check ENC(PLI): 10 + 23 + 18 = 51 ≤ 167 ✓. The header stays clear so
dedup (§9.1) works unchanged. Stock JCE only: `AES/GCM/NoPadding`,
`GCMParameterSpec(128, nonce)` — 12-B nonce and full 128-bit tag are deliberately the
only parameters SunJCE accepts (truncated tags / 8-B nonces are a Java 8 landmine).

Undecryptable ENC (normative): ENC = 1 with an unconfigured/unknown `key_id`, or GCM
authentication failure → drop + a distinct `enc_undecryptable` counter keyed by
`key_id`, surfaced in UX ("encrypted traffic from N peers, key_id X, not readable") —
a passphrase mismatch must be diagnosable, not a silently vanished peer. Senders
enable ENC only behind an explicit pref and SHOULD warn when a cached peer's IDENT
lacks caps bit3.

### 11.3 Key derivation

`key = PBKDF2-HMAC-SHA256(passphrase, salt, 210000 iterations, 32 B)` with
`salt = UTF-8("MCTAK-kdf-v0:" + channel_name + ":" + decimal(key_id))`.
Stock `SecretKeyFactory "PBKDF2WithHmacSHA256"` — a real KDF (prior art used bare
SHA-256), and no hand-rolled HKDF on Java 8. Transfers use the same key with the
OBJENC construction of §6.1 (random 12-B nonce; `seq` cannot be used across a
multi-datagram object).

---

## 12. Constants and timers (summary)

| Name | Value | § |
|---|---|---|
| `MAX_DATAGRAM` / `HDR_LEN` / `SYMBOL_LEN` / `OBJ_MAX` / `K_MAX` | 167 / 10 / 149 / 32768 / 220 | 1 |
| Magic / version | 0x54 0x4B / 0 | 3 |
| `PLI_INTERVAL` | 300 s default (30–1800) | 5.1 |
| `PLI_STALE` | 600 s | 3 |
| `IDENT_PERIOD` / WHO-reply min spacing | 1800 s / 60 s | 5.4 |
| IDENT cache | LRU 256 / TTL 2 × `IDENT_PERIOD` | 5.4 |
| Seq window resync | reset after 3 consecutive drops; forget after 3600 s idle | 5.1 |
| WHO request limits | 120 s per target; 30 s aggregate; 600 s broadcast | 5.5 |
| WHO reply jitter | U(0,5) s targeted; U(0, max(30 s, 2 s × peers)) broadcast | 5.5 |
| Soliton c / δ | 0.1 / 0.5 | 6.3 |
| ε tiers (m*) | 0.5 (K≤10) / 0.35 (K≤50) / 0.28 (K>50) | 6.4 |
| R multipliers | 1.25 / 2.1 / 3.0 (+0.5 m* R4) | 6.4 |
| `T_ROUND` | 20 s after last batch symbol accepted by radio | 6.4 |
| `T_STALL` | max(30 s, 8 × EWMA gap), EWMA α = 0.25 (backstop; primary trigger = coverage ⌈0.5·m*⌉ / ⌈0.9·m*⌉) | 6.5 |
| Progress STATUS limits | jitter U(0,5) s, suppress-on-overhear, ≥60 s apart, ≤3/transfer | 6.5 |
| COMPLETE | jitter U(0,3) s, 2nd copy +3 s, 1st-copy-only suppress-on-overhear; tombstone re-answer ≤1/10 s | 6.5 |
| Reassembly TTL | 600 s idle / max(1800 s, 4·R3·T_FRAG/duty) absolute / ≤2 per sender, ≤8 global | 6.7 |
| Tombstones / delivered set | 64 entries / 1800 s · 64 entries / 24 h | 6.7 |
| transfer_id non-reuse window | 1800 s | 6.2 |
| Seen-cache | 512 LRU / 600 s; chat dedup 600 s | 9 |
| Governor | refill = duty; capacity clamp(600·duty, 5 s, 60 s); `MESH_OVERHEAD` 13 B; `N_PRE` 8; `PACING_MIN` 250 ms | 8 |
| Queue lifetimes | P0 30 s · P1 60 s · IDENT/WHO 60 s | 8.3 |
| PBKDF2 iterations | 210 000 | 11.3 |

Fit proofs: PLI 28 · ENC(PLI) 51 · GEOCHAT ≤ 167 (bcast text ≤ 147) · RECEIPT 19 ·
IDENT ≤ 84 · WHO 14 · FRAG 10+8+149 = **167 exact** · XFER_STATUS 23 · OBJENC adds 29 B
to the object (object = payload + 34 B) and 0 B per symbol. All ≤ 167 ✓.

---

## 13. Conformance notes

### 13.1 Requirements checklist

A conforming implementation:

1. Derives every size from `MAX_DATAGRAM` alone; has no second size gate.
2. Never silently drops: every drop/skip/abort is counted and user-visible where a user
   artifact exists (§8.3).
3. Ignores unknown kinds/content types/schemes/scopes/rtypes (count, no error), ignores
   reserved bits, ignores trailing body bytes beyond parsed fields (§4.3) — except
   FRAG, which is size-locked.
4. Treats a length prefix that overruns the payload as malformed → drop + count.
5. Uses explicit-length strings only; invalid UTF-8 renders as U+FFFD, never drops the
   datagram.
6. Implements the fountain math of §6.3 bit-exactly (xorshift32 with logical `>>>`,
   IEEE-754 doubles for the CDF, mod-K-redraw neighbors) and the timers of §12.
7. Java 8 notes: bytes are signed — mask with `& 0xFF`; `>>>` is the required shift;
   `java.util.zip.CRC32`, `Deflater(…, true)` (nowrap), `AES/GCM/NoPadding` +
   `GCMParameterSpec(128, …)`, `PBKDF2WithHmacSHA256` are the only primitives needed.
   iOS notes: zlib `windowBits = −15`; CryptoKit/CommonCrypto AES-GCM with 12-B nonce,
   16-B tag.
8. Passes all golden fixtures (§13.2).

### 13.2 Golden fixtures (MUST ship with the spec; MUST pass)

Location: `docs/payload-spec-fixtures/` (generated before this spec leaves draft).
Prose does not make clean-room ports converge; fixtures do (the Meshtastic iOS deflate
quirk is the cautionary tale).

- `datagrams/*.hex` — encode/decode byte vectors for every kind (PLI, GEOCHAT ×3
  scopes, RECEIPT, IDENT, WHO, XFER_STATUS ± COMPLETE, FRAG systematic + coded, ENC
  wraps).
- `frag_malformed/*.hex` — MUST-drop cases (§6.2): K/obj_len mismatch, oversize
  `sym_idx`, header ENC bit set, wrong datagram length.
- `xorshift32.txt` — seeds {1, 0x6D2B79F5, 0xDEADBEEF, …} → first 16 outputs each.
- `soliton_cdf_K{1,2,4,10,28,50,110,220}.csv` — full μ/CDF tables (16 significant
  digits).
- `symbols_K28/` — a complete worked transfer: 4 KiB object, all R1 symbol datagrams,
  expected decode.
- `deflate/` — input/output pairs (raw DEFLATE, nowrap) for representative CoT XML.
- `crc32.txt`, `kdf_gcm.txt` — CRC check values; PBKDF2 + GCM test vectors (key_id 0,
  known passphrase/channel).

### 13.3 Interop smoke test (before any release)

Two independent implementations MUST demonstrate: PLI both directions (marker renders
with IDENT callsign after WHO); direct chat + delivered receipt; a 4 KiB CoT transfer
decoding at a simulated 50% symbol loss (expect completion inside R2), run with the
governor at **1% duty** (simulated clock acceptable) so the §6.7 absolute-cap
arithmetic is exercised; ENC on/off; a K=1 CoT under 50% loss (expect ≥95% delivery
over the full R1→R3 schedule of 6 sends — the 3 R1 sends alone cap at
1 − 0.5³ = 87.5%); governor pacing at 1% duty with visible ETA.

---

## Appendix A — worked example (PLI)

Sender pubkey prefix `DE AD BE EF`, seq 0x0102, ts 1 800 000 000, lat 51.5074000°,
lon −0.1278000°, alt 36 m HAE, course 90°, speed 1.5 m/s, battery 85%, team Cyan (9),
role Team Member (0):

```
54 4B 00 01  DE AD BE EF  02 01        header (magic, ver 0, kind PLI, sender, seq)
00 D2 49 6B                            ts    = 1800000000
D0 67 B3 1E                            lat   = 515074000
D0 7F EC FF                            lon   = -1278000
0C 04                                  alt   = 1036 (36 m + 1000)
2D                                     course= 45 (90°/2)
03                                     speed = 3 (1.5 m/s × 2)
55                                     batt  = 85
90                                     team_role = Cyan | Team Member
```

28 bytes total. This vector is repeated in `datagrams/pli_basic.hex`.

## Appendix B — design lineage (informative)

Synthesized from a three-proposal design panel: base skeleton and evolution/fixture
contract from the "evolvability" proposal; systematic fountain, m*-calibrated schedule,
timer-bounded feedback FSM, IDENT/WHO, and stock-JCE crypto parameters from
"robustness"; cost-based governor, verified airtime model, PLI skip-not-queue,
object-level CRC amortization, and encrypt-then-fountain from "airtime". Judge-noted
defects resolved here: PLI timestamp restored; all strings explicitly length-prefixed
(making trailing-append sound); R2 arithmetic corrected (⌈2.1·m*⌉); Robust Soliton
fully pinned including the τ(d*) clamp and K=1 case; stall timers rescaled to governor
pacing with overhear-suppression and hard caps; reassembly idle TTL raised to 600 s;
receipts gated to direct chat; chat mirror and gateway prefs default OFF; ENC uses
12-B nonce + full 16-B tag only.

## Review notes

Dispositions of the 2026-07-27 review findings (reviewer order; C = critical,
M = major, m = minor):

1. **OBJ_MAX table contradiction (M) — fixed.** §6.4 max row is now payload
   32 763 B → obj_len 32 768; §6.1 policy caps restated as object caps with derived
   payload maxima.
2. **OBJENC overhead 28 → 29 B (m) — fixed.** §12 fit proof corrected (object =
   payload + 34 B); delta verified: key_id 1 + nonce 12 + tag 16 = 29.
3. **Batch clamp crossing bounds (m) — fixed** together with #11: upper bound wins,
   batch of 0 is legal.
4. **K=1 ≥95%-from-3-sends impossible (m) — fixed.** Criterion restated over the full
   R1→R3 schedule (6 sends, 98.4% at 50% loss); 87.5% ceiling noted.
5. **UTF-8 truncation unspecified (m) — fixed.** §1 now states caps are byte counts
   and senders MUST truncate at a codepoint boundary.
6. **Absolute reassembly TTL below transfer duration (C) — fixed.** §6.7 cap is now
   max(1800 s, 4 × R3 × T_FRAG / duty), computed from K at first symbol; §13.3
   transfer test now runs at 1% duty.
7. **seq re-seed black-holes PLI (C) — fixed.** §3: seq MUST persist; §5.1: window is
   per-sender, PLI-only, forgotten after 3600 s idle, reset after 3 consecutive drops
   (+resync counter).
8. **Global reassembly LRU exhaustion (C) — fixed.** §6.7: ≤2 per sender + ≤8 global,
   reject-not-evict, progress-aware eviction only, buffers committed after 2 symbols.
9. **CRC-fail decode branch unspecified (M) — fixed.** §6.3: no act, no tombstone,
   `crc_fail` counter, retry over a different subset, purge + re-admit after 3.
10. **P3/P4 starvation (M) — fixed.** §8.3: 20% refill floor for active transfers;
    §6.4: wall-clock abort at 2 × displayed ETA with counter + failure UX.
11. **clamp/nextR/aggregation undefined (M) — fixed.** §6.4 step 4: nextR defined,
    unambiguous min/max form, skip when no target remains; per-reporter monotone
    STATUS aggregation (min across current round) and distinct-report R4 gate.
12. **transfer_id reuse (M) — fixed.** §6.2: sender 1800 s non-reuse window; receiver
    reuse-reset after 3 consistent mismatches; §6.7 tombstones are parameter-aware.
13. **Delivery idempotency keyed on transfer_id (M) — fixed.** §6.7 delivered set
    keyed (sender, crc32), 64 LRU / 24 h, checked before dispatch; manual re-send
    reuses transfer_id; tombstone TTL raised to 1800 s.
14. **COMPLETE suppression kills both copies (M) — fixed, premise corrected.** The
    claimed 25% zero-feedback → full-schedule burn was overstated: the existing §6.5
    tombstone re-answer keeps supplying feedback while symbols arrive. The real defect
    (suppression removing loss redundancy on the only feedback path) stands; the
    second copy is now never suppressed.
15. **Unbounded per-sender state (M) — fixed.** IDENT cache LRU 256 / TTL 2 ×
    IDENT_PERIOD; WHO limiter LRU 128 + 30 s aggregate WHO cap; marker/WHO require a
    second datagram or valid IDENT; dedup sets capped at 512; seq window TTL per #7.
16. **Oversize direct GeoChat loses addressing (M) — fixed.** Content type 3 carries
    the §5.2 body verbatim; scope-1 delivery confirmed only by a COMPLETE from `dest`;
    RECEIPT echoes the carried msg_id under §5.3 gating.
17. **atak_uid re-keying rules missing (M) — fixed.** §5.4: stale/remove old uid on
    change, uid_len 0 never reverts, cross-sender uid conflict rejected (+counter),
    resolved uid applies to all kinds; message uids keep hex8(sender).
18. **FRAG field validation unspecified (m) — fixed.** §6.2 first-symbol MUST checks
    (K/obj_len consistency, range, content, ENC=0), sym_idx bound sizes the bitmap;
    malformed fixtures added to §13.2.
19. **Undecryptable ENC undefined (m) — fixed.** §11.2: drop + `enc_undecryptable`
    counter keyed by key_id + UX surface; ENC pref-gated with caps-bit3 warning.
20. **Broadcast-WHO reply implosion (m) — fixed.** §5.5: peer-scaled jitter
    U(0, max(30 s, 2 s × peers)) plus deferral on overhearing ≥3 replies.
21. **data_type receive predicate unstated (m) — fixed (partially).** §2 now defines
    the normative accept set {0xFFFF, official} with drop + counter, and pins senders
    to 0xFFFF until the allocating revision defines the switch; the caps-bit
    allocation and fixture are deferred to that revision (nothing to test until an
    official value exists).

No findings were rejected; all were verified against the text before editing. #14 was
applied with its failure magnitude corrected as noted.
