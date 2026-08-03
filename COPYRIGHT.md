# Copyright and provenance

**meshcore-TAK** is licensed **GPL-3.0** (full text in `LICENSE`).

This file records who owns what, and why. It exists so that a licensing question — from a
contributor, a commercial licensee, or a diligence review — can be answered from the record
rather than from memory.

Last audited: **2026-08-03**, against commit `2f3f6d2` (75 source files), at the point of
opening the repository to the public.

---

## Ownership summary

| | Status |
|---|---|
| Authorship | **Sole author.** All commits to date are `gridbasedotnet <info@gridbase.net>`. No outside contributors. |
| Rights-holder | **Off-Grid Cyberdeck LLC**, trading as GRIDBASE. This is the party named in every source-file notice and in `CLA.md`. |
| Note on the trading name | "GRIDBASE" is an assumed name, not a legal person, and cannot itself hold or grant rights. It appears in notices only as `Off-Grid Cyberdeck LLC (d/b/a GRIDBASE)`, never alone. |
| Third-party runtime dependencies | **None.** `app/build.gradle` declares only `fileTree(dir: 'libs')` — and `app/libs/` does not exist — plus `junit` at `testImplementation` scope, which is not distributed. |
| Meshtastic ATAK plugin code | **None incorporated.** See below. |
| ATAK plugin template code | **Present, small, attributed.** See below. |

**Consequence:** copyright in the substantive work is held by a single party. Relicensing —
including offering the work under separate commercial terms alongside GPL-3.0 — remains
available, subject to the template carve-out noted below.

That property is fragile. It survives only as long as every contribution is either authored
by the copyright holder or covered by a signed `CLA.md`.

---

## Meshtastic ATAK plugin — studied, not copied

`docs/architecture.md:68` states GPL-3.0 was chosen partly to permit deriving from the
GPL-3.0 [Meshtastic ATAK plugin](https://github.com/meshtastic/ATAK-Plugin). **In the event,
no code was taken from it.**

Evidence:

- `docs/reference/meshtastic-plugin/` contains three prose notes citing `meshtastic/ATAK-Plugin`
  @ `784530f` by file and line. They contain **no source code** — no class, method, or field
  declarations. The upstream checkout they cite (`upstream/ATAK-Plugin/`) is gitignored and was
  never vendored. `README.md` describes these as "distilled notes from the three upstream repos
  (not vendored source)".
- The wire format is independent work. `mctak/` implements hand-packed binary codecs plus a
  fountain-coded fragmentation path (`Soliton`, `Xorshift32`, `FountainEncoder`,
  `FountainDecoder`, `FountainMath`). Meshtastic's plugin transports protobuf `TAKPacket` v1 on
  port 72 and zlib-compressed CoT XML on port 257 — a different design, not a reimplementation.
- No source file references Meshtastic in any form.

⚠️ **One line to keep honest.** `docs/reference/meshtastic-plugin/takpacket-schema.md` says
"we may adapt these schemas directly." That was an option recorded at design time; it was not
exercised. The `mctak` schema in `docs/payload-spec.md` is original. If any future work does
adapt an upstream schema, record it here at that time.

Interfaces, protocol facts and wire-format observations are in any case not protected
expression. What matters is that no expression was copied, and none was.

---

## ATAK plugin template — third-party, retained by TAK

Commit `0894159` ("Port ATAK-CIV 4.6.0.5 plugin template as MeshCore plugin skeleton") brought
in scaffolding from the ATAK-CIV SDK plugin template, published by the **TAK Product Center**.
Copyright in that template is **not held by this project**.

**`app/src/main/java/com/atakmap/android/meshcore/plugin/PluginNativeLoader.java`** (55 lines) is
the clearest case — a direct copy, as the template's own instructions direct:

> *"If a plugin wishes to make use of this class, they will need to copy it into their plugin.
> The classloader that loads this class is a key component of getting System.load to work
> properly. If it is desirable to use this in a plugin, it will need to be a direct copy in a
> non-conflicting package name."*

Copying it is the template's intended use, so its presence here is authorised. It is retained
under the terms of the ATAK-CIV SDK it ships with.

Also template-derived, though substantially rewritten for this project and for the 5.x
`IPlugin` lifecycle: `plugin/MeshCoreLifecycle.java`, `plugin/MeshCoreTool.java`,
`MeshCoreMapComponent.java`, `MeshCoreDropDownReceiver.java`.

**Open item for commercial licensing.** Offering this work under proprietary terms means
sublicensing every file in it. The template files are the only ones this project cannot
unilaterally sublicense. Before signing a commercial licensee, either (a) confirm the ATAK-CIV
SDK terms permit it, or (b) replace the template-derived files with independent
implementations.

✅ **`PluginNativeLoader` can simply be deleted** (determined 2026-07-31). It is called once,
at `plugin/MeshCoreLifecycle.java:27`, and the project ships **no native code at all** — no
`.so`, no `jni/` or `cpp/` source, and no `System.load`/`loadLibrary` call anywhere outside the
loader itself. All `init()` does is cache `nativeLibraryDir` into a static that nothing reads.
Deleting the file and its one call site removes the only verbatim third-party file from the
codebase.

Not yet done, because any source change requires a fresh tak.gov Third Party Pipeline
submission and a retail load test. Batch it with the next substantive change rather than
spending a pipeline round-trip on 55 lines of dead code.

The remaining template-derived files are substantially rewritten and are a weaker claim, but
they should still be reviewed before a commercial licence is signed.

---

## Rules going forward

1. **Every source file carries an SPDX header.** See "Notice format" below.
2. **No contribution is merged without a signed `CLA.md`** — no exceptions, including for small
   patches. One unsigned contribution ends the relicensing option for the whole file it touches.
3. **Copied code is recorded here** at the time it is copied, with its source and licence.
   Retrofitting provenance is far harder than recording it.
4. **This file is re-audited at each release**, and the commit it was audited against is updated
   above.

## Notice format

Every `.java` file begins with:

```java
// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>
```

Applied to all 74 project-authored files on 2026-08-03. The four files whose structure came
from the ATAK plugin template but which were substantially rewritten
(`plugin/MeshCoreLifecycle.java`, `plugin/MeshCoreTool.java`, `MeshCoreMapComponent.java`,
`MeshCoreDropDownReceiver.java`) carry the same notice plus a derivation line pointing here.

Files retained from the ATAK plugin template should instead read:

```java
// SPDX-License-Identifier: LicenseRef-ATAK-CIV-SDK
// Copyright (C) TAK Product Center. Retained from the ATAK-CIV plugin template.
// Not covered by the GPL-3.0 grant applying to the rest of this work.
```
