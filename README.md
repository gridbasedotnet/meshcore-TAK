# meshcore-TAK

An [ATAK](https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV) plugin for
[MeshCore](https://github.com/ripplebiz/MeshCore) — bridging MeshCore LoRa mesh radios into TAK
for off-grid position reporting (PLI) and messaging, in the same spirit as the existing
Meshtastic ATAK integration.

> **Status: signed for retail (2026-07-28).** Position and chat move both ways over LoRa,
> verified on hardware — including delivery receipts through to ATAK's tick. Targets ATAK
> **5.5.1**, and the tak.gov Third Party Pipeline has built and **signed** the CIV release
> (signer: TAK Product Center Untrusted Plugin Release; APK in gitignored `dist/`).
> Remaining before release: retail-ATAK smoke test, entitlement/distribution wiring, and an
> off-the-bench field test. **Read `docs/HANDOFF.md` before picking this up.**

## Why

A mature ATAK plugin exists for Meshtastic, but nothing equivalent exists for MeshCore.
This project fills that gap and will be released publicly.

## Planned architecture (draft — see `docs/architecture.md`)

```
ATAK core ──(plugin API / CotService)── meshcore-TAK plugin ──(BLE / USB serial)── MeshCore companion radio
```

- **TAK side:** standard ATAK plugin (`IPlugin` lifecycle + MapComponent) built against the
  **5.5** ATAK-CIV SDK, consuming/producing Cursor-on-Target (CoT) events.
- **Mesh side:** MeshCore *companion protocol* client over **BLE** (USB serial later), implemented
  in the plugin — MeshCore's Android app does not expose an IPC surface the way the Meshtastic app
  does, so the plugin talks to the radio directly.
- **Bridging: full CoT forwarding.** Compact hand-packed codecs for high-frequency types
  (PLI, GeoChat), plus a generic compressed+fragmented path for arbitrary CoT — CoT XML is far
  too verbose to put on LoRa raw.

**License:** GPL-3.0 (see `LICENSE`).

## Repository layout

```
app/                 ATAK plugin module (ATAK-CIV 5.5 IPlugin scaffolding; template-derived).
upstream/            Gitignored working checkouts of the upstream repos.
docs/
  architecture.md    Design doc — living document, includes open questions.
  protocol-notes.md  Reverse-engineering notes on the MeshCore companion protocol.
  HANDOFF.md         START HERE — current state, what is verified, and what to do next.
  channels.md        Operator guide: setting up an encrypted channel between two radios.
  chat.md            Chat both ways between ATAK GeoChat and the mesh.
  reference/         Distilled notes from the three upstream repos (not vendored source).
    meshcore/
    atak/
    meshtastic-plugin/
```

## Building

The plugin targets ATAK-CIV **5.5.1** and builds with the `atak-gradle-takdev` plugin in
offline mode (toolchain matches the 5.5 plugintemplate: Gradle 8.13, AGP 8.8.2, compileSdk 35):

1. Download the ATAK-CIV 5.5 SDK zip from [tak.gov](https://tak.gov) (free account — 5.x SDKs
   are not on public GitHub) and unzip it into `sdk-5.5/` (gitignored) so `sdk-5.5/main.jar`
   and `sdk-5.5/atak-gradle-takdev.jar` exist. 🛑 Never commit the SDK.
2. `cp local.properties.template local.properties` and fill in your Android SDK path and a
   signing keystore (instructions inside).
3. `./gradlew -PsdkPath=$PWD/sdk-5.5 -Ptakdev.plugin=$PWD/sdk-5.5/atak-gradle-takdev.jar assembleCivDebug`

The build **defaults** (no `-P` flags) are deliberately correct for the tak.gov Third Party
Pipeline, which runs `assembleCivRelease` with this tree's own wrapper and no arguments —
see `docs/HANDOFF.md` for the full submission recipe. Codemagic's push trigger is disarmed
(public CI cannot fetch the tak.gov SDK); re-arm by supplying it as a secure file.

## ATAK compatibility — read before installing

| You have | Will it load this plugin? |
|---|---|
| **Retail ATAK-CIV 5.5** (Play Store / tak.gov release) | **Yes — the tak.gov-signed release APK only** (the pipeline-signed build in `dist/`). Locally-built APKs are refused regardless of version. |
| **SDK developer build** (`atak.apk` inside the 5.5 SDK zip) | Yes — debug or release, locally signed; this is the development path. |
| Any ATAK on a different API line (incl. 4.x) | No — ATAK rejects the API-version mismatch. The last 4.6-targeted tree is commit `8c95e0d`. |

Install the host first, launch it once, then install the plugin and load it via
Settings → TAK Package Mgmt.

For on-air testing you'll need a MeshCore companion device (e.g. Heltec V3, RAK4631, T-Deck).

## Upstream references

- MeshCore: https://github.com/ripplebiz/MeshCore
- ATAK-CIV: https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV
- Meshtastic: https://github.com/meshtastic (firmware, protobufs, ATAK plugin)
