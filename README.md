# meshcore-TAK

An [ATAK](https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV) plugin for
[MeshCore](https://github.com/ripplebiz/MeshCore) — bridging MeshCore LoRa mesh radios into TAK
for off-grid position reporting (PLI) and messaging, in the same spirit as the existing
Meshtastic ATAK integration.

> **Status: pre-alpha / scaffolding.** The plugin is being reverse-engineered from the official
> MeshCore, ATAK-CIV, and Meshtastic sources. Nothing builds yet.

## Why

A mature ATAK plugin exists for Meshtastic, but nothing equivalent exists for MeshCore.
This project fills that gap and will be released publicly.

## Planned architecture (draft — see `docs/architecture.md`)

```
ATAK core ──(plugin API / CotService)── meshcore-TAK plugin ──(BLE / USB serial)── MeshCore companion radio
```

- **TAK side:** standard ATAK plugin (lifecycle + MapComponent) built against a **4.x** ATAK-CIV
  SDK baseline, consuming/producing Cursor-on-Target (CoT) events.
- **Mesh side:** MeshCore *companion protocol* client over **BLE** (USB serial later), implemented
  in the plugin — MeshCore's Android app does not expose an IPC surface the way the Meshtastic app
  does, so the plugin talks to the radio directly.
- **Bridging: full CoT forwarding.** Compact hand-packed codecs for high-frequency types
  (PLI, GeoChat), plus a generic compressed+fragmented path for arbitrary CoT — CoT XML is far
  too verbose to put on LoRa raw.

**License:** GPL-3.0 (see `LICENSE`).

## Repository layout

```
app/                 ATAK plugin module, ported from the official ATAK-CIV 4.6.0.5 template.
upstream/            Gitignored working checkouts of the upstream repos.
docs/
  architecture.md    Design doc — living document, includes open questions.
  protocol-notes.md  Reverse-engineering notes on the MeshCore companion protocol.
  reference/         Distilled notes from the three upstream repos (not vendored source).
    meshcore/
    atak/
    meshtastic-plugin/
```

## Building

The plugin module (`app/`) is ported from the official ATAK-CIV **4.6.0.5** plugin template and
builds with the `atak-gradle-takdev` plugin in offline mode:

1. Download the ATAK-CIV 4.6.0.5 SDK zip from the
   [ATAK-CIV releases page](https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV/releases/tag/4.6.0.5)
   and unzip it into `sdk/` (gitignored) so `sdk/main.jar` and `sdk/atak-gradle-takdev.jar` exist.
2. `cp local.properties.template local.properties` and fill in your Android SDK path and a
   signing keystore (instructions inside).
3. `./gradlew assembleCivDebug`

For on-air testing you'll need a MeshCore companion device (e.g. Heltec V3, RAK4631, T-Deck).

## Upstream references

- MeshCore: https://github.com/ripplebiz/MeshCore
- ATAK-CIV: https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV
- Meshtastic: https://github.com/meshtastic (firmware, protobufs, ATAK plugin)
