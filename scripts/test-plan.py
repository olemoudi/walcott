#!/usr/bin/env python3
"""Says which tests a change needs, and runs the cheap ones. See docs/testing.md.

  scripts/test-plan.py            while working: everything not yet pushed
  scripts/test-plan.py push       the same change, plus what CI would reject it for (lint)
  scripts/test-plan.py release    everything since the last tag
  ... --run                       also run the JVM part (the device part is only printed)
"""
import argparse
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCENARIOS = ROOT / "parent-sim/src/test/kotlin/es/makensi/android/walcott/sim"
# One lock for every build and device run: two Gradle builds, or a build during an e2e run,
# exhaust this machine and produce failures that look like the product's.
GRADLE = "flock /tmp/walcott-gradle.lock nice ./gradlew --max-workers=4"

# A few minutes that cross the whole path: pair, apply rules, obey a command, report back.
SMOKE = "Enrollment Policy RemoteCommand Reporting"
# Gives up Device Owner. PanicCountdown is 7 of the suite's 10 minutes.
DESTRUCTIVE = "Release PinRelease StaleRelease InterruptedRelease LockScreenRelease PanicCountdown"
RELEASE_SMOKE = "Release PinRelease StaleRelease InterruptedRelease LockScreenRelease"
# Releases that may go out on partial sweeps before a full one is due whatever they touch.
MAX_PARTIAL_RELEASES = 3

# Code every scenario goes through: a release that touches it gets the full sweep.
CROSS_CUTTING = (
    r"core-sync/.*/(Protocol|SyncEngine|Sealed|FamilyCrypto|SnapshotFit|ParentFit)\.kt"
    r"|/sync/(SyncManager|SyncState|SyncTransport|NtfyTransport|IdentityStore|FamilyIdentity)\.kt"
    r"|/enforcement/(Enforcer|EnforcementService|EnforcementBackends)\.kt"
    r"|core-rules/src/main/.*/(RuleEngine|Model|RuleContext)\.kt"
    r"|/data/(SettingsStore|WalcottRepository|WalcottDatabase)\.kt"
    r"|gradle/libs\.versions\.toml|parent-sim/src/main/"
)
# Code whose job is freeing a phone: the destructive suite, whole and twice.
RELEASE_PATH = (
    r"/(DeviceHandback|PanicRelease|PanicAlarm|PanicProtocol|LockScreen|WalcottAdminReceiver"
    r"|WalcottDeviceAdminService|Pin|PinLockout)\.kt|ReleaseScenarioTest\.kt|PanicCountdownScenarioTest\.kt"
)
# Code a release passes through on its way, among much else: twice if the changed lines are about
# releasing, once if they are not.
RELEASE_NEIGHBOURS = (
    r"/(Enforcer|EnforcementService|DeviceRestrictions|LostMode|RemoteCommandRunner|SyncManager"
    r"|FamilyIdentity|RescueCode|Protocol|WalcottApplication)\.kt"
)
RELEASE_WORDS = r"(?i)releas|hand_?back|panic|device_?owner|give_?up|\bfree"
# Path -> scenarios. Every matching row counts; app code matching none falls back to SMOKE.
AREAS = [
    (r"core-rules/src/main/|/data/(PolicySettings|RuleOverrides|SetupPresets|Entities|Daos)",
     "Policy Schedule ScreenBudget Pause RuleEvent"),
    (r"/enforcement/(Enforcer|EnforcementService|EnforcementBackends|EnforcementWakeAlarm|Usage\w*|VisibleApps|RuleEvents)\.kt",
     "Policy Schedule ScreenBudget Pause RuleEvent SystemApp Curfew HealthFlags"),
    (r"/(TimeWarning\w*|AppOpeningBanner|CloseWatch)\.kt", "TimeWarning"),
    (r"/(DeviceRestrictions|NotificationPolicy|LockScreen|AudioGuard|PhoneStatus|LastGaspText|HelpAsks|NotificationLog|WalcottNotificationListener)\.kt",
     "Assisted Policy"),
    (r"/(Ringer|LostMode|LastGaspText|PlaybackStop)\.kt", "FindPhone"),
    (r"/enforcement/OtherSpaces\.kt", "OtherSpace"),
    (r"/(InstallGuard|InstallWindowReminder|InstallBlockAlarm|Uninstall\w*|UnauthorizedApp\w*|InstallPrompt\w*)\.kt|/walcott/install/|/data/AppInventory",
     "InstallGuard InstallApprovals RemoteInstallWindow Request"),
    (r"/walcott/update/|/AppUpdate\w*\.kt", "UpdateWindow RemoteCommand"),
    (r"/walcott/net/|/(Curfew|Domain\w*|Blocklist\w*)\.kt", "WebFilter Curfew"),
    (r"/walcott/location/|/(LocationTrail|LiveTracking)\.kt", "LocateAndIcons LiveTracking LocationTrail"),
    (r"/Icon(Sync|Store)\.kt|/data/AppCatalog", "LocateAndIcons SystemApp"),
    (r"/walcott/(enrollment|provisioning|setup)/|/Pairing\w*\.kt|/ScannedCode\.kt", "Enrollment HealthFlags"),
    (r"/Relay\w*\.kt|/RepointCode\.kt|/HuntAlarm\.kt|/ChannelHealth\.kt|/NtfyTransport\.kt",
     "RelayMigration RelayRepoint RelaySwitch Outage LargePolicy"),
    (r"/(KeyRotation|FamilyBackup|FamilyIdentity|IdentityStore|ParentKeystore|Backup\w*|LocalBackup\w*)\.kt", "RestoredParent"),
    (r"/(RemoteCommandRunner|SyncEngine|SyncManager|SyncState)\.kt",
     "RemoteCommand StaleCommand MultiDevice Request Grant Outage"),
    (r"core-sync/.*/(Protocol|Sealed|FamilyCrypto|SnapshotFit|ParentFit)\.kt",
     "Enrollment Policy RemoteCommand Reporting Grant LargePolicy RestoredParent"),
    (r"/(HeartbeatAlarm|UsageReport|UsageLedger|BatteryDrain|HealthAlerts|BlockReports|BlockLedger|PublishLedger|PublishHealth)\.kt",
     "Reporting HealthFlags RuleEvent Rescue"),
    (r"/Panic\w*\.kt", "Panic"),
    (r"/(RescueCode|Pin|PinLockout)\.kt", "Rescue Assisted"),
    (r"/ClockGuard\.kt", "ClockZone"),
    (r"/walcott/debug/|/WalcottApplication\.kt|/BootReceiver\.kt", "SafeMode Rescue"),
    (r"/DeviceHandback\.kt", "ChangeMode"),
]
# Parent screens and text: the simulated parent has no screens, so e2e proves nothing here.
UI = r"app/src/main/(res/|.*/walcott/ui/)|/data/(ThemeStore|WhatsNewStore)\.kt"
IGNORED = r"\.md$|^docs/|^\.github/|^scripts/|^\.gitignore$"


