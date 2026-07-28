# MCTAK runtime engine (M3a) — architecture

Pure-JVM (Java 8, zero `android.*`) runtime for docs/payload-spec.md, package
`com.atakmap.android.meshcore.engine`. Sits between `companion.CompanionClient` (M2) and
the future ATAK glue (M3b). The facade `MctakEngine` is **complete**; the three components
behind it are interfaces to be filled by their owning agents.

## Components and ownership

| Component (interface, done) | Impl to write | Owner | Responsibility (spec §§) |
|---|---|---|---|
| `MctakEngine` (facade) | — | done | Wiring; §3 header/seq; §3/§9-ordered inbound pipeline; §11.2 ENC seal/open; §6.1 object build/parse; §7 compression; §5.2 overflow split; §5.3 delivered-receipt trigger; §5.5 WHO-reply scheduling |
| `AirtimeGovernor` | `TokenBucketGovernor.java` | governor | §8.1 cost model, §8.2 token bucket/duty, §8.3 queues + strict-priority drain + 20% transfer floor + PACING_MIN; sole caller of `DatagramSink` |
| `DedupTables` | `LruDedupTables.java` | dedup | §9.1/9.3 dedup, §5.1 PLI window, §5.4 IDENT cache/peer directory/re-key, §5.5 WHO limits + reply policy, §5.3 once-gate. Pure state machine: `nowMillis` passed in, no scheduling |
| `OutboundClassifier` | `CotOutboundClassifier.java` | dedup | §10 tap classification (self-marker / loop-marker / chat-path / pref drops; else TRANSFER_COT) |
| `TransferEngine` | `FountainTransferEngine.java` | transfer | §6.4 sender FSM (rounds, batch formula, STATUS aggregation, starvation guard, re-send); §6.2/6.5/6.7 receiver (param pinning, caps, decode + CRC retry/purge, COMPLETE/progress STATUS, tombstones, delivered set) |

Each owner also writes `app/src/test/java/.../engine/<Impl>Test.java` (JUnit 4,
hand-rolled fakes, fake `EngineClock`/`Scheduler` — see `companion.ClientTest` style).
Shared constants: **all** behavior numbers live in `EngineParams` (append there, don't
inline); wire constants stay in `mctak.Mctak`. Counters: report via `EngineCounter.Sink`
given in `init`; the enum is append-only.

## Data flow

Inbound: `CompanionClient.Listener.onChannelData` → glue → `engine.onDatagram` →
channel/data_type gate (§2) → `Header.parse` (§3) → self-echo → `dedup.checkAndMarkSeen`
(§9.1) → ENC open (§11.2) → kind dispatch:
PLI/GEOCHAT/RECEIPT/IDENT/WHO → `DedupTables` gates → `EngineListener` events (+ §5.3
delivered receipt, §5.5 WHO reply/unknown-sender WHO);
FRAG (after `Frag.validate`) / XFER_STATUS → `TransferEngine` → on decode+CRC →
facade parses/decrypts/decompresses → `onInboundObject` (content 0/1/2) or the chat
path (content 3).

Outbound: glue → `engine.send(SendRequest)` (or typed `sendX`) → PLI/chat/receipt/
IDENT/WHO encoded (+ ENC seal) → `governor.enqueue(OutboundDatagram)`; oversize chat and
classified CoT → compress (§7) → object (§6.1) → `transfer.startOutbound` (P3) →
governor **pulls** FRAG frames via `TransferSource.pollFrame` → `DatagramSink.send(ch,
datagram)` → glue adapter → `CompanionClient.sendChannelData(ch, DATA_TYPE_DEV, d)`.
`sink.send == false` (not READY / refused): don't debit tokens, retry later.
"Accepted by the radio" for the §6.4 T_ROUND timer = sink acceptance (RESP_CODE_OK
correlation is a possible M4 refinement).

## Threading (fixed)

Single-threaded by lock, exactly like `CompanionClient`: every facade entry point is
`synchronized (engine)`; the facade wraps the injected `CompanionClient.Scheduler` so
every component timer task takes the same lock before running. Components: **no locks,
no blocking, no threads**; use only the `EngineClock`/`Scheduler` from `init`.
`EngineListener` callbacks run under the lock (reentrant re-entry allowed, blocking not).
`EngineClock.nowMillis` is monotonic (all TTLs/timers); `epochSeconds` only stamps
outbound `ts`.

## Integration points

- `mctak/`: reuse everything — `Header`/kind codecs, `Frag.validate`, `FountainEncoder`/
  `FountainDecoder`/`FountainMath`/`Soliton`/`Xorshift32` (§6.3 math: never reimplement),
  `MctakObject`/`MctakCrypto`/`DeflateCodec`, `MctakParseException` →
  `EngineCounter.forParse`.
- `companion/`: `SelfInfo` (radio params → governor; pubkey → sender id),
  `ChannelDataRecv` (inbound), `CompanionClient.Scheduler` (time). The send path is only
  the narrow `DatagramSink` — tests fake it; the engine never calls `CompanionClient`.

## Deferred to the glue (M3b) — engine explicitly does not do these

PLI beacon cadence + ATAK locationReporting throttle (§5.1); periodic/triggered IDENT
(§5.4 — engine only rate-limits and answers WHO); seq persistence (`currentSeq()`
out, `initialSeq` in); CoT well-formedness check and §9.4 loop-marker injection on
inbound + MapItem strip on outbound (classifier only *detects* the marker); chat/receipt
hook interception (tap `b-t-f*` → `DROP_CHAT_PATH`; revisit if hooks prove
insufficient); ts-staleness rendering (§3); prefs UI; counter aggregation/debug UI.
