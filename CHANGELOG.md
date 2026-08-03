# Changelog

All notable changes to meshcore-TAK are recorded here. Format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versioning follows
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Git history was the changelog until the first public release; this file starts there.

**A note on what "released" means here.** A release is an APK signed by the TAK Product Center
third-party pipeline — that signature is what retail ATAK will load, and producing one requires
a submission round-trip. Changes sitting in `Unreleased` are in the source tree but are **not**
in any signed artifact, and no installed plugin has them.

---

## [Unreleased]

Not yet submitted for signing. These changes warrant a version bump in `ext.PLUGIN_VERSION`
before the next submission.

### Added

- **Outbound IDENT (§5.4).** The plugin now announces its callsign on channel join, every
  30 minutes, and whenever the operator's callsign changes. It also makes WHO replies possible
  for the first time — sending an IDENT installs the engine's reply template.
- **Arbitrary CoT over the mesh (§6), both directions.** Markers, waypoints and drawings the
  operator sends are classified, DEFLATE-compressed and carried on the fountain-coded transfer
  path; inbound objects are parsed and dispatched onto the map.
  ⚠️ **Not yet verified on hardware.** Unit-tested only.
- **§9.4 loop guard.** Every event the plugin injects into ATAK is stamped with a `__meshcore`
  detail child, and all inbound dispatch is routed through one helper so a new inbound kind
  cannot forget it. This was a documented prerequisite of the outbound classifier that had
  never been implemented; without it, relayed objects would echo back onto the mesh.
- **`EngineReachabilityTest`.** Asserts that every public entry point on `MctakEngine` and
  `CompanionClient` has a caller in `app/src/main` or an explicit allowlist entry. It exists
  because IDENT transmission was implemented, spec'd and unit-tested while nothing called it —
  correctness tests cannot catch unreachable capability.
- **Public CI** (`.github/workflows/tests.yml`) running the codec, engine and protocol tests on
  a plain JDK. The ATAK SDK is tak.gov-gated so public CI can never run the full build, but
  these layers carry no Android dependency by design.
- `CONTRIBUTING.md` and `SECURITY.md`.
- SPDX headers on all 75 source files, per the rule `COPYRIGHT.md` had already set.

### Fixed

- **The engine was never told a session had ended.** `MctakEngine.onSessionDown()` had no
  caller, so after a BLE drop the engine kept believing it was live and accepting sends for a
  radio that was gone. Now called off the UI-posted path, so it takes effect immediately.
- **The classifier could not recognise our own SA marker.** `setSelfMarkerUid` was never
  called, leaving `DROP_SELF_MARKER` inert. With the §10 tap now armed, ATAK's routine
  self-position broadcast would otherwise have been fountain-coded onto LoRa alongside the PLI
  beacon that already carries it.
- **`./gradlew test` did not compile.** `ClientTest.RecordingListener` was missing
  `onChannelInfo`, added to the `CompanionClient.Listener` interface earlier without updating
  the test double.

### Changed

- Copyright holder recorded as **Off-Grid Cyberdeck LLC (d/b/a GRIDBASE)** across source
  headers, `COPYRIGHT.md` and `CLA.md`, replacing the unexecuted Castrum Holdings designation.
  A trading name cannot hold or grant rights, so notices never use "GRIDBASE" alone.
- IDENT advertises `CAP_FRAG_RX` now that inbound objects reach the map. `CAP_ENC` stays unset
  — see Security below.
- `docs/HANDOFF.md` → `docs/DEVELOPING.md`, rewritten as a contributor guide and stripped of
  infrastructure identifiers, host addresses, internal document paths and a tester's name.
- `docs/BETA-GUIDE.md` → `docs/INSTALL.md`, with beta-tier download gating replaced by GitHub
  Releases.
- `README.md` corrected — it described ATAK 5.5.1, Gradle 8.13, AGP 8.8.2 and `compileSdk 35`
  against a tree targeting 5.6.0 on Gradle 8.14.3, AGP 8.13.0 and `compileSdk 36`.
- Trademark reservation added: the GPL covers the code, not the **GRIDBASE** or
  **MeshCore TAK** names or the `branding/` marks.
