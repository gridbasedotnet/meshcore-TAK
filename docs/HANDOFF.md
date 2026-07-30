# Handoff — where this stands and what to do next

**Written 2026-07-29 after the session that took the plugin from a template stub to a
working two-way mesh bridge; updated the same night after the hardware-verification
session that closed the chat loop.** Read this before picking the work back up.

---

## The one-paragraph version

The plugin works. Position and chat move in both directions between ATAK and MeshCore LoRa
radios, encrypted channels are manageable from the pane, position beacons automatically,
dropped links recover unattended, and 25 DFW repeaters render as infrastructure on the map.
All of that is **verified on real hardware**, not just compiled. What it is **not** is
shippable: it targets ATAK **4.6.0** and runs only on an SDK **developer build** of ATAK.
No customer can install it until the 5.x port and tak.gov signing are done, and those are
the whole critical path.

---

## What is verified on hardware

Verified means observed on the device or the radio, not inferred from code.

| Capability | Evidence |
|---|---|
| Inbound position → map | `PLI BEEF0003 -> map 32.93460, -97.07810`, marker named from IDENT |
| Outbound position | `sending PLI … on slot 1` + `RESP_CODE_OK` from the radio |
| Automatic beaconing | fired at +5 s then every 30 s, `RESP_CODE_OK` each time |
| Inbound chat → ATAK GeoChat | message appeared in All Chat Rooms, operator confirmed |
| Outbound chat → mesh | `mesh tx [All Chat Rooms]: test`, decoded on a second radio: `rx GEOCHAT from 7825567D 'proof one'` |
| Channel list / select / create | slots + key fingerprints listed; created a channel, read it back from the radio |
| Public-channel refusal | `slot 0 is Public — refusing to transmit MCTAK there` |
| Reconnect after a drop | BT off → on, back in **7 s**, unattended |
| Reattach after ATAK restart | last radio reconnected in **1.4 s** |
| Repeaters on the map | 25 mapped with real coordinates |
| Peers as ATAK contacts | `MOBILE` appeared in the contact list with a presence dot |
| Phone-derived GPS | radios need no GPS of their own; position comes from ATAK's self marker |
| Chat bubble on mesh contacts | `MAESTRO` row renders ATAK's own chat icon + presence dot, incl. from a cold contact registry (2026-07-28, Ulefone + GRIDBASE-HT) |
| Typed direct reply → mesh | typed in ATAK's chat window; pane logged `mesh tx direct 8F35FA67`; decoded on `GRIDBASE-BASE` over the air: `GEOCHAT from 7825567D scope=1 dest=8F35FA67 'raw drain proof'` |
| Delivery receipt end to end, incl. the tick | RECEIPT sent from the base radio; phone logged `delivered — MAESTRO got msg 14a54dad` and **ATAK drew the circled-check on the message row** |
| Plugin runs with the pane CLOSED | after the `uiHandler` fix: inbound chat and receipts processed in real time with the drop-down shut (previously frozen — see traps) |
| Supervision-timeout drop schedules a retry | radio power-off → `session down: GATT disconnected, status=8` → `link lost — retrying in 5s` → reattached |
| **RETAIL 5.8 — plugin loads and runs** | 2026-07-29, ATAK-CIV 5.8.0.0 (31ad553) + TAK-signed `5d833dc`: `Loaded plugin … extension count: 2`, `MeshCoreMapComponent: registering the plugin filter`, Package Mgmt `✅ Loaded/Current` |
| **RETAIL — BLE session + channel provisioning** | `Session ready — fw v1.16.0-07a3ca9`; pane lists `channel 1: GRIDBASE OPS key-fp 9da9f79e988e` |
| **RETAIL — outbound chat over real RF** | ATAK `All Chat Rooms` → `mesh tx broadcast …: twoway1` → decoded on a *separate* radio/host: `rx GEOCHAT from 2730782D seq 29927 'twoway1'` |
| **RETAIL — inbound direct chat over real RF** | `rx IDENT from BEEF0002 seq 1 12.3 dB` → `rx CHAT … 12.5 dB` → `chat MOBILE-FE [MOBILE-FE]: inbound1` — direct scope, 1:1 conversation, NOT All Chat Rooms |
| **RETAIL — auto-reattach after app restart** | force-stopped and relaunched ATAK; plugin reconnected to its last radio unaided |
| **Live mesh RX** | 5× `channel text received` from other DFW nodes over ~35 min |

