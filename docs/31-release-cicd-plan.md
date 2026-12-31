# Release / CI/CD Plan

## Repo and branching

Public GitHub repo `sotto-android` (license per the repo-licensing
conventions for apps - decide at repo creation, before first push). Trunk-based:
`master` is always releasable; short-lived branches for anything risky; no
develop branch ceremony for a solo project.

## CI (GitHub Actions)

`ci.yml` on every push/PR:
1. ktlint + Android lint
2. JVM unit tests (pipeline vectors, state machine, estimator)
3. Instrumented tests on emulator (x86_64 debug variant, stub model)
4. **Manifest guard:** `tools/check-manifest-permissions.sh` reads
   `aapt dump permissions` and compares each uses-permission name to the exact
   allowlist (constitution boundary 3, ADR-007). `local` may use only
   `android.permission.FOREGROUND_SERVICE`,
   `android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK`,
   `android.permission.POST_NOTIFICATIONS`,
   `android.permission.WAKE_LOCK`, and
   `page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`.
   `sync` may use that set plus `android.permission.INTERNET`, and it must
   use `INTERNET`. A longer name that only contains an allowed token fails
   the job. CI runs the guard on the local and sync debug APKs.
   `tools/check-manifest-permissions-test.sh` is the regression check.
5. Assemble debug APK as a workflow artifact

Both workflows fetch the sherpa-onnx AAR and the Kokoro model archive with
`tools/fetch-third-party.sh`; the `third_party` directory is cached. That
script records the SHA-256 of each artifact and verifies it on every run -
after a fresh download and after a cache restore - then re-extracts the
model from the verified archive (the optional fp32 weights are verified
the same way when present). A mismatch fails the job and removes the bad
file. Both workflows key the `third_party` cache by the hash of
`tools/fetch-third-party.sh`, so recording new digests in that script
misses the old cache and downloads the recorded bytes once under a fresh
key. A mismatch under the current key still fails until that cache entry
is deleted, because an exact-key cache hit is never re-saved.
`tools/fetch-third-party-test.sh` is the regression check and
runs before the fetch in both workflows. `release.yml` pins every action
to a commit SHA (the trailing comment names the version), so a moved or
compromised action tag cannot change the code a release runs.

`fast-voices.yml`, on pushes to `faster-engine` or by hand, makes the ADR-012 test
build: `tools/fetch-phonon.sh` builds Phonon's library with the runner's NDK from
a commit-pinned source and rebuilds the checkpoint, which must match a recorded
digest (`tools/fetch-phonon-test.sh` is the regression). It runs lint, the unit
tests, and the manifest guard, and uploads two debug-signed `local` APKs as run
artifacts, with int8 and with full-precision Kokoro. Their application ids end in
`.fast` and `.fast.fp32`, so they install beside the released app. The debug key is
kept in the Actions cache so that a newer test build installs over an older one.
It publishes nothing, and `release.yml` never passes `-Pphonon`.

`release.yml` on tag `v*`:
1. Everything in ci.yml
2. Assemble signed arm64 release APKs for both flavors (model assets included)
3. Run the same manifest guard on both release APKs. A name outside the
   allowlist fails the job before `gh release create`, so the release is not
   published.
4. Generate checksums; attach APK + SHA-256 to a GitHub release
5. Release notes template includes: version, the re-measured RTF/battery
   numbers (30-testing-plan.md), and the `aapt dump permissions` output -
   publishing the no-network proof with every release

Build hosts: GitHub-hosted runners. Local builds work on the VPS only if the
disk situation allows (the Cascade build-output-on-volume pattern applies);
develop primarily against a local machine or the runner artifacts.

## Signing

- Dedicated keystore for this app, generated fresh with a strong password -
  explicitly not repeating the MacroTracker weak-keystore-password mistake.
- Keystore lives outside any repo; CI receives it as base64 GitHub secrets
  (`KEYSTORE_B64`, `KEYSTORE_PASS`, `KEY_ALIAS`, `KEY_PASS`).
- Recovery documented privately (password manager + offline copy). Losing this
  key forfeits upgrade continuity for sideload users - treat accordingly.

## Versioning

Semver tags. `versionCode` = monotonic integer; `versionName` = tag.
Data migrations: Room schema versions reviewed at every release; an upgrade
install over the previous release is part of release criteria.

## Distribution

1. GitHub release (primary, from 1.0 - ADR-006)
2. F-Droid: evaluate after 1.0 (reproducible-build work is the cost)
3. Play: separate decision post-1.0; if taken, `release.yml` grows an AAB +
   Play Asset Delivery lane and the 32-compliance-checklist items activate

## Rollback

Sideload rollback = reinstall previous APK (allow `versionCode` downgrade via
uninstall/reinstall; Room migrations are forward-only, so document that
downgrade may need a data reset). Keep the last three releases' APKs attached
to GitHub releases permanently.
