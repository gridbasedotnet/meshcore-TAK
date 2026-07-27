# Reference notes

Distilled notes from the three upstream projects — **not** vendored source code. Each subdirectory
holds summaries, file/line pointers, and extracted constants relevant to this plugin.

| Directory | Upstream | What we need from it |
|---|---|---|
| `meshcore/` | MeshCore firmware + clients | Companion protocol, payload formats, channel model |
| `atak/` | ATAK-CIV | Plugin API, lifecycle, CoT dispatch/injection, plugin template |
| `meshtastic-plugin/` | Meshtastic ATAK plugin | Prior art: CoT⇄mesh bridging, packet packing, UX patterns |