## What is NOT verified

- **Anything beyond one desk.** Two radios, ~1 m apart, one operator. No multi-hop through
  repeaters, no second operator, no distance. (A true walk-out-of-range drop is also still
  untested — the supervision-timeout path was exercised by powering the radio off, which
  is the same GATT path but not the same RF behaviour.)
- **The delivery receipt on retail.** The 2026-07-29 direct-scoped inbound message reached
  ATAK correctly, but the far end saw `listen : done, 0 datagram(s)` in 45 s and no receipt
  line appeared in the pane log. Verified on the 5.5 dev host, NOT re-verified on retail.
- **Position/PLI on retail.** The phone had no GNSS fix indoors (`Position ●` red,
  `auto position off`), so `isUsableFix` correctly suppressed beaconing and the position
  path was never exercised on the retail stack.

## Range: an observation, NOT yet a conclusion (2026-07-29)

⚠️ **The distance between the test site and the house was never established**, so do not read
a link-budget lesson into this. An earlier draft of this section asserted "~10 km"; that
figure was invented and has been removed. The self position on the phone that day was
**manually set** (no GNSS indoors) to `28.42034, -96.99551` — a Gulf-coast coordinate ~300 km
from the DFW mesh — so it is NOT evidence of where the radio physically was either.

From an indoor work site, with HT-2 (1 W handheld, indoors):

- **RX works.** The plugin logged 5 `channel text received` from other DFW nodes over
  ~35 minutes, and mapped `NAS JRB 1W Repeater`, `GRIDBASE RPT WEST` and four others.
- **TX did not reach home.** Two independent transmissions — an operator-triggered advert
  and a `send_chan_msg` on ch0 Public, the latter returning `EventType.OK` from the radio —
  produced nothing at `GRIDBASE-BASE`, which was demonstrably hearing other DFW nodes at
  the same time (`rx ch0 FlipperNode`, `rx ch0 NeuralMeshTX_v3`, `rx ch0 Dhovin`).

Two readings fit that evidence and this session could not separate them: (a) a genuine
one-way asymmetry — a handheld indoors hears distant repeaters but cannot reach them; or
(b) the site was simply out of range of the home node, in which case there was never a path
and nothing about antennas or elevation would have helped. Establish the actual distance
before drawing either conclusion. What IS solid: the radio accepted every transmission
(`EventType.OK`), and RX worked throughout — so a silent far end here is a propagation
question, never evidence of a plugin fault.

⚠️ **Do not diagnose mesh RX with an ad-hoc meshcore-py listener.** Subscribing to
`CHANNEL_MSG_RECV`/`ADVERTISEMENT` and sleeping produced **0 events in 150 s** on a radio
that the plugin's own engine showed was receiving continuously. The engine drains properly;
a hand-rolled subscriber does not. That false negative nearly became a "we are RF-isolated"
conclusion in the field notes.

---

## The chat-bubble blocker — fix implemented AND VERIFIED ON HARDWARE 2026-07-28

