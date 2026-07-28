# Setting up an encrypted channel between two operators

MCTAK traffic — position reports, chat, transfers — rides a MeshCore *channel*. A channel is a
name plus a 128-bit pre-shared key. Everyone holding the key can read the traffic; everyone else
sees an undecryptable packet go by.

This is what the **Channels** section of the plugin pane exists for.

## The one thing that surprises people: slot numbers do not have to match

A radio holds a small fixed number of channel slots (0–3). It is tempting to assume the two
operators must both put the shared channel in, say, slot 2. They do not.

When a packet arrives, the firmware tries the keys it holds, and once one decrypts it resolves the
packet to whichever *local* slot happens to hold that key:

```cpp
// MyMesh.cpp
void onChannelDataRecv(const mesh::GroupChannel &channel, ...) {
    uint8_t channel_idx = findChannelIdx(channel);   // key -> local slot
```

So the **key is the identity**; the slot is just local bookkeeping. Operator A can hold the key in
slot 1 and operator B in slot 3, and they will talk fine. That is why "Join by key" writes to
whatever slot is free rather than asking you to match an index.

## Procedure

**Operator A — create the channel**

1. Connect to the radio (Scan → tap the radio).
2. Under **Channels**, tap **New encrypted**.
3. Give it a name (`RECON`, `FAMILY`, whatever) and tap **Create**.

   A random 128-bit key is generated, written to the first free slot, and printed once in the log:

   ```
   slot 1 = "RECON"
   key 8f3c1d0a...  — give this to the other operator
   ```

4. The new channel is automatically selected for transmit — the row shows `●`.

**Operator B — join it**

1. Connect to their radio.
2. Tap **Join by key**.
3. Enter the same name and paste the 32-hex-character key. Tap **Join**.

**Both — verify before trusting it**

Each configured row shows a fingerprint (`fp 4a91c2...`), a short SHA-256 of the key. Compare them
out of band. **If the fingerprints differ, the channel will not work** — and more importantly, if
they match you know you are on the same key and not merely on channels with the same *name*.

## Choosing where to transmit

Tapping a channel row selects it. `●` marks the transmit channel; `○` marks the others. Receive is
unaffected — the radio decodes traffic on every channel it holds a key for, so you see everything
regardless of which one is selected.

Multiple private channels are just multiple slots. Create or join as many as fit, and tap between
them.

## Guards, and why each is there

**Slot 0 is Public and is refused as a transmit target.** Slot 0 is the shared regional mesh — in
this fleet, US/NTX Mesh on 910.525. Transmitting position reports there would put your track in
front of every MeshCore node in radio range. Selecting it prints a refusal instead.

**Overwriting an occupied slot takes an explicit pick and a confirm.** A channel key exists only on
the radios that hold it. Overwrite the last copy and the channel is unrecoverable — there is no
backup anywhere, by design. Write keys down if they matter.

**Keys are exactly 16 bytes.** The firmware rejects any other length outright, so the plugin
rejects it earlier, where the error is legible.

**Slots are read back after a write.** The row and fingerprint you see come from a fresh
`CMD_GET_CHANNEL`, not from what the plugin believed it wrote.

## Why the key is printed in the log

It has to leave the device — that is the entire point of handing it to a second operator, and
there is no other path for it. It appears once, at creation, in a log that holds 60 lines and is
not persisted. Treat the pane as sensitive while a key is on screen.

## Firmware requirement

Sending channel data uses `CMD_SEND_CHANNEL_DATA` (62), which is **companion protocol v8+**.
Radios below that answer `ERR_CODE_UNSUPPORTED_CMD`. The plugin checks `fw_ver_code` against
`CompanionClient.APP_TARGET_VER` on connect and refuses to proceed rather than failing later in a
way that looks like a radio problem.

MeshCore firmware **v1.16.0** satisfies this; **v1.14.1** does not.
