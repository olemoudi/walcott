# Release checklist

What "cutting a release" means for this app, in order. A device pass is not optional: it is the
only proof that a phone can be freed, and that is the one thing a release of a parental-control
app must never break. How much of the device suites a release needs is what
`scripts/test-plan.py release` answers (see `docs/testing.md`).

1. `export JAVA_HOME=~/.jdks/jdk-17.0.19+10` (java is not on the PATH here).
2. `scripts/test-plan.py release --run` — every JVM suite green, and lint too. Lint is not part of `test`
   and the `CI` workflow runs it with `abortOnError`, so a release cut on `test` alone can leave
   main red behind a perfectly good APK (0.118 did).
3. Emulator up and awake, Device Owner provisioned, the **debug build signed with the release
   key** installed (`scripts/sign-apk.sh`, see `parent-sim/README.md` and
   `docs/signing.md`). Do not rebuild while a suite is running.
4. The `e2eTest` command the plan printed — green, and it says how many scenarios ran. After a
   full sweep, update the "Last full e2e sweep" line in `docs/testing.md`.
   Then `adb shell am broadcast -n es.makensi.android.walcott/.debug.PolicySeedReceiver --es mode provisioning_checksum`
   and check the log says `match=true`: the enrollment QR's checksum is what Android's provisioning
   will compare against the published APK (see `DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM`).
   No scenario enrolls a phone from the QR, and 0.107 to 0.111 shipped a QR no phone could use.
   Whenever signing or provisioning changed, also enroll one factory-reset phone from the QR.
5. The `e2eReleaseTest` command the plan printed — green, and **twice in a row** when the plan
   says so (the release touches how a phone is freed). Each scenario gives up
   Device Owner and puts it back; a red one is the scenario's fault until proven otherwise (see
   the four questions in `parent-sim/README.md`).
   When a change touches version-gated platform code (`Build.VERSION.SDK_INT` branches: location,
   time, restrictions, foreground-service types, Do Not Disturb), also run one `e2eTest` pass on an
   **API 29** and an **API 36** AVD — the oldest Android the app supports and the newest family
   phones run. The API 36 `google_apis` image is under `~/Android/Sdk/system-images`; API 29 has to
   be fetched first (`sdkmanager "system-images;android-29;google_apis;x86_64"`).
6. Shut the emulator down (`adb -s <serial> emu kill`).
7. Bump `versionCode` and `versionName` in `app/build.gradle.kts`; write the What's New entry.
8. Commit, tag `vX.Y.Z-beta`, push the tag. CI builds the APK, signs it with the key in the
   `SIGNING_*` secrets, and publishes it with its `sha256` in `version.json`.
   `scripts/sign-apk.sh` ends by running `scripts/verify-apk.sh` (v3 signature, the
   enrollment QR's pinned certificate as the only signer, no lineage, 16 KB alignment); run it by hand on any APK signed
   some other way before it reaches a phone.
