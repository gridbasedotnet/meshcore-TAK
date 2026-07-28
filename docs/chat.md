# Chat over the mesh, both directions

Messages move between ATAK's own GeoChat and the LoRa mesh in both directions. There is no
separate chat UI in the plugin — you use ATAK's chat, and the plugin carries it.

```
other operator's radio ──LoRa──► your radio ──BLE──► plugin ──► ATAK chat (All Chat Rooms)
ATAK chat ──► plugin ──► your radio ──LoRa──► other operator's radio
```

## Inbound

An MCTAK GEOCHAT datagram becomes a CoT event of type `b-t-f` dispatched on the **internal**
dispatcher, which is the path `ChatManagerMapComponent` listens on. ATAK then treats it as any
other chat message.

Where it lands depends on the message's scope: a broadcast goes to **All Chat Rooms** (ATAK's
exact name for it — the string has to match), a room message to that room, and a direct message to
a one-to-one thread with the sender.

Details that matter in the field:

- The message id is derived from `sender + msgId`, so a **mesh retransmit collapses** into the
  existing message rather than appearing twice.
- The event carries the **sender's** send time, not arrival time. A message that sat queued on the
  mesh for four minutes should read as four minutes old.
- The chat anchors to the sender's **last known PLI position** when there is one, so it is not
  pinned at null island.
- Senders are named from their **IDENT callsign** once they announce themselves; before that they
  show as `MC-<hex>`.

## Outbound

Typing a reply in ATAK sends it over the mesh on whichever channel is selected in the Channels
list.

ATAK has no "outbound chat" callback, so this hangs off `CommsLogger.logSend`. That choice is
deliberate and the alternatives were each wrong:

| candidate | why not |
|---|---|
| `addOnCotEventListener` | fires only for CoT the system does not understand; chat never reaches it |
| `registerPreSendProcessor` | single slot, documented as a fix-up hook rather than a place to send from — taking it displaces whatever else wanted it |
| `PluginConnector` on a contact | architecturally correct but **per-contact**, so a broadcast to All Chat Rooms — how two operators on a channel actually talk — never passes through it |

`CommsLogger` is the only hook that sees broadcasts. Its javadoc calls it a metrics/debug
facility, so the `b-t-f` type check runs first and every other outbound CoT exits cheaply.

**Loop safety** is the part worth understanding, because the failure mode is a mesh that fills
with duplicates:

- a chat whose uid contains `meshcore-` came **from** the mesh and is never re-transmitted
- message ids go in a bounded LRU, so a repeated send relays once
- text is clipped to what fits a single datagram, counted in **UTF-8 bytes**, so a multi-byte
  character is never cut in half

## Verifying it actually transmitted

`mesh tx …` in the pane log means the plugin handed the datagram to the engine. `RESP_CODE_OK`
right after means the **radio accepted it for transmission**. Neither proves another radio heard
it — for that, listen on a second radio:

```
tools/mctak_listen.py --ble <addr> --seconds 90
```

🛑 **MeshCore never pushes inbound traffic at you.** The firmware queues it and the client must
fetch it. A listener that does not drain reports zero packets no matter what arrived, which reads
exactly like a dead transmitter. The queue also means a listener that starts late still sees
earlier traffic — so match the sender's `seq` before concluding a *specific* send arrived.

Known-good output, a message typed in ATAK and heard on a separate radio:

```
rx GEOCHAT  from 7825567D seq 11556   'proof one'
```

`7825567D` is the transmitting handheld's own public key.