Everything below was confirmed live the same night (Ulefone RugKing 3 Pro ↔ GRIDBASE-HT
over BLE, maestro's GRIDBASE-BASE on serial as the far end): bubble renders, conversation
opens, typed reply goes out direct-scoped and decodes on the far radio, and the delivery
receipt comes back all the way to ATAK's tick. Three more defects were found and fixed in
the process — the relay's loop-guard eating replies, the view-post freeze, and the
receipt/messageId mismatch; all three are described where they matter below.

**Was:** a mesh contact had no chat bubble, so its conversation could not be opened. The
contact carried **only** a `PluginConnector`; ATAK renders that as a plug icon and routes it
through `ContactConnectorManager`, which had no handler
(`No registered handler found for connector.plugin: …SEND_CHAT`). A plugin connector is not
a chat endpoint, so ATAK never offered a chat window — and a `ContactConnectorHandler` was
tried and abandoned because `handleContact(...)` carries no message text.

**The fix as implemented** (see `MeshContacts.java`): each peer now carries a single
**`GeoChatConnector`** — the connector that gives a contact ATAK's own chat bubble and
conversation UI. Design points, each load-bearing:

- **`PluginConnector` is removed, not kept alongside.** Two reasons, both from reading
  ATAK-CIV 4.6.0.5 source: `ChatManagerMapComponent.sendMessageToDests` prefers a
  PluginConnector for delivery when one exists (which would bypass `ChatRelay` and its
  dedup/clipping/direct-scope), and `getDefaultConnector` remembers the operator's
  last-tapped connector in prefs — on the test device that is the dead plug icon. A single
  connector short-circuits both.
- The connector's address is **`127.0.0.1:9:udp`** — loopback so the copy ATAK sends never
  leaves the device, and port 9 (discard) rather than 17012 because ATAK listens on the
  GeoChat port and a loopback datagram there would arrive as a phantom inbound message.
  The send exists only so the comms layer dispatches it, which is what `ChatRelay` overhears.
- `register()` also repairs contacts left over from an earlier build in the same ATAK
  session (contacts outlive plugin reloads), swapping their connector set on re-IDENT.
- The `SEND_CHAT` intent watcher in `MeshCoreDropDownReceiver` is deleted — with no
  PluginConnector it could never fire again.

**Still to verify on device:** bubble icon on the contact row; conversation opens and the
operator can type; the typed reply appears in the pane log as `mesh tx direct XXXXXXXX` (not
broadcast) and decodes on the far radio; a delivery receipt comes back as a tick. Compiled
and APK built (`assembleCivDebug`), but none of this has been observed on hardware yet.

---

## The shipping picture — read this before planning features

**The 5.x port is DONE and hardware-verified (2026-07-28).** The tree builds against
**ATAK-CIV 5.5.1.8** (`./gradlew -PatakApiVersion=5.5.1 -PsdkPath=$PWD/sdk-5.5
-Ptakdev.plugin=$PWD/sdk-5.5/atak-gradle-takdev.jar assembleCivDebug`; the SDK unzips to
gitignored `sdk-5.5/`, tak.gov-only — never commit it). The port turned out to be
**scaffolding only**: ATAK 5.0 deleted the `transapps.*` plugin layer, so
`MeshCoreLifecycle`/`MeshCoreTool` now extend the SDK's `AbstractPlugin`/
`AbstractPluginTool` (`gov.tak.api.plugin.IPlugin` model), `assets/plugin.xml` declares
the IPlugin extension, and the vendored `plugin/support/` copies are deleted. **Every
functional class — bridge, relay, contacts, engine, companion — compiled and ran
unchanged.** Verified on the Ulefone with the 5.5 SDK dev host: discovery/API-match/load,
BLE session + mesh enumeration, inbound direct chat (pane closed), chat bubble, typed
direct reply decoded over the air, the engine's auto-receipt observed on the far radio,
and an inbound receipt drawing ATAK's tick. **This drops 4.6:** the pre-port tree lives at
tag/history `8c95e0d` and Codemagic's auto-trigger is disarmed (public CI cannot download
the tak.gov SDK — see `codemagic.yaml`).

**tak.gov signing: DONE 2026-07-28.** Submission `cab89db` passed the Third Party
Pipeline (`Success at 22:34→23:25`); the signed CIV release APK is in gitignored `dist/`
(sha256 `5258656f…`), signer `CN=TAK Product Center ATAK Untrusted Plugin Release`. That
signature is what retail ATAK loads; the pipeline also returned the proguard mapping
(keep it — it deciphers customer crash logs) plus Fortify and dependency-check reports.