def git(*args):
    return subprocess.run(["git", *args], cwd=ROOT, check=True, text=True, capture_output=True).stdout


def scenario_files():
    return {f.name.removesuffix("ScenarioTest.kt") for f in SCENARIOS.glob("*ScenarioTest.kt")}


def check_map():
    """A scenario nobody mapped would silently stop being run, so refuse to plan without it."""
    mapped = {s for _, names in AREAS for s in names.split()} | set(f"{SMOKE} {DESTRUCTIVE}".split())
    wrong = mapped ^ scenario_files()
    if wrong:
        sys.exit(f"scripts/test-plan.py: scenario classes and its map disagree on: {', '.join(sorted(wrong))}")


def changed_since(base):
    tracked = git("diff", "--name-only", "--no-renames", base).split("\n")
    untracked = git("ls-files", "--others", "--exclude-standard").split("\n")
    return sorted({f for f in tracked + untracked if f})


def is_version_bump(path, base):
    if path != "app/build.gradle.kts":
        return False
    lines = [l for l in git("diff", "-U0", base, "--", path).split("\n") if re.match(r"[+-](?![+-])", l)]
    return all("versionCode" in l or "versionName" in l for l in lines)


def jvm_tasks(files, level):
    if level == "release":
        return ":core-rules:test :core-sync:test :parent-sim:test :app:testDebugUnitTest :app:lintDebug".split()
    build = any(re.search(r"^gradle|(^|/)[^/]*\.gradle\.kts$", f) for f in files)
    touched = lambda module: build or any(f.startswith(module + "/") for f in files)
    tasks = []
    if touched("core-rules"):
        tasks.append(":core-rules:test")
    if touched("core-sync") or touched("core-rules"):
        tasks.append(":core-sync:test")
    if touched("core-sync") or touched("parent-sim"):
        tasks.append(":parent-sim:test")
    if touched("app") or touched("core-sync") or touched("core-rules"):
        tasks.append(":app:testDebugUnitTest")
        if level == "push":
            tasks.append(":app:lintDebug")
    return tasks


