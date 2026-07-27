# ATAK plugin anatomy & SDK pin

Source: `deptofdefense/AndroidTacticalAssaultKit-CIV` @ tag **4.6.0.5** (newest 4.x on public
GitHub; 5.x SDKs are tak.gov-only). Local checkout: `upstream/ATAK-CIV/` (blobless clone).
Our `app/` module is ported from `plugin-examples/plugintemplate` at this tag.

## Pin decision

`ATAK_VERSION = 4.6.0` (in `app/build.gradle`). The `atakApiVersion` manifest placeholder becomes
`com.atakmap.app@4.6.0.CIV` per flavor — ATAK refuses plugins whose API version doesn't match its
own major.minor, so this defines our compatibility window.

## Template structure (as ported)

- `app/src/main/assets/plugin.xml` — declares lifecycle + tool implementation classes.
- `plugin/MeshCoreLifecycle` (extends `AbstractPluginLifecycle`) — entry point; registers the
  MapComponent.
- `MeshCoreMapComponent` (extends `DropDownMapComponent`) — wires receivers/services/UI.
- `MeshCoreDropDownReceiver` — the plugin's side-pane UI (DropDown).
- `plugin/MeshCoreTool` — toolbar button that opens the DropDown.
- Product flavors: one per ATAK variant (civ, mil, aus, …); we care about **civ**.
- `gradle.properties`: R8 disabled (`android.enableR8=false`) — known plugin constraint.

## SDK resolution (atak-gradle-takdev 2.x, vendored source at `upstream/ATAK-CIV/atak-gradle-takdev`)

Resolution order (`TakDevPlugin.groovy:81-106`):
1. **Autobuilder**: `../../ATAK/app/build/libs/main.jar` (building inside the ATAK repo — not us).
2. **Offline**: looks for `main.jar` in `${rootDir}/../..` or the `sdkPath` property →
   our setup: unzip the 4.6.0.5 SDK release into `sdk/` (gitignored), set `sdkPath=./sdk`.
   The SDK zip ships `main.jar` (compile-time ATAK API), `android_keystore`, javadocs, and
   `atak-gradle-takdev.jar` itself.
3. **Maven**: tak.gov artifactory with credentials (`takrepo.*` in local.properties).

Public-contributor path = offline mode; documented in `local.properties.template`.

## Signing

Both debug and release builds require a configured keystore (`app/build.gradle` throws
"No signing key configured!" otherwise). ATAK-CIV accepts third-party-signed plugins at load
time with a user confirmation ("unofficial plugin") — fine for a community plugin.

## CoT APIs the bridge will use (from ATAK source @ 4.6.0.5)

- **Inject inbound CoT into ATAK** (mesh → map):
  `com.atakmap.android.cot.CotMapComponent.getInternalDispatcher().dispatch(CotEvent)`
  (`CotMapComponent.java:1206-1212`). `getExternalDispatcher()` sends to configured outputs
  (TAK server etc.) — relevant for gateway mode later.
- **Tap outgoing CoT** (map → mesh): `com.atakmap.comms.CommsMapComponent.getInstance()
  .registerPreSendProcessor(...)` — every event ATAK is about to send. This is what the
  Meshtastic plugin actually uses (see meshtastic-plugin/outbound-pipeline.md).
- `com.atakmap.comms.CotServiceRemote` (`connect()`, `setCotEventListener`) — TAK-server-side
  traffic; only needed for gateway mode.
- CoT model classes: `com.atakmap.coremap.cot.event.CotEvent` et al. (in `main.jar`).
