# MeshCore TAK — what it does

An ATAK plugin that bridges ATAK to **MeshCore** LoRa radios, so a team keeps shared
situational awareness with no cell service, no WiFi, and no TAK server.

Signed by the TAK Product Center third-party pipeline for retail **ATAK-CIV 5.6 & newer**,
hardware-confirmed loading on 5.8.0.0.

---

## What it does

**Your team on the map.** Peers appear as ATAK markers with their callsigns, positioned from
the mesh. Repeaters render as infrastructure so you can see the network you are relying on.

**Chat, both directions.** Messages typed in ATAK's chat go out over LoRa. Messages from the
mesh arrive in ATAK's chat. A direct message opens a real 1:1 conversation rather than landing
in the broadcast room.

**Position, automatically.** Your position beacons on a timer, taken from ATAK's own self
marker — so the radio needs no GPS of its own. The phone's fix is the fix.

**Encrypted channels, managed from the pane.** List the radio's channel slots, see each key's
fingerprint, select which one transmits, and create new ones. Two radios talk when they hold
the same key; the fingerprint is how you check that at a glance.

**Delivery confirmation.** Direct messages are acknowledged, and ATAK draws its delivery tick
when the receipt comes back.

**It recovers on its own.** Drop the Bluetooth link, walk out of range, or restart ATAK — the
plugin reattaches without being asked.

**Map objects over the mesh.** Markers, waypoints and drawings the operator sends are
compressed and carried on a fountain-coded transfer path, so a lost fragment costs a
retransmitted symbol rather than the whole object. ⚠️ **New and not yet verified on
hardware** — the codecs and engine are unit-tested, but this has not been run radio-to-radio.
Treat it as untested until this note is removed.

---

## What you need

| | |
|---|---|
| **ATAK** | ATAK-CIV **5.6 & newer**. Retail, from tak.gov |
| **Android** | A device that runs ATAK. Verified on Ulefone RugKing 3 Pro |
| **Radio** | A MeshCore **companion-BLE** build — e.g. Heltec V3, RAK, or similar |
| **Channel** | A shared encrypted channel key, the same on every radio in your team |

You do **not** need: a TAK server, a data plan, a GPS-equipped radio, or an internet connection.

---

## Radio configuration

United States / North Texas mesh standard:

```
910.525 MHz   ·   BW 62.5   ·   SF7   ·   CR5
```

> ⚠️ **Check this before you transmit.** A freshly flashed MeshCore radio comes up on
> **869.618 MHz**, which is the EU868 band. In the US that lands in a **cellular downlink
> band**. Every new radio needs setting before it is allowed to talk.

**Regulatory:** MeshCore is encrypted, so this operates under **Part 15 ISM**, not Part 97
amateur. No callsign is required and none is transmitted. Airtime is shared with everyone else
on the band — see below.

---

## Airtime is the scarce resource

LoRa is slow, and every transmission is repeated by every repeater that hears it. At SF7 /
BW 62.5:

| Traffic | Rough airtime |
|---|---|
| A position report | a few hundred ms |
| A short chat message | well under a second |
| An 8-second voice clip | ~4.4 s |
| A 5 KB image thumbnail | ~26 s, multiplied by every relaying repeater |

This is why the plugin beacons on a timer rather than continuously, and why voice and imagery
are deliberately not in this release.

---

## Deliberately not included

- **Voice.** Practical at ~4.4 s airtime for an 8 s clip and a genuine differentiator, but it
  needs codec2 via JNI and belongs after v1.
- **Images.** ~26 s of solid transmit for a single thumbnail, multiplied across every repeater
  in the path. Antisocial on a shared band.
- **Transmitting on the Public channel.** The plugin refuses by design. Public is shared with
  every other MeshCore operator in range; your team traffic belongs on your own key.

---

## Honest limits

- **Range is line-of-sight-ish.** Measured indoors on a handheld: the mesh was clearly audible
  while our own transmissions did not reach a node roughly a county away. Height and getting
  outdoors matter enormously at 910 MHz.
- **A radio accepting a packet is not delivery.** The radio confirming transmission means the
  packet went out, not that anyone heard it. Only a second radio proves that.
- **No position without a fix.** If the phone has no GNSS lock, position beaconing is
  suppressed rather than reporting a wrong location.
