# What to test, and when

The tests follow the change, not the habit. `scripts/test-plan.py` reads the diff and says what it
needs, so nobody has to decide from memory:

| Moment | Command | JVM | Device |
| --- | --- | --- | --- |
| While working | `scripts/test-plan.py --run` | The modules touched | The scenarios of the areas touched, once, when the change is finished |
| Before pushing | `scripts/test-plan.py push --run` | The same, plus Lint | Nothing new if the scenarios above already passed |
| Before a tag | `scripts/test-plan.py release --run` | All of it, plus Lint | See below |

`--run` runs the JVM part only. The device part is printed, to be run on purpose. Documentation
needs no tests; screens and texts need no e2e (the simulated parent has no screens), they need
looking at once on the emulator.

## The device part of a release

- **Full `e2eTest`** when the release touches code every scenario goes through (protocol, sync,
  enforcement loop, rule engine, stores), or when three releases have gone out since the last full
  sweep. Otherwise, the areas touched plus a smoke set: enrolment, rules, commands, reporting.
- **`e2eReleaseTest`, whole and twice**, when the release touches how a phone is freed. Whole and
  once when it only touches shared code nearby (sync, commands, the enforcement loop). Otherwise
  once, without the emergency countdown (7 of its 10 minutes). It is never skipped: a release that
  cannot free a phone must not ship.

Last full e2e sweep: `v0.124.0-beta` (update this line after each one; the script reads it).

## What it costs

Measured on this machine, 2026-12-26:

| Suite | Tests | Time |
| --- | --- | --- |
| `:core-rules:test`, `:core-sync:test`, `:app:testDebugUnitTest` | 1952 | under a minute, plus compiling |
| `:parent-sim:test` | 18 | 1 min |
| `:parent-sim:e2eTest` | 167 | 45-75 min |
| `:parent-sim:e2eReleaseTest` | 9 | 10 min |

## Looking after the machine

- One build at a time, and none while a device suite runs. The printed commands share a lock
  (`/tmp/walcott-gradle.lock`), so a second one waits instead of competing.
- Not `./gradlew test` locally: it compiles `:app` again as release and repeats its 935 tests. CI
  does that on every push, along with the coverage floor.
- One emulator, shut down when done.

## Two phones without two phones

The parent in the parent/child scenarios is a Kotlin program (`:parent-sim`), with a local relay.
Only the child needs an emulator. See `parent-sim/README.md`.

A new `*ScenarioTest` class has to be added to the map in `scripts/test-plan.py`, which refuses to
run until it is.
