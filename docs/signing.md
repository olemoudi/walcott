# Release signing

Walcott updates itself silently on the child's phone, as Device Owner. The **only** thing
standing between a child and an APK of their own making is the platform's rule that an update
must be signed with the same key as the installed app. So the signing key is the root of trust
of the whole product, and it lives **outside this repository**.

## History

Until 0.106 the release key was committed to this public repository on purpose — a family beta
with "no secrets" — and 0.107 rotated it out with an APK Signature Scheme v3 lineage, so that
installed phones could keep updating. In 2026-12 the app was uninstalled from every device and
started over as **`es.makensi.android.walcott`** (it was `dev.walcott`), on a key generated for
it, with **no lineage**: a new package has no installed base to carry along, and a lineage would
have left the public original key as the first certificate in the chain. Nothing signed with
either old key can install as this package's update.

The release certificate (`CN=Walcott, O=makensi.es, C=ES`, RSA 4096) has SHA-256

```
92:47:82:6F:2F:67:73:55:BC:D1:99:1E:ED:19:51:30:71:77:A5:95:93:B8:CD:C5:30:9E:48:37:7D:38:7C:21
```

and it is what is registered for the package with Google's Android developer verification, which
lets the app keep being sideloaded on certified devices without Play.

## Where the key is

- **CI**: repository secrets `SIGNING_STORE_B64` (the keystore, base64), `SIGNING_STORE_PASSWORD`,
  `SIGNING_KEY_ALIAS` (`walcott`), `SIGNING_KEY_PASSWORD`. `release.yml` decodes it into
  `$RUNNER_TEMP`, builds the release APK **unsigned**, and signs it with `scripts/sign-apk.sh`.
- **ole's machine**: `~/.walcott-signing/walcott-release-makensi.jks` and its password file, named
  from `local.properties` (`walcott.signing.storeFile`, `.storePassword`, `.keyAlias`,
  `.keyPassword`). `local.properties` is gitignored.

**Back the keystore up somewhere that is not this laptop.** Losing it means no release can ever
be installed as an update again.

Without a key configured, `assembleRelease` produces an unsigned APK and `assembleDebug` uses the
SDK's throwaway debug key — which cannot be installed over a Device Owner build, and that is the
point: other developers can build and test, and cannot produce something a child's phone accepts.

## Signing a build by hand

```sh
scripts/sign-apk.sh <in.apk> <out.apk>
```

Aligns, signs with the key (v2 + v3; minSdk 29 needs no v1), and runs `scripts/verify-apk.sh`,
which refuses an APK whose signer is not the certificate the enrollment QR pins. This is what CI
runs, and what the parent-sim harness uses for the emulator (see `parent-sim/README.md`).

`version.json` carries the APK's `sha256`; `Updater` refuses a download that does not match it,
and caps the download size. Both are defence in depth — the signature at install time is the gate.

## Changing the key

Don't. Every installed phone refuses an update signed with another key, so a new key means a
factory reset of every child — and a new registration with Google. If the key is ever
compromised, `apksigner rotate` can still start a v3 lineage from this one (see git history for
how 0.107 did it); remember that the enrollment QR must then keep naming the OLDEST certificate.

## The enrollment QR names the release certificate

A factory-reset phone checks the APK it downloads against the certificate checksum in the parent's
enrollment QR; Android's provisioning reads it with `GET_SIGNATURES` and hashes it with SHA-256.
The QR carries that checksum (base64url) as a constant,
`DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM`, pinned by `ProvisioningChecksumTest`.

The checksum is not a secret and proves nothing about who built an APK. What protects enrollment
is where the APK comes from: a fixed `github.com` release URL over HTTPS. The QR is shown on the
parent's own phone, next to the phone being set up.
