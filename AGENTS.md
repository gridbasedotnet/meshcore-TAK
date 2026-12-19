# meshcore-TAK — agent guide

## What this is

An ATAK (Android Team Awareness Kit) plugin that bridges MeshCore LoRa companion radios into TAK:
position reports (PLI) and GeoChat both ways, encrypted channel management, delivery receipts,
repeaters drawn on the map. It talks to the radio directly over BLE (USB serial later). It is
meant for public release; the tak.gov Third Party Pipeline has signed CIV release builds.
GPL-3.0. **Read `docs/HANDOFF.md` before changing anything**: it holds what is verified on
hardware, the known traps, and the release recipe.

## Stack and commands

Java Android plugin, Gradle wrapper, built with the `atak-gradle-takdev` plugin in offline mode.
`app/build.gradle` defaults `ATAK_VERSION` to **5.8.0** (the current target; the README still
says 5.5.1 in places, and the top of `HANDOFF.md` still says 4.6: the 5.8 pivot notes further
down in `HANDOFF.md` are the current state).

- Debug build (5.5 SDK example from the README; swap `sdk-5.5` for `sdk-5.8` for the current target):
  `./gradlew -PsdkPath=$PWD/sdk-5.5 -Ptakdev.plugin=$PWD/sdk-5.5/atak-gradle-takdev.jar assembleCivDebug`
- Release: the tak.gov pipeline runs `assembleCivRelease` with no `-P` flags, so the build
  **defaults must stay correct for that pipeline**. Don't change defaults casually.
- Unit tests (JVM, no device): `./gradlew ... testCivDebugUnitTest` (same `-P` flags as above).
  Tests live in `app/src/test/java/com/atakmap/android/meshcore/` (codec, companion protocol, engine).
- Build only on the desktop (Gridbase-Mint): the field laptop has no JDK or Android SDK.
- Bench tools in `tools/`: `atak-reload-plugin.sh <adb-serial> [apk]` (reinstalling clears ATAK's
  "loaded" flag), Python BLE helpers (`mctak_listen.py --ble <addr>`, `mctak_beacon.py`,
  `mctak_channels.py`, `send_receipt.py`, `raw_drain.py`). HANDOFF notes some have a broken event name.
- CI: `codemagic.yaml`. The push trigger is **disarmed** (public CI cannot fetch the tak.gov-only
  5.x SDK); its matrix still lists 4.x SDKs. Manual start only.

## Layout

- `app/` — the plugin module. Source in `app/src/main/java/com/atakmap/android/meshcore/`
  (`plugin/` ATAK lifecycle + UI, `mctak/` LoRa payload codecs, `companion/` + `companion/ble/`
  MeshCore companion protocol client, `engine/` rate governor). `app/src/gov/` flavor resources.
- `docs/` — `HANDOFF.md` (start here), `architecture.md`, `protocol-notes.md`, `payload-spec.md`
  + `payload-spec-fixtures/`, `channels.md`, `chat.md`, `reference/` (distilled upstream notes).
- `tools/` — bench scripts (above). `branding/` — logos and preview PNGs.
- Gitignored, not source: `sdk/` (4.6 SDK), `sdk-5.5/`, `sdk-5.8/` (tak.gov SDK zips unpacked),
  `upstream/` (working checkouts of MeshCore/ATAK/Meshtastic), `.takdev/`, `dist/` (signed APKs
  and ProGuard mappings), `build/`.

## Target hardware

Android EUDs running ATAK-CIV (HANDOFF names a Ulefone RugKing 3 Pro) paired over BLE to MeshCore
companion radios (Heltec V3, RAK4631, T-Deck). Hosts and network: see
`/home/gridbase/Homeserver/docs/agent-index.yml`.

## Secrets

- `local.properties` (gitignored; template in `local.properties.template`): `sdk.dir`,
  `takdev.plugin`, `sdkPath`, `takDebugKeyFile` / `takDebugKeyFilePassword` / `takDebugKeyAlias` /
  `takDebugKeyPassword`, the matching `takRelease*` keys, optional `takrepo.url/user/password`.
- Keystores: `debug.keystore` at the repo root, `android_keystore` inside the SDK dirs. All
  `*.keystore` / `*.jks` are gitignored. Never commit or print them.
- Codemagic env group `code_signing`: `DEBUG_KEYSTORE_B64`, `DEBUG_KEYSTORE_PASSWORD`.
  Optional `TAKREPO_URL`, `TAKREPO_USER`, `TAKREPO_PASSWORD`.

## Gotchas

- 🛑 **Never commit any ATAK SDK** (`main.jar`, `atak-gradle-takdev.jar`, `atak.apk`, SDK zips).
  5.x SDKs are tak.gov-licensed. Never commit `dist/` APKs.
- A plugin only loads into an ATAK host with the **same API version**. Retail ATAK accepts only the
  tak.gov-signed APK; locally signed builds load only into the SDK developer `atak.apk`.
- Release builds must keep the `IPlugin` class the loader looks up by name (ProGuard keep rules).
- 🛑 This repo is **not Syncthing-mirrored** (per HANDOFF): GitHub is the only link between the
  desktop and laptop clones. `git fetch` and compare with `origin/main` before editing.
- Radio: never transmit MCTAK on the Public channel (slot 0); the plugin refuses it on purpose.
  On-air tests are LoRa ISM-band; follow the radio's regional preset.
- `upstream/` and `docs/reference/` are third-party material: read, don't edit or vendor.

Global rules: see ~/.config/opencode/AGENTS.md and ~/.claude/CLAUDE.md.
