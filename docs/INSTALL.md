# MeshCore TAK — install and first contact

This gets you from nothing to two radios talking through ATAK. Budget about half an hour the
first time.

If something here is wrong or unclear, that is itself a bug worth reporting — see the last
section.

---

## Before you start

| | |
|---|---|
| **ATAK-CIV 5.6 or newer** | from [tak.gov](https://tak.gov). Retail — not the SDK developer build |
| **A MeshCore radio** | a **companion-BLE** build: Heltec V3, RAK, T-Deck or similar |
| **A second radio** | you need two to prove anything. One radio can only talk to itself |

You do **not** need a TAK server, a data plan, a GPS-equipped radio, or an internet
connection once you're set up.

---

## 1 · Get the plugin

Download the signed APK from the
[Releases page](https://github.com/gridbasedotnet/meshcore-TAK/releases).

Take the **`-civ-release-TAKSIGNED.apk`** asset. That signature is from the TAK Product
Center's third-party pipeline, and it is what retail ATAK will load — a locally-built APK is
refused by retail ATAK regardless of version.

If you would rather build it yourself, see [DEVELOPING.md](DEVELOPING.md). Note that a
self-built plugin only loads into an SDK developer build of ATAK, not retail.

## 2 · Install ATAK, then the plugin

Install retail **ATAK-CIV 5.6 or newer** and complete its first-run wizard *before* touching
the plugin.

Then install the plugin APK and load it:

**Settings → TAK Package Mgmt → MeshCore TAK → tick the checkbox → Load**

It should read **`Loaded`** in green with a lit blue shield. The shield means ATAK verified
the TAK Product Center signature.

> **Every time you install a new plugin build, ATAK clears its "loaded" flag.** After any
> update you must go back to Package Mgmt and load it again. This is ATAK's behaviour, not
> ours, and it catches everyone.

## 3 · Set up the radio — read this part

### Frequency

A freshly flashed MeshCore radio comes up on **869.618 MHz**. That is the EU868 band. **In
the United States it lands in a cellular downlink band.** Set every new radio before it
transmits.

United States / North Texas mesh standard:

```
910.525 MHz   ·   BW 62.5   ·   SF7   ·   CR5
```

Use whatever tool you normally use for your radio — the MeshCore phone app, `meshcore-cli`,
or the device's own UI. Check your own region's band plan; the numbers above are not
universal.

**Regulatory:** MeshCore is encrypted, so this operates under **Part 15 ISM**, not Part 97
amateur. No amateur licence is required and no station ID is transmitted.

### Channel

Slot 0 is **Public**, shared with every MeshCore operator in range. **The plugin refuses to
transmit on it by design** — your team traffic belongs on your own key.

So create a channel on any slot other than 0, and put **the same 16-byte key on every radio
in your team**. Two radios talk when they hold the same key; the slot number is local
bookkeeping and does not have to match.

The plugin shows each channel's **key fingerprint** — a short hex string. Compare
fingerprints across your radios: **if they do not match, the radios cannot hear each other,
and it looks exactly like being out of range.** Silence is the symptom of both.

## 4 · Pair and connect

1. Open the **MeshCore TAK** tool from ATAK's tool drawer.
2. Tap **Scan**. Your radio appears with its signal strength.
3. Tap it. Android asks to pair — enter the radio's PIN. Decline the request to share
   contacts and call history; the radio has no use for them.
4. The pane should read **`Session ready`** with the firmware version.

Three indicator dots tell you where you stand:

| Dot | Green means |
|---|---|
| **Radio** | BLE session up |
| **Channel** | a transmit channel is selected |
| **Position** | ATAK has a usable GPS fix |

**Position red is normal indoors.** Without a fix the plugin deliberately suppresses position
beaconing rather than reporting a wrong location. Get outside and it goes green.

## 5 · First contact

With two radios on the same channel:

- **Chat** — open ATAK's chat, send to **All Chat Rooms**. It goes out over LoRa. The pane
  logs `mesh tx broadcast`.
- **Direct message** — message a mesh contact directly; it opens a real 1:1 conversation and
  is the only scope that gets a delivery receipt.
- **Position** — outdoors with a fix, your position beacons automatically.
- **The map** — peers and repeaters appear as markers, named once their IDENT arrives.

---

## Troubleshooting

**The map is a blank white globe.**
Not the plugin. ATAK's Map Source is set to `Online` with nothing cached. Open the map source
selector, switch to `Local`, and pick a tileset.

**The plugin says "Not loaded" after an update.**
Expected. Package Mgmt → tick → Load. See section 2.

**I sent a message and nothing happened at the other end.**
In order of likelihood:
1. **Key fingerprints differ.** Compare them. This is the number one cause.
2. **Out of range.** Indoors on a handheld you will often hear repeaters that cannot hear
   you — the link is not symmetrical. Get outside or get high.
3. **Wrong channel selected for transmit.** Check the Channel page.

The radio accepting a packet only means it transmitted. It does not mean anyone heard it.
Only a second radio proves that.

**Inbound traffic stopped.**
First check whether the radio is still connected — the pane will say. If the session is up
and traffic still is not arriving, power-cycle the radio; MeshCore firmware occasionally gets
into a state where it receives raw frames but stops decoding channel data.

**The radio will not pair, or the PIN is rejected.**
Resetting a MeshCore radio clears the Bluetooth bond **and rotates the PIN**. Remove the old
pairing from Android's Bluetooth settings and pair again with the new PIN.

**The radio does not appear in a scan.**
A companion-BLE radio advertises in short windows and goes quiet once something is connected
to it. Only one device can hold it at a time — if your phone's MeshCore app is connected, the
plugin cannot be. Disconnect one first.

**Peers show as `MC-XXXXXXXX` instead of a callsign.**
A peer's name arrives in its IDENT, which is sent on channel join and then every 30 minutes.
Give it a moment, or have the other operator reselect their channel to force one.

---

## Reporting bugs

Open an issue at
[github.com/gridbasedotnet/meshcore-TAK/issues](https://github.com/gridbasedotnet/meshcore-TAK/issues).

Include:

1. **The pane log** — open the Log page and screenshot it. Timestamps and SNR values are in
   there and they matter.
2. **What both ends were doing** — one radio's story is half the picture.
3. **Your ATAK version and radio firmware version.** The pane shows the firmware.
4. **A crash?** Say so explicitly. Release builds are minified, but the ProGuard mapping for
   every release is kept, so a stack trace can be decoded — it is not garbage, please send it.

Please don't paste channel keys into an issue. Fingerprints are fine, and are usually what
actually matters.

Known and not worth reporting:

- Position stays red indoors — by design
- Voice and image sending are not implemented; they are deliberately deferred
- Only direct messages get delivery receipts; broadcasts have no defined recipient
