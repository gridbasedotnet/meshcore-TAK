# Contributing to meshcore-TAK

Contributions are welcome. This is a small project with a narrow purpose, so the fastest way
to get a change merged is to know what it values before you write it.

---

## Before you write code

**Sign the [CLA](CLA.md).** No contribution is merged without one — no exceptions, including
one-line fixes. Sign by opening a pull request that adds your row to the table at the bottom
of `CLA.md`. This is not bureaucracy for its own sake: a single unsigned contribution
permanently removes the option of offering the whole work under commercial terms, for
everyone. `COPYRIGHT.md` explains why that matters.

**Open an issue first for anything non-trivial.** Airtime is the scarce resource in this
project, and a feature that looks free on Wi-Fi can be antisocial on a shared ISM band. It is
better to disagree about a design in an issue than in a review of finished code.

**If your change includes third-party code**, say so explicitly and name its licence, so it
can be recorded in `COPYRIGHT.md` at the time it lands. Retrofitting provenance is far harder
than recording it.

## What this project values

**Airtime honesty.** LoRa is slow and shared. Every transmission is repeated by every repeater
that hears it. A change that adds traffic needs to justify the bytes, and `docs/payload-spec.md`
§8 is the budget it has to fit inside.

**The spec is normative.** If you change a wire format, change `docs/payload-spec.md` in the
same PR and regenerate the golden fixtures. `FixtureVerifyTest` will fail if you don't, which
is the point.

**Testable seams.** `engine/` and `mctak/` contain no `import android` and must stay that way —
that is what makes ~175 tests runnable on a laptop with no device and no SDK. Time comes from
`EngineClock`, delayed work from `Scheduler`, the radio from `DatagramSink`. Inject, don't
reach out.

**No reflection into ATAK internals.** There is currently none, and a maintenance surface that
breaks on every ATAK release is not worth the feature it buys. If you think you need it, open
an issue first.

**Wire it or don't ship it.** `EngineReachabilityTest` fails if a public engine entry point has
no caller and no documented reason. Capability the UI cannot reach is how IDENT transmission
stayed dead through an entire beta while its unit tests passed.

## Style

Match the surrounding code. A few conventions that are load-bearing rather than cosmetic:

- **Comments explain *why*, especially where the obvious approach is wrong.** Much of this
  codebase's value is in its comments recording what failed on hardware. If you fix something
  subtle, leave the trap behind for whoever hits it next.
- Every source file carries an SPDX header — see `COPYRIGHT.md` for the exact form.
- Spec references in code use the section number (`§5.4`) so a reader can find the rule.
- Java 8 language level, `minSdk` 21.

## Running the tests

```sh
./gradlew test
```

No device, no ATAK SDK, no radio required — the codec, engine and companion-protocol layers
are all pure JVM. If you have no Android toolchain at all, the sources under
`app/src/main/java/…/{mctak,engine,companion}` (excluding `companion/ble/`) and
`app/src/test/` compile and run with a plain JDK and JUnit 4 on the classpath.

Anything touching the plugin UI or the bridge needs the ATAK SDK and a real build — see
`docs/DEVELOPING.md`.

## Pull requests

- One logical change per PR.
- Say what you tested and on what. "Compiles" is not a test result; "two radios on a bench,
  chat both ways" is.
- **Be explicit about what you did *not* verify.** Hardware claims in this repo are held to
  "observed on the device", and an honest gap is far more useful than an implied one.
- Expect review comments about airtime and about failure modes on a lossy link.

## Reporting bugs

Operator-facing issues: the checklist at the end of `docs/INSTALL.md` says what to include.

**Security issues go to [SECURITY.md](SECURITY.md), not the public issue tracker.**

Never paste a channel key into an issue, a log, or a PR. Key fingerprints are safe to share
and are usually the thing that actually matters.
