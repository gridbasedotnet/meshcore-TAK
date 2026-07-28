# meshcore-TAK

An [ATAK](https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV) plugin for
[MeshCore](https://github.com/ripplebiz/MeshCore) — bridging MeshCore LoRa mesh radios into TAK
for off-grid position reporting (PLI) and messaging, in the same spirit as the existing
Meshtastic ATAK integration.

> **Status: working on a developer build of ATAK; not yet shippable.** Position and chat move
> both ways over LoRa, verified on hardware. It targets ATAK **4.6.0** and loads only on an SDK
> developer build — retail ATAK needs the 5.x port and tak.gov signing first.
> **Read `docs/HANDOFF.md` before picking this up.**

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
  HANDOFF.md         START HERE — current state, what is verified, and what to do next.
  channels.md        Operator guide: setting up an encrypted channel between two radios.
  chat.md            Chat both ways between ATAK GeoChat and the mesh.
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

CI (Codemagic, `codemagic.yaml`) builds a **matrix** — one plugin APK per supported ATAK API
line, currently `4.6.0` and `4.5.1` — by overriding
`-PatakApiVersion=<maj.min.patch> -PsdkPath=<sdk dir> -Ptakdev.plugin=<takdev jar>` per axis.
The same flags work locally against a second unzipped SDK.

## ATAK compatibility — read before installing

| You have | Will it load this plugin? |
|---|---|
| **Retail ATAK-CIV** (Play Store / tak.gov release) | **Never.** Retail hosts only load plugins signed through the tak.gov plugin-signing program, regardless of version. |
| **SDK developer build** (`atak.apk` inside the SDK zip) matching the plugin's API version | Yes — this is the development path. |
| SDK developer build of a *different* API line | No — ATAK rejects the API-version mismatch. |

Pairing rule: `…-4.6.0-civ-debug.apk` needs the 4.6.0.5 SDK's `atak.apk`;
`…-4.5.1-civ-debug.apk` needs the 4.5.1.13 SDK's. Install the host first, launch it once,
then install the plugin. The manual `sdk-hosts` CI workflow publishes the dev-host APKs.

Note on 5.x: public GitHub SDK releases stop at 4.6.0.5 — all 5.x SDKs are distributed via
[tak.gov](https://tak.gov) (free account). A 5.x matrix axis is planned once tak.gov
artifactory credentials are available to CI (and will likely require a Gradle/AGP upgrade;
the takdev "online mode" hooks for it already exist in `app/build.gradle`).

For on-air testing you'll need a MeshCore companion device (e.g. Heltec V3, RAK4631, T-Deck).

## Upstream references

- MeshCore: https://github.com/ripplebiz/MeshCore
- ATAK-CIV: https://github.com/deptofdefense/AndroidTacticalAssaultKit-CIV
- Meshtastic: https://github.com/meshtastic (firmware, protobufs, ATAK plugin)