- `codemagic.yaml` marked as unable to build the shipping configuration — it is disarmed and
  its SDK matrix still points at 4.6.x.

### Removed

- `docs/beta-setup-guide.html` — superseded by `docs/INSTALL.md` and carrying obsolete
  distribution gating.

### Security

- **Payload encryption (§7 ENC/OBJENC) is implemented but unreachable.** `setEncKey` has no
  caller because there is no key-management UI, so confidentiality rests entirely on the
  MeshCore channel pre-shared key. Documented in `SECURITY.md` and in the reachability
  allowlist rather than left implicit.

---

## [1.0.0] — 2026-07-30

First release distributed to testers. Signed by the TAK Product Center third-party pipeline
and confirmed loading and running on retail ATAK-CIV.

### Added

- **MeshCore companion-protocol client** over BLE (Nordic UART), with session handshake,
  firmware-version gating, offline-queue drain, and unattended reconnect — ~7 s after a link
  drop, ~1.4 s to reattach after an ATAK restart.
- **MCTAK wire format**, specified normatively in `docs/payload-spec.md` with golden fixtures
  byte-verified on every test run: a 10-byte common header, 28-byte position reports, GeoChat
  with gated receipts, IDENT/WHO identity kinds, and a systematic LT fountain code for
  arbitrary objects.
- **Position both directions.** Inbound reports become map markers; outbound beacons on an
  operator-selectable timer taken from ATAK's self marker, so the radio needs no GPS.
  Beaconing is suppressed without a usable fix rather than reporting a wrong location.
- **Chat both directions through ATAK's own GeoChat**, including real 1:1 conversations and
  delivery receipts that draw ATAK's tick.
- **Mesh peers as ATAK contacts** with the native chat bubble and presence, and repeaters
  rendered as map infrastructure.
- **Encrypted channel management** from the pane — list, select, create — with SHA-256 key
  fingerprints so two operators can confirm they hold the same key without exchanging it.
- **Airtime governor.** LoRa time-on-air computed from the radio's own SF/BW/CR and spent from
  a token bucket, with priority classes per `docs/payload-spec.md` §8.
- Refusal to transmit MCTAK on channel slot 0 (Public) by design.

### Fixed

- **Closing the plugin pane silently froze the entire plugin.** Inbound datagrams, chat
  injection, receipts and the reconnect timer were posted through the pane's `View`, which
  parks runnables until the next attach; reopening replayed a 15-minute backlog at once. Now
  on a main-looper handler.
- **Release builds loaded zero extensions.** The 4.6-era ProGuard configuration renamed the
  `IPlugin` class that `assets/plugin.xml` names by fully-qualified name for ATAK's reflective
  lookup. Debug builds do not minify, so every hardware test to date had passed. Adopting the
  5.x template's ProGuard rules fixed it.
- **The plugin refused to install on ATAK 5.6 hosts.** The manifest declared a 5.8.0 API
  floor; lowered to 5.6.0, which is as far back as tak.gov retail goes. ATAK's loader is a
  minimum-version gate, so one artifact covers 5.6 and newer.
- Mesh peers rendered with a plug icon and no way to open a conversation — replaced the
  `PluginConnector` with a `GeoChatConnector`.
- Replies to a mesh peer went out as broadcast rather than direct, which meant they could
  never come back as a delivery receipt.
- The position-interval picker rendered no choices, then only two of six.

### Known issues

- Peer markers use a fixed 300 s stale window while the beacon interval is selectable up to
  900 s, so at the longer intervals a peer greys out between beacons.
- Voice and imagery are deliberately not implemented — see `docs/FEATURES.md`.
- Verified on a bench only: two radios, one operator, no multi-hop and no real distance.

### Earlier signed builds

Three pipeline-signed artifacts preceded 1.0.0 and are tagged in this repository. None should
be used. `signed-cab89db` (ATAK 5.5) and `signed-e7ff7fb` (ATAK 5.8) both carried the
minification defect above and load zero extensions. `signed-5d833dc` fixed it and was the
first build confirmed running on a retail host, but declares a 5.8.0 floor and will not
install on 5.6 or 5.7.

[Unreleased]: https://github.com/gridbasedotnet/meshcore-TAK/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/gridbasedotnet/meshcore-TAK/releases/tag/v1.0.0
