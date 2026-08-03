# Developing meshcore-TAK

How to build, test, and submit this plugin — and the traps that cost real time, so you don't
rediscover them.

---

## Toolchain

The tree targets **ATAK-CIV 5.6.0** and builds with the `atak-gradle-takdev` plugin. Versions
are pinned to match the 5.x plugin template, because the tak.gov build pipeline runs this
tree's own wrapper with **no arguments** — a stale default here is stamped straight into the
APK and rejected before anything else is looked at.

| | |
|---|---|
| Gradle | 8.14.3 (via `./gradlew`) |
| Android Gradle Plugin | 8.13.0 |
| `compileSdk` | 36 |
| `minSdk` / `targetSdk` | 21 / 34 |
| ATAK API line | 5.6.0 (`ext.ATAK_VERSION`, `app/build.gradle`) |
| takdev | `3.+` |

`org.gradle.jvmargs=-Xmx4096m` is not optional — `lintVital` runs out of memory on the
default heap.

## Getting the SDK

The ATAK-CIV 5.x SDK is distributed through [tak.gov](https://tak.gov) only (free account);
the public GitHub releases stop at 4.6.0.5. Download the 5.6 SDK zip and unzip it so
`sdk-5.6/main.jar` and `sdk-5.6/atak-gradle-takdev.jar` exist.

🛑 **Never commit the SDK.** `sdk*/`, `main.jar`, `atak-gradle-takdev.jar` and `*.keystore`
are all gitignored, and the repo has never contained any of them. Keep it that way.

## Building

```sh
cp local.properties.template local.properties     # fill in SDK path + a signing keystore
./gradlew -PsdkPath=$PWD/sdk-5.6 \
          -Ptakdev.plugin=$PWD/sdk-5.6/atak-gradle-takdev.jar \
          assembleCivDebug
```

The **defaults** (no `-P` flags) are deliberately correct for the tak.gov pipeline. Don't
"tidy" them to match your local layout.

## Testing

The codec, engine and companion-protocol layers are pure JVM — no Android, no device, no SDK:

```sh
./gradlew test
```

That is ~175 tests including `FixtureVerifyTest`, which byte-checks every golden fixture in
`docs/payload-spec-fixtures/` against what the reference implementation regenerates. If you
change a wire format and the fixtures don't move, one of the two is wrong.

`EngineReachabilityTest` is worth understanding before it fails on you. It asserts that every
public entry point on `MctakEngine` and `CompanionClient` either has a caller in
`app/src/main` or an explicit allowlist entry explaining why not. It exists because IDENT
transmission was fully implemented, spec'd, and unit-tested — and nothing ever called it, so
every peer rendered as `MC-XXXXXXXX` and no WHO was answerable. Correctness tests cannot catch
that. If it fails, either wire the method up or document why it's parked.

## Submitting to the tak.gov Third Party Pipeline

Hard-won, five failures' worth:

- Build the source zip with `git archive --format=zip --prefix=meshcore-TAK/ -o <out>.zip HEAD`.
  The **prefix is mandatory** — a flat zip fails validation in about two seconds, and the root
  folder name is what names the APKs.
- Their builder runs `./gradlew` with no `-P` flags, so the defaults must be right and the
  toolchain must match the template. Their image kills Gradle 8.7 with a SAX metadata error.
- The requirements page still says takdev `2.+`. It is stale — trust the template.
- The signed APK arrives in the log bundle named `…-unsigned.apk`. **The name lies.** Check
  with `apksigner verify --print-certs`.

### Always verify the release dex before submitting

A plugin that loads in debug proves nothing about the signed artifact — debug builds don't
minify, so the load path never exercises obfuscated names. ATAK resolves the class named in
`assets/plugin.xml` reflectively by fully-qualified name; if ProGuard renames it, the plugin
installs, shows a valid signature, passes the API check, and then loads **zero extensions**.

```sh
unzip -p <apk> classes.dex | strings | grep -oE "Lcom/atakmap/android/meshcore/plugin/[A-Za-z0-9_$]+;"
```

⚠️ Do **not** anchor that grep on `^L`. `strings` emits a length-prefix byte before each
descriptor, so `grep -E "^Lcom/..."` silently matches nothing and reads as a failure.

`app/proguard-gradle.txt` is the 5.x template's verbatim, which keeps what the 5.x loader
resolves by name and carries no `-repackageclasses` line. Don't replace it with an older
template's.

## ATAK version gating

ATAK's plugin loader is a **minimum**-version gate, not an exact match — a build declaring
5.6.0 loads and runs unmodified on a 5.8.0.0 host. This was confirmed on hardware by
installing a 5.6.0-declared plugin over a running 5.8.0-declared one on an untouched 5.8.0.0
host. One artifact therefore covers 5.6 and newer; there is no build matrix.

The floor is 5.6.0 because tak.gov retail does not go back further.

---

## What is verified on hardware

"Verified" means observed on the device or the radio, not inferred from code.

| Capability | Status |
|---|---|
| Inbound position → map marker, named from IDENT | ✅ |
| Outbound position, automatic beaconing | ✅ |
| Inbound chat → ATAK GeoChat | ✅ |
| Outbound chat → mesh, decoded on a second radio | ✅ |
| Direct (1:1) chat both ways | ✅ |
| Delivery receipt end to end, including ATAK's tick | ✅ |
| Channel list / select / create, key fingerprints | ✅ |
| Refusal to transmit on the Public slot | ✅ |
| Reconnect after link drop (~7 s), reattach after ATAK restart (~1.4 s) | ✅ |
| Repeaters rendered as map infrastructure | ✅ |
| Peers as ATAK contacts with chat bubble and presence | ✅ |
| Plugin runs with the pane closed | ✅ |
| Loads and runs on retail ATAK-CIV, TAK-signed | ✅ |

### Not verified

- **Anything beyond one desk.** Two radios a metre apart, one operator. No multi-hop through
  repeaters, no second operator, no real distance.
- **A true walk-out-of-range drop.** The supervision-timeout path was exercised by powering
  the radio off — same GATT path, different RF behaviour.
- **Outbound IDENT and arbitrary CoT transfer (§6).** Both are wired but have never run on
  hardware. If the §9.4 loop guard is wrong, the failure mode for §6 is a net-wide airtime
  cascade — test with two plugin instances before it reaches anyone else's radio.
- **Position on retail.** Indoors with no GNSS fix, `isUsableFix` correctly suppressed
  beaconing, so the path was never exercised on the retail stack.

---

## Traps — do not rediscover these

**Test with a serial transmitter, not BLE.** A companion-BLE radio advertises briefly then
goes quiet once a session ends, and a reset clears the bond *and* rotates the PIN. That
combination costs more time than any actual bug.

**MeshCore never pushes inbound traffic at you.** The firmware queues it; the client must
fetch (`start_auto_message_fetching`). A listener that doesn't drain reports zero packets no
matter what arrived — indistinguishable from a dead transmitter.

**`RESP_CODE_OK` means the radio accepted the packet for transmission.** Nothing more. Only a
second radio proves anyone heard it.

**`GeoPoint.isValid()` accepts 0,0**, and ATAK's self marker sits there before it has a fix.
Taking it at face value had the beacon ready to report the operator in the Gulf of Guinea,
showing green. See `MeshCoreBridge.isUsableFix`.

**MCTAK is mixed-endian.** `putSender` is big-endian (raw key bytes); everything else is
little. Get it wrong and packets decode into garbage that looks like a range problem.

**ATAK tints tool icons**, so the tile is a mask — an opaque logo renders as a solid white
square. `ic_meshcore_tool.png` is the white-on-transparent silhouette; `ic_launcher.png` is
the full-colour badge shown in Package Mgmt.

**`setMessage()` and `setItems()` fight** in an AlertDialog — the message wins and the list
silently never renders. Build the list as a custom view inside a `ScrollView`.

**🛑 Never post through a View for anything that must run with the pane closed.** A detached
View parks runnables in its own queue until the next attach. Routing inbound datagrams, chat
injection, receipts and the reconnect timer through `templateView.post()` silently froze the
whole plugin whenever the pane was shut, then replayed a 15-minute backlog on reopen. Fixed
with a main-looper `uiHandler`. Any new `templateView.post`/`postDelayed` reintroduces it.

**If inbound goes silent, suspect that freeze first**, then power-cycle the radio. Raw RX-log
pushes bypass the posted path, so logcat keeps showing traffic while decoded data sits
queued — which looks exactly like a radio delivering only raw frames.

**Reinstalling the APK clears ATAK's "loaded" flag** every time. Use
`tools/atak-reload-plugin.sh <adb-serial> [apk]`; it resolves each tap from the view hierarchy
by text/id, so it survives orientation changes that break fixed coordinates.

**Don't diagnose mesh RX with an ad-hoc meshcore-py listener.** Subscribing to
`CHANNEL_MSG_RECV`/`ADVERTISEMENT` and sleeping produced 0 events in 150 s on a radio the
plugin's own engine showed was receiving continuously. Use `tools/raw_drain.py`, which speaks
the serial framing directly.

**meshcore-py cannot see binary channel data (MCTAK).** Its `PacketType` map has no
`RESP_CODE_CHANNEL_DATA_RECV` (27), so the reader silently drops the frame and listen loops
die on `AttributeError` — swallowed, so a live radio looks deaf.

**meshcore-py bug:** `BLEConnection.connect()` returns `self.address` as its success value,
but the `device=` branch never sets it — so a *successful* connect reports
`Failed to connect to device`. Pass `address=` **and** `device=` together.

---

## Known defects

- `tools/mctak_listen.py` under-drains — it fetches one message per push instead of emptying
  the queue, which makes a working transmitter look dead.
- `mctak_beacon.py --listen-after` and `mctak_listen.py` use the broken
  `EventType.CHANNEL_DATA_RECV` name and need the raw approach instead.
- `PUSH_CODE_LOG_RX_DATA` (0x88) is defined but unhandled; frames log as
  `unparseable/unknown frame`.
- `Send to unknown contact meshcore-XXXX` logs on inbound direct chat. It is
  `CommsMapComponent` resolving a network endpoint while relaying our injected chat, not the
  Contacts registry. Non-fatal.
- Peer markers use a fixed 300 s stale window while the beacon interval is operator-selectable
  up to 900 s, so at the longer intervals a peer greys out between beacons. Stale should be
  derived from the observed beacon rate.
- `codemagic.yaml` is disarmed and its SDK matrix still points at 4.6.x. Public CI cannot
  fetch a tak.gov SDK, so it cannot build the shipping configuration as written.

## Deliberately deferred

**Voice** — practical at ~4.4 s airtime for an 8 s codec2 clip and a real differentiator, but
it needs codec2 via JNI and belongs after v1. **Images** — ~26 s of solid transmit for a 5 KB
thumbnail, multiplied by every repeater that relays it. Antisocial on a shared band.