def scenarios_for(files):
    found = set()
    for f in files:
        areas = [names for pattern, names in AREAS if re.search(pattern, "/" + f)]
        own = re.search(r"/(\w+)ScenarioTest\.kt$", f)
        if own:
            found.add(own.group(1))
        elif f.startswith("parent-sim/"):
            found.update(SMOKE.split())
        elif "/src/test/" in f or "/src/androidTest/" in f or f.startswith("app/schemas/"):
            continue
        else:
            found.update(" ".join(areas or [SMOKE]).split())
    return (found & scenario_files()) - set(DESTRUCTIVE.split())


def full_sweep_reason(files):
    hits = [f for f in files if re.search(CROSS_CUTTING, "/" + f)]
    if hits:
        return "touches code every scenario goes through: " + ", ".join(Path(f).name for f in hits[:4])
    last = re.search(r"Last full e2e sweep: `(v[^`]+)`", (ROOT / "docs/testing.md").read_text()).group(1)
    partial = len(git("tag", "--list", "v*", "--no-merged", last).split())
    if partial >= MAX_PARTIAL_RELEASES:
        return f"{partial} releases since the last full sweep ({last})"
    return None


def destructive_part(files, base):
    neighbours = [f for f in files if re.search(RELEASE_NEIGHBOURS, "/" + f)]
    # Hunk headers count too: they name the function the change is in.
    about_releasing = neighbours and re.search(RELEASE_WORDS, "\n".join(
        l for l in git("diff", "-U0", base, "--", *neighbours).split("\n")
        if re.match(r"@@|[+-](?![+-])", l)))
    if about_releasing or any(re.search(RELEASE_PATH, "/" + f) for f in files):
        return f"# TWICE, ~10 min each: the change touches how a phone is freed\n  {e2e('e2eReleaseTest')}"
    if neighbours:
        return f"# once, ~10 min: the change is next to how a phone is freed\n  {e2e('e2eReleaseTest')}"
    return ("# once, ~3 min: the change does not touch how a phone is freed\n  "
            + e2e("e2eReleaseTest", RELEASE_SMOKE.split()))


def e2e(task, names=None):
    filters = "".join(f" --tests '*.{n}ScenarioTest'" for n in sorted(names or []))
    return f"{GRADLE} :parent-sim:{task}{filters}"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("level", nargs="?", choices=["change", "push", "release"], default="change")
    parser.add_argument("--base", help="compare with this commit instead of origin/main or the last tag")
    parser.add_argument("--run", action="store_true", help="run the JVM part")
    args = parser.parse_args()
    check_map()

    if args.base:
        base = args.base
    elif args.level == "release":
        base = git("describe", "--tags", "--abbrev=0", "--match", "v*").strip()
    else:
        base = git("merge-base", "HEAD", "origin/main").strip()
    everything = changed_since(base)
    files = [f for f in everything if not re.search(IGNORED, f) and not is_version_bump(f, base)]
    print(f"{args.level}: {len(everything)} files changed since {base[:16]}, {len(files)} of them testable")

    tasks = jvm_tasks(files, args.level)
    # Coverage reports belong to CI, which is also where the release variant's tests run.
    jvm = f"{GRADLE} {' '.join(tasks)} -x jacocoTestReport" if tasks else None
    print(f"\nJVM:\n  {jvm or 'nothing to run'}")

    device = []
    behaviour = [f for f in files if not re.search(UI, f)]
    scenarios = scenarios_for(behaviour)
    if args.level == "release":
        reason = full_sweep_reason(files)
        if reason:
            device.append(f"# full sweep, ~75 min: {reason}\n  {e2e('e2eTest')}")
        else:
            device.append(e2e("e2eTest", scenarios | set(SMOKE.split())))
        device.append(destructive_part(files, base))
    elif scenarios:
        device.append(f"# once, when the change is finished; not after every edit\n  {e2e('e2eTest', scenarios)}")
    print("\nDevice (one emulator, nothing else building, shut it down after):")
    print("\n".join(f"  {d}" for d in device) or "  nothing to run")

    if any(re.search(UI, f) for f in files):
        print("\nScreens changed: look at them once on the emulator; no suite covers them.")
    if any(re.search(r"^app/schemas/|/WalcottDatabase\.kt$", f) for f in files):
        print("\nDatabase changed: run DatabaseMigrationTest (app/src/androidTest) on the emulator.")
    if behaviour and "SDK_INT" in git("diff", "-U0", base, "--", *behaviour):
        print("\nSDK_INT branches changed: before a release, repeat the device part on API 29 and API 36.")

    if args.run and jvm:
        sys.stdout.flush()
        sys.exit(subprocess.run(jvm, shell=True, cwd=ROOT).returncode)


if __name__ == "__main__":
    main()