**How to submit (hard-won, five failures' worth):**
- `git archive --format=zip --prefix=meshcore-TAK/ -o <out>.zip HEAD` — the prefix is
  MANDATORY (flat zips fail validation in 2 s) and the root folder names the APKs.
- Their builder runs the tree's own `gradlew` with NO -P flags: the DEFAULTS must be
  right (atakApiVersion 5.5.1, takdev 3.+), and the toolchain must match the 5.5
  template — Gradle 8.13 / AGP 8.8.2 / compileSdk 35 (their image kills Gradle 8.7 with
  a SAX metadata error) and `org.gradle.jvmargs=-Xmx4096m` (lintVital OOMs the default
  heap). The requirements page still says takdev 2.+; it is stale — trust the template.
- The signed APK arrives in the log bundle named `…-unsigned.apk`; the name lies —
  check `apksigner verify --print-certs`.

What remains before a customer can install it:

0. ✅ **RETAIL SMOKE TEST PASSED 2026-07-29 with `5d833dc`.** On retail ATAK-CIV 5.8.0.0
   (31ad553) on the Ulefone, the TAK-signed `5d833dc` plugin **loads and runs**:

   ```
   api matches[…]; pluginApiVersion:com.atakmap.app@5.8.0.CIV
   signature verified[com.atakmap.android.meshcore.plugin]
   Loaded plugin: com.atakmap.android.meshcore.plugin, with extension count: 2   ← was 0
   ToolMapComponent: Loading new IToolbarItem plugin: …plugin.MeshCoreTool@ac5b58
   MeshCoreMapComponent: registering the plugin filter          ← our own code executing
   MeshCoreDropDownReceiver: showing plugin drop down
   ```

   Package Mgmt shows **`✅ Loaded` / `Current`** with the lit blue trust shield, the tool
   tile appears in the drawer, the pane opens reporting `Ready`, and its BLE scan lists
   `MeshCore-GRIDBASE-HT`. **This is the first time the plugin has ever run on a
   customer-identical stack** — retail host, TAK-signed artifact, no dev host on the device.
   Signed APK + mapping are in `dist/` and `~/Downloads/` (bundle
   `info-gridbase-net-20260729-070016.zip`, build 43828); APK sha256 `1f8b1233…`.

   Benign noise seen at load, do not chase: `LayoutInflaterHelper: error, could not clear
   out the constructor map: InvocationTargetException` — ATAK-internal, appears on both
   load and unload.

   The history below is kept because the failure mode is subtle and worth not repeating.

   🛑 **What failed first (2026-07-29, `e7ff7fb`) — the signed 5.8 build INSTALLED BUT DID
   NOT LOAD.** On retail ATAK-CIV 5.8.0.0 (31ad553) on the Ulefone, the signed `e7ff7fb` APK
   installed, showed in TAK Package Mgmt as "Not loaded / Current" with the **lit blue
   trust shield**, and the load dialog said *"already installed and is compatible"*.
   logcat then showed the two gates PASSING and the load failing anyway:

   ```
   api matches[...]; pluginApiVersion:com.atakmap.app@5.8.0.CIV
   signature verified[com.atakmap.android.meshcore.plugin]
   java.lang.ClassNotFoundException: Didn't find class
     "com.atakmap.android.meshcore.plugin.MeshCoreLifecycle"
   Loaded plugin: ..., with extension count: 0
   ```

   **Cause: release-build minification, not signing or versioning.** `app/proguard-gradle.txt`
   was still the **4.6 template's**, whose System Section keeps the transapps classes
   (`transapps.maps.plugin.tool.Tool`, `…lifecycle.Lifecycle`). The 5.x port deleted the
   transapps layer, so nothing matched those rules, and `-repackageclasses atakplugin.MeshCore`
   renamed every class into `atakplugin.MeshCore.a…` — including the one `assets/plugin.xml`
   names by FQCN for ATAK's reflective lookup. **Debug builds don't minify, which is why
   every hardware test to date passed and this only appeared on a release artifact.**

   **Fix (commit `5d833dc`):** adopt the **5.8 plugintemplate's `proguard-gradle.txt`
   verbatim**. Its System Section keeps what the 5.x loader resolves by name —
   `-keep class * implements gov.tak.api.plugin.IPlugin`,
   `-keep class * extends com.atak.plugins.impl.AbstractPluginTool`, plus the
   `@DontObfuscate` rules — and it carries **no `-repackageclasses` line at all**. Same
   principle as the toolchain pins: the pipeline passes no flags, so the defaults must be
   the template's. Verified on a local `assembleCivRelease`: the dex now contains
   `Lcom/atakmap/android/meshcore/plugin/MeshCoreLifecycle;` and `…/MeshCoreTool;`, and
   zero `Latakplugin/` classes (was 189 renamed).

   ⚠️ **The 5.5-signed build (`cab89db`) has this defect identically** — it was never
   load-tested on a retail host. Neither signed artifact to date is loadable.

   **Resubmitted and passed:** submission `5d833dc` → build **43828**, Success at
   2026-07-29 08:04 (pipeline clock; the page renders timestamps in a different zone than
   its own HTML, so trust elapsed time, not the wall clock). Verified in the signed
   artifact before installing: the dex now contains
   `Lcom/atakmap/android/meshcore/plugin/MeshCoreLifecycle;` and `…/MeshCoreTool;` with
   their real names while every other class stays obfuscated (`plugin/a`, `a$a`, …), and
   `atakplugin/*` is zero.

   ⚠️ **Checking the dex: do not anchor the grep on `^L`.** `strings` emits a length-prefix
   byte before each descriptor, so `grep -E "^Lcom/..."` silently matches nothing and reads
   as a failure. Use an unanchored `grep -oE "Lcom/atakmap/android/meshcore/plugin/[A-Za-z0-9_$]+;"`.

   **Generally: a plugin that loads in debug proves nothing about the signed artifact.**
   The load path only exercises minified names on a release build. Always verify the
   `plugin.xml` `impl=` FQCN is present in the release dex before submitting:
   `unzip -p <apk> classes.dex | strings | grep MeshCoreLifecycle`.

1. **Retail smoke test.** Install RETAIL ATAK-CIV 5.5 (tak.gov download — not the SDK dev
   host) on the Ulefone plus the signed APK from `dist/`, and rerun the chat-loop check.
   First run on a customer-identical stack.

   **✅ 5.8 SIGNED (2026-07-29 overnight):** submission `e7ff7fb` passed the pipeline —
   the **retail-installable ATAK 5.8 plugin** is on GitHub release `signed-e7ff7fb`, in
   `dist/` (sha256 `ec715609…`), and (if the USB push landed — VERIFY) on the Ulefone at
   `/sdcard/Download/` next to the retail 5.8 APK. Tomorrow needs no tak.gov download at
   all if both files are on the phone: uninstall the 5.5 dev host → install retail 5.8 →
   first-run → install the signed plugin → load → smoke-test. Fallbacks from work: the
   GitHub release (operator's GitHub login) or the tak.gov user_builds page.

   **⚠️ 5.8 PIVOT (late 2026-07-28):** tak.gov retail only goes back to **5.6**, so the
   5.5-signed build has no installable retail host. The tree now targets **5.8.0**
   (Gradle 8.14.3 / AGP 8.13.0 / compileSdk 36 per the 5.8 template — zero plugin-code
   changes) and submission `e7ff7fb` went into the pipeline the same night; the verdict
   arrives by email. **Tomorrow's smoke test = retail ATAK-CIV 5.8** (its APK is staged on
   the phone/Downloads) **+ the signed 5.8 artifact downloaded from the tak.gov
   user_builds page** (works from any network with the operator's login; the signed APK is
   inside the log bundle, named `…-unsigned.apk` — it isn't).

   **⚠️ Next session is OFF the home network (at work, 2026-07-29).** Staged for that:
   - Signed APK + proguard mapping: GitHub release `signed-cab89db` on this repo, and
     (if the push landed) on the Ulefone at `/sdcard/Download/`.
   - Retail **ATAK-CIV 5.8** APK: downloaded to the desktop's `~/Downloads`, push to the
     Ulefone's `/sdcard/Download/` queued on next USB attach (verify it landed!).
   - Install order on the Ulefone: uninstall the 5.5 SDK dev host (`com.atakmap.app.civ`
     — signature differs from retail, ATAK data wipes again), install retail 5.8,
     first-run wizard, install the signed **5.8** plugin APK (from the e7ff7fb build once
     it passes — the 5.5-signed one will NOT load on 5.8), load via TAK Package Mgmt.
   - Far-end radio: maestro's base radio is at home. At work, use **GRIDBASE-MOBILE**
     (vehicle) as the peer via the standalone MeshCore app, or settle for verifying
     plugin-loads + session + live DFW-mesh RX if in coverage. The full
     direct-reply/receipt loop can be re-proven on the home bench later — the retail
     test's core question is only "does retail load and run the signed build."
   - The desktop (only build machine, only clone with `sdk-5.5/` + `dist/`) stays home:
     GitHub is the only bridge. Push anything needed BEFORE leaving.

**Distribution is already designed and is not our problem to solve.** Per
`~/Downloads/README-auth.md`: identity is Supabase, `takhub_members.plugin_entitled` is the
licence flag, and `GET https://www.gridbase.net/api/community-download?slug=<slug>` with a
Bearer token returns a 10-minute signed URL — explicitly "the intended mechanism for in-app
plugin downloads/updates". An app ships **only** the Supabase URL and publishable key;
anything needing the service key belongs behind `/api`. Code signing is explicitly out of
scope for that infrastructure.

---

## The version gate — lowered to 5.6.0, hardware-confirmed (2026-07-30)

A beta tester (Liam, on retail ATAK-CIV **5.6.0.12** from the Play Store) hit the plugin's
manifest gate on first install: `This plugin requires software version: 5.8.0.CIV but you are
running: 5.6.0.CIV` — screenshotted twice, once from the Hub download and once from the
`5d833dc` APK emailed directly, both the identical error. Root cause: `app/build.gradle:18`
defaulted `ATAK_VERSION` to `5.8.0`, and every submission to date (including tak.gov's, which
builds with zero `-P` flags) stamped that exact string into the manifest's `plugin-api`
placeholder.

**Fix (commit `8ffa9fd`):** lowered the default to `5.6.0` — tak.gov retail's actual floor
(retail only goes back to 5.6; see the 5.8 pivot note above). No plugin code changed, same
pattern as the 5.5.1 → 5.8.0 move.

**Submitted and signed same day** (`info-gridbase-net-20260730-141801.zip`). Verified before
installing: dex still keeps `MeshCoreLifecycle`/`MeshCoreTool` by name (8 helper classes
minified to `a`/`a$a`…`a$g`, zero leakage into the old `atakplugin.*` namespace — the `5d833dc`
proguard fix held), and the manifest's `plugin-api` placeholder reads
`com.atakmap.app@5.6.0.CIV`. sha256 `42494583aae68c93fa6cd70b8767e6c78aaceb142f49aa5c1611f6b1f5b96a11`.

**🎯 This answers the open question from the 5.8 pivot: ATAK's plugin loader is a
MINIMUM-version gate, not an exact match.** Installed the 5.6.0-declared signed APK over the
already-running `5d833dc` (5.8.0-declared) plugin on the Ulefone — retail ATAK-CIV 5.8.0.0 the
whole time, never touched — via `tools/atak-reload-plugin.sh`. It loaded clean: no version
dialog, `MeshCoreDropDownReceiver` reconnecting, `chat relay armed — replies in ATAK go out
over the mesh`, the plugin pane open and fully rendering (radio list, Scan/Disconnect,
`Reconnecting in 20s…`). A build declaring 5.6.0 runs unmodified on a 5.8.0.0 host — so **one
artifact now covers the whole 5.6–5.8 range**, no build matrix, no per-version submissions.

**Not yet verified:** an actual ATAK 5.6.x *host* — the exact-equal case, which is the easier
side of the same inequality and expected to be a formality, but Liam's device is the real test.
He's been sent the new build; his confirmation is the thing still open here.

**Distribution updated the same day:** `takhub_downloads` (Supabase project
`qwopdlnvuuzukshkdrvl`, slug `meshcore-tak`) now points `storage_path` at the new object in the
`takhub-files` bucket, `version` reads `1.0 (8ffa9fd) · ATAK-CIV 5.6.0`, and the description's
compatibility line reads "TAK-signed for retail ATAK-CIV 5.6 & newer." Same slug, same download
link everyone already has — every download from here forward gets the wider-compatibility build
automatically.

🛑 **Commit `8ffa9fd` is local to `gridbase-eud` only as of this writing — not yet pushed.**
This repo is the one exception to the usual Syncthing mirror (see Environment facts below);
push before building on the desktop or the two clones drift exactly the way that section warns
about.

---

## Suggested order of work

1. ~~Verify the direct reply on hardware.~~ **DONE 2026-07-28** — see the verified table.
   Note the phone now gets a real GPS fix at the house (`±3 m`), so the position path can
   be re-checked with genuine satellite data rather than an injected mock.
2. ~~The 5.x port.~~ **DONE 2026-07-28, hardware-verified on ATAK-CIV 5.5.1.8** — see the
   shipping picture above.
3. **tak.gov submission.** The tree is now 5.5; `git archive` a source zip and submit.
   Get the failure detail off the build page if it rejects.
4. **Entitlement + in-app update.** Sign-in via `POST /api/community-login`, exchange with
   `verifyOtp`, read the member row for `plugin_entitled`, update through
   `/api/community-download`. Ask for the `client` parameter mentioned in the auth doc so
   the magic link deep-links into the app rather than the website. Decide deliberately
   whether the plugin *enforces* entitlement — enforcement inside a sideloaded APK is soft,
   and the download gate is where the real leverage is.
5. **Get it off the bench.** Two operators, real distance, multi-hop through repeaters.
   Clear these three known defects in the same pass:
   - `tools/mctak_listen.py` under-drains (fetches one message per push instead of
     emptying the queue) — this made a working transmitter look dead for three runs
   - `PUSH_CODE_LOG_RX_DATA` (0x88) is defined but unhandled; frames log as
     `unparseable/unknown frame`
   - `Send to unknown contact meshcore-XXXX` still logs on inbound direct chat — it is
     `CommsMapComponent` resolving a *network endpoint* while relaying our injected chat,
     not the Contacts registry, and it is non-fatal

**Deliberately deferred:** voice (practical at ~4.4 s airtime for an 8 s codec2 clip, and a
real differentiator, but post-v1 in the spec and needs codec2 via JNI) and images (~26 s of
solid transmit for a 5 KB thumbnail, multiplied by every repeater that relays it — ship
without it).

---

## Traps that cost real time — do not rediscover these

**Test with a SERIAL transmitter, not BLE.** A companion-BLE radio advertises briefly, then
goes quiet once a session ends; a reset also clears the bond and rotates the PIN. That
combination cost more time in one session than any actual bug. maestro's Heltec on
`/dev/heltec-meshcore` has none of those properties. Stop
`rackpi-meshcore-bridge.service` first (it holds the port) and start it again after.

**MeshCore never pushes inbound traffic at you.** The firmware queues it; the client must
fetch (`start_auto_message_fetching`). A listener that does not drain reports zero packets
no matter what arrived — indistinguishable from a dead transmitter.

**`RESP_CODE_OK` means the radio accepted the packet for transmission.** A pane log line
alone only means the plugin handed bytes to the engine. Neither proves another radio heard
it; only a second radio does.

**`GeoPoint.isValid()` accepts 0,0**, and ATAK's self marker sits there before it ever has a
fix. Taking it at face value had the beacon ready to report the operator in the Gulf of
Guinea, showing green. See `MeshCoreBridge.isUsableFix`.

**meshcore-py bug:** `BLEConnection.connect()` returns `self.address` as its success value,
but the `device=` branch never sets it — so a *successful* connect is reported as
`Failed to connect to device`. Pass `address=` **and** `device=` together. Worth an
upstream issue.

**MCTAK is mixed-endian.** `putSender` is BIG endian (raw key bytes); everything else is
little. Get it wrong and packets decode into garbage that looks like a range problem.

**ATAK tints tool icons**, so the tile is a mask — an opaque logo renders as a solid white
square. `ic_meshcore_tool.png` is the white-on-transparent silhouette; `ic_launcher.png` is
the full-colour badge shown unmodified in Package Mgmt.

**`setMessage()` and `setItems()` fight** in an AlertDialog — the message wins and the list
silently never renders. Build the list as a custom view, and put it in a `ScrollView` or
only the first two entries are reachable on this screen.

**🛑 Never post through a View for anything that must run with the pane closed.** The
receiver's `post()` was `templateView.post(r)`, and a detached View parks runnables in its
own run-queue until the NEXT attach. Since every inbound datagram, chat injection, receipt,
status update AND the reconnect timer went through it, closing the pane silently froze the
whole plugin; reopening it replayed a 15-minute backlog in one burst. Diagnosed 2026-07-28,
fixed with a main-looper `uiHandler` (see the field comment in `MeshCoreDropDownReceiver`).
Watch for regressions: any new `templateView.post`/`postDelayed` reintroduces it.

**If inbound goes silent, suspect the pane-closed freeze FIRST, then power-cycle the
radio.** The night of 2026-07-28, "the radio stopped decoding" was actually the view-post
freeze above: raw `0x88` RX-log pushes still appeared in logcat (they bypass the posted
path) while the decoded data sat queued — which looks *exactly* like the radio delivering
only raw RX frames. The earlier session's "power cycle fixed it entirely" may have really
been the ATAK restart that came with it. A genuine radio-state failure may still exist;
the discriminator is whether datagram processing resumes the moment the pane reopens.

**maestro's `meshcore-py` cannot see binary channel data (MCTAK).** Its `PacketType` map
has no `RESP_CODE_CHANNEL_DATA_RECV` (27) — the reader silently drops the frame, and the
tools' `EventType.CHANNEL_DATA_RECV` listen loops die instantly on `AttributeError`
(swallowed, so a live radio looks deaf; the queue entry is consumed and lost). Use
`tools/raw_drain.py` (speaks the serial framing itself, decodes frame 27 + MCTAK text) and
`tools/send_receipt.py` (crafts a delivered-RECEIPT) instead; both were used for the
2026-07-28 verification. `mctak_beacon.py --listen-after` and `mctak_listen.py` have the
broken event name and need fixing or the same raw approach.

**Reinstalling the APK clears ATAK's "loaded" flag** for the plugin every time. Use
`tools/atak-reload-plugin.sh <adb-serial> [apk]`; it resolves every tap from the view
hierarchy by text/id, so it survives orientation changes that break fixed coordinates.

---

## Environment facts

- **Build only on the desktop** (`gridbase-mint`, `100.120.87.108`). The EUD has no JDK and
  no Android SDK. `./gradlew assembleCivDebug`, then `scp` the APK.
- 🛑 **This repo is NOT Syncthing-mirrored, and building forces you onto two machines.**
  Every other repo in `/home/gridbase` mirrors between the desktop and the EUD in seconds;
  this one does not (no `.stfolder`). GitHub is the **only** link, so the two clones drift
  silently — the EUD's was once 12 commits behind while `git status` on both said "clean".
  Because the build has to happen on the desktop and the editing usually happens elsewhere,
  this WILL come up. Rules: `git fetch` and compare `HEAD` against `origin/main` before
  editing on either machine, `git pull` on the desktop before every build, and push before
  switching machines. See the memory note `meshcore-tak-repo-not-synced`.
- **Codemagic does not report build status to GitHub**; polling `gh api …/status` waits
  forever. Artifacts come from the Codemagic UI.
- 🛑 **Never run `esptool`, flashing, or `usbreset` against the EUD's USB hub.** It is
  bus-powered and browning out, and it carries the machine's only network path. See
  `Homeserver/docs/modules/eud-7212.md` §Hardware findings.
