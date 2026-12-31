# Tasks - sotto-android (living)

Status: release hardware gates remain; ordinary/Lab narration and opt-in sync
coordination share retained process-wide ownership (issues #15-16, #24).
Oration publication shares final-file ownership (issue #28). Document intake
owns complete validation (issue #30). Exported MediaSession authorization
restricts controllers across `onGetSession` and `onConnect` (issue #32).
PlayerScreen delegates to client `OrationPlayer` with MediaSession parity and
unattached deletion invalidation (issue #34). Library actions follow the current
Oration and sync admits explicit uploads by identity (issue #36). A media-button
start is forwarded only for the active session URI, or when this app or the
system is still the binder caller (issue #38).
Library download admission and progress follow the Oration's ID and creation
time (issue #40). The narration media session gets a random per-session id so
its session URI cannot be forged from the Media3 default id (issue #42).
Server narration stays with the connection and voice chosen in Confirm through
submission, polling, and Library reconciliation (issue #44).
The manifest guard compares each uses-permission name to the exact
constitution boundary 3 and ADR-007 allowlist, on both flavors' debug and
release APKs, and does not publish a release that fails it (issue #46).
Confirm delegates draft state and submission to the Oration draft (issue #50).
Library reconciliation orders local writes with connection changes and
binds title pushes and receipts to the saved Oration (issue #52).
Oration transfer owns shared downloads and uploads within a connection (issue #54).
The release workflow pins its actions to commit SHAs, and the third-party
fetch verifies recorded SHA-256 digests after download and cache restore
(issue #56).
A separate test build can narrate with a second, faster engine (ADR-012, proposed).
Updated 2026-12-31.

## Fast voices test build (ADR-012, proposed)

- [x] Phonon 31M behind the managed synthesizer seam, routed by voice id
- [x] Bit-for-bit repeatable chunks on an arm64 runner at 1 to 4 threads
- [x] Lab: engine switch, 1 to 4 threads, battery per hour of finished audio
- [x] Test APKs beside the installed app, with int8 and full-precision Kokoro
- [ ] 30-minute phone runs, recorded in _state.md Measurements
- [ ] Listening comparison, and the owner's decision on ADR-012
- [ ] If accepted: voice licence confirmed, makers' own checkpoint pinned, crate
      notices shipped, constitution rule 6 amended

## Pinned release actions and verified third-party digests (issue #56)

- [x] Pin every release workflow action to a commit SHA, with the version
      named in a trailing comment
- [x] Record and verify SHA-256 digests for the sherpa-onnx AAR and the
      Kokoro archive after download and after cache restore (fp32 weights
      verified when present), re-extracting the model from the verified archive
- [x] Cover download and cache-restore digest mismatches in
      `tools/fetch-third-party-test.sh`, run by both workflows before the fetch
- [x] Key the `third_party` cache by the fetch script hash in both
      workflows, so recorded-digest changes miss stale cached bytes

## Oration transfer (issue #54)

- [x] Share session work, progress, completion and cancellation across both directions
- [x] Expose the connection's pending upload names to Library reconciliation
- [x] Cover overlapping transfers, cancelled callers, pre-dispatch cancellation,
      late progress across reconnect and deletion across creation times

## Library reconciliation (issue #52)

- [x] Keep one retained pull per connection, including the fresh pull after
      Server narration, and share modification-time refresh with upload
- [x] Order Library writes with connection changes and revalidate title pushes
      before dispatch and receipt
- [x] Cover both pull commit orderings and the queued and in-flight rename
      replacement races through `SyncCoordinator`
- [x] Record the ordering rules in the glossary, architecture, sync contract,
      and testing plan

## Oration draft (issue #50)

- [x] Give Confirm one screen-scoped interface for draft state, submission,
      restoration, and Library handoff
- [x] Cover repeat server submission and disposal during blocked local
      publication through the visible controls
- [x] Record the interface in the glossary, code index, architecture,
      testing plan, and session handoff
- [x] Pass both flavor unit suites and Android lint with screenshot recording
      disabled

## Exact manifest permission allowlist (issue #46)

- [x] Compare each uses-permission name to the exact names constitution
      boundary 3 and ADR-007 allow, in one guard shared by CI and release
- [x] Run that guard on the local and sync debug APKs and on both release
      APKs, and do not publish a release whose name is outside the set
- [x] Keep `tools/check-manifest-permissions-test.sh` as the regression check

## Server narration request ownership (issue #44)

- [x] Bind Confirm's explicit server voice selection to the connection that
      offered it and restore the local voice when the selection becomes obsolete
- [x] Reserve and report only the matching Server narration request, including
      matching-connection expiry and Activity recreation
- [x] Reconcile the submitting connection's Library with a fresh pull after a
      named terminal result
- [x] Cover account, request, and Library races through `SyncCoordinatorTest`
      and `SyncUiTest` and update the governing docs

## Random media-session id (issue #42)

- [x] Build the narration `MediaSession` with a random per-session id instead
      of the Media3 default empty id
- [x] Cover a media-button start forged with the default id plus the active
      elapsedRealtime segment, and per-session id randomness, in
      `NarrationCommandsTest`; keep notification and system media controls
- [x] Update ADR-008 plus the governing architecture, testing, and style notes
- [x] Validate both flavors' JVM suites and Android lint

## Library download admission (issue #40)

- [x] Use the Oration's identity for Library download requests, progress, and
      repeat-tap suppression
- [x] Prepare the transfer from current Room state in Oration publication and
      keep independent reservations for replacements
- [x] Cover stale identities, concurrent replacements, current transfer facts,
      joining, and idempotency while retaining account-replacement rollback coverage
- [x] Update governing docs and verify both flavors' JVM suites, Android lint,
      screenshot goldens, and manifest permissions

## Media-button starts (issue #38)

- [x] Forward a media-button start only when it carries the active session URI,
      or when this app or the system sent it
- [x] Keep playback notification actions working and ignore every other
      media-button start; leave same-UID and verified trusted controller access
      unchanged
- [x] Cover the cases in `NarrationCommandsTest` and update ADR-008 plus the
      governing architecture, testing, and style notes
- [x] Validate both flavors' JVM suites and Android lint

## Live Library selection and upload admission (issue #36)

- [x] Resolve the open sheet from current Room rows and close it when its
      selected ID and creation time disappear.
- [x] Share local upload eligibility, admit by ID and creation time, reserve
      both server names, and link and log only the matching unlinked Oration.
- [x] Cover live selection, upload feedback, admission and transfer sharing
      through `SyncUiTest` and `SyncCoordinatorTest`.

## Client Oration player (issue #34)

- [x] Introduce client `OrationPlayer` facade (`shell/playback/OrationPlayer.kt`)
      behind internal `PlayerTransport` and `PlayerCommands` seams with
      `OrationPlayer.setFactoryForTest` and discrete/timeline state flows
- [x] Enforce cross-Oration isolation (`seekTo`, `skipBack`/`skipForward`, `setSpeed`,
      active `pause`, gated `ACTION_PLAY`), `STATE_ENDED` catching-up vs replay,
      pre-load position/duration synthesis, and active-only 250 ms ticking
- [x] Configure `15,000 ms` ExoPlayer skip increments, publish sleep-timer
      extras into `MediaSession.setSessionExtras`, and invalidate
      `PlaybackPersistence` on closing-owner `stopForDeletion` and unattached
      Lab `ResetGate`
- [x] Refactor `PlayerScreen` to `OrationPlayer`, leaf `PlayerTimeline` with
      scrub-on-release, scrollable body, and `Missing` view; make `DropCapText`
      updates idempotent across unchanged inputs while applying color/size changes
- [x] Cover contracts in `OrationPlayerTest`, `PlayerScreenTest`,
      `OrationPlaybackTest`, and `NarrationCommandsTest`; update docs and verify
      both flavors' lint, tests, Roborazzi goldens, APKs, and manifest guards

## Exported MediaSession authorization (issue #32)

- [x] Install `MediaSession.Callback` via `MediaSession.Builder.setCallback` and
      enforce one authorization check across `onGetSession` and `onConnect`
- [x] Accept same-UID, verified trusted (checking resolvable non-system UID
      packages), and negative-UID internal `onGetSession` intents; reject others
- [x] Add regression tests in `NarrationCommandsTest` covering same-UID,
      trusted, negative-UID, untrusted, and UID-mismatched controllers
- [x] Update governing architecture, testing, style, ADR-008, and handoff docs
- [x] Validate both flavors' JVM suites, Android lint, and manifest guards

## Document intake (issue #30)

- [x] Replace caller read/check sequencing with one suspending typed intake
- [x] Bound retained stream text while preserving complete trimming, UTF-8,
      replacement decoding, file BOM, and normalized size semantics
- [x] Own off-main opening/read/validation/closure and cooperative cancellation
- [x] Fence Activity delivery, render Reading, restart unfinished restoration,
      preserve completed screens, and guard Write while retaining rejected text
- [x] Cover intake outcomes and real Activity intent, failure, Back, recreation,
      and Write behavior; retain independent publication validation
- [x] Update glossary, governing input/architecture/testing/style/reading docs
- [x] Validate both flavors' JVM suites and Android lint
- [x] Complete independent Standards/Spec review and prepare a ready PR

## Oration publication (issue #28)

- [x] Deepen creation into one explicitly injected process publication owner for
      creation, gate preparation, downloaded files/Room facts, removal, and sweep
- [x] Fence stale download attempts with fresh rows, creation identity, server
      name, removal generation, availability, and sync caller validity
- [x] Serialize promotion, fsync, downloaded-row/log commit, and pre-commit
      rollback; restore previous finals and preserve unrelated files
- [x] Keep writer/playback fencing and drain in narration, and remote transfers,
      sessions, progress, and staging cleanup in sync
- [x] Cover partial file operations, log rejection, deletion/sweep orderings,
      same-ID recreation, and the account-replacement race with real Room/files
- [x] Update glossary, ADR-010, architecture/data/testing/coding/reading guidance
- [x] Validate both flavors' JVM suites and lint with screenshot verification,
      manifest guards, retained instrumentation or concrete environment blocker
- [x] Complete independent Standards and Spec review and prepare ready PR

## Oration playback (issue #26)

- [x] Delegate playback policy from the Android media owner to one domain
      interface and a narrow Media3 output adapter; retain resource lifetime
- [x] Order explicit/listen-now selection, durable-growth refresh, coherent
      positions, synchronous deletion, reusable gates, sleep, and close
- [x] Share deletion-fenced application-only FIFO positions across replacement
      owners, with asynchronous close completion and no main-thread join
- [x] Cover the caller interface with controlled scheduling and real Room/files;
      retain real Media3, Lab reset, durability, and sync timestamp coverage
- [x] Update governing docs and validate both flavors, lint, screenshots with
      recording disabled, manifest guards, instrumentation or concrete blocker,
      and independent Standards/Spec review

## Opt-in sync deepening (issue #24)

- [x] Consolidate sync behind nullable process-wide `SyncCoordinator` and
      `SyncCoordinatorProvider` (`null` in `local`; retained singleton with
      `setForTest`/`shutdownForTest` in `sync`), removing `SyncProvider`,
      `DownloadProgress`, and `RealSync`
- [x] Separate Room `updatedAt` from `setPlayhead`, `markSynced`, and
      `setDownloaded` (`Int` row counts) without a schema migration; preserve
      existing `local` and `sync` APK permissions verbatim
- [x] Implement `RealSyncCoordinator`, `RemoteServer`/`SottoApi`, and
      `CredentialStore`/`EncryptedCredentialStore` inside `src/sync/` (single-flight
      sync, monotonic epoch fencing, `401` auto-disconnect, external
      `sync-staging/`, `deletingIds` cancellation and 0-row rollback, bounded
      `ServerNarrationState` polling, percent-encoding, cancellation socket close)
- [x] Migrate `SottoActivity` callers (Library, Oration sheet upload, Account,
      Confirm, About) and prove behavior in `QueuePersistenceTest` plus
      `src/testSync/` (`SottoApiContractTest`, `SyncCoordinatorTest`, `SyncUiTest`)

## Durable Oration narration (issue #22)

- [x] Share ordinary/gate source preparation, lifecycle, chunk metadata/logs,
      sink closure, and outcomes in one internal operation; absorb outcome recorder
- [x] Preserve retained coordination/model lifetime and finite ordinary/gate
      differences, with one injected clock throughout shared execution
- [x] Cover attached-command setup/chunk/preparation failures and clocks with
      real Room/files, including Stop/detach during previous-model close
- [x] Validate both flavors' JVM/lint/screenshot checks, relevant Room/ADTS
      instrumentation or concrete blocker, manifest guards, and Standards/Spec review

## Oration creation (issue #20)

- [x] Share ordinary/gate publication and orphan cleanup behind one process
      OrationCreation instance; publish source before transactional row/log
- [x] Await local Confirm creation off-main, prevent duplicate submission, and
      retain fields with retryable save errors
- [x] Cover real Room/files publication ordering, faults, contention, collisions,
      orphan remnants, legacy gates, and Confirm success/failure
- [x] Validate both flavors' JVM/lint/screenshot checks, relevant Room/gate
      instrumentation, and Standards/Spec review; record results in `_state.md`

## Narration ownership (issues #14-16)

- [x] Issue #15: attached ordinary narration commands, durable retry FIFO,
      retained Stop/deletion/drain, managed model lifetime, and interface tests
- [x] Glossary and ADR-009 document ordinary process retention, off-main drain,
      callback fencing, and the existing Android media owner
- [x] Governing architecture/data-model/coding/testing guidance distinguishes
      ordinary ownership from the still-independent Lab caller
- [x] Validate issue #15 with both flavors' JVM/lint/screenshot checks, relevant
      Room/adapter instrumentation, and existing manifest guards; record results
      in `_state.md`
- [x] Issue #16: route Lab gate/measurement/thread changes/Stop/reset through
      the shared owner; cover cross-caller exclusion, drain, recovery, and legacy data
- [x] Complete ADR-009 and architecture/diagnostic/data-model/test guidance for
      process-wide ownership, diagnostic Busy, waiting FIFO, and reserved gate
- [x] Validate issue #16 with both flavors' JVM/lint/screenshot checks, relevant
      Room/ADTS instrumentation and manifest guards; record review and results
- [x] Review Spec #14 as a whole, repair gate playback reset/recreation and shared
      outcome persistence, and validate both flavors plus Room/ADTS instrumentation

## Now (Phase 0 - SPIKE-001)

- [x] Create `sotto-android` repo (created private 2026-06-12:
      github.com/JacobStephens2/sotto-android); license decision still open
- [x] Copy this doc-set into the repo (canonical here as docs/ since
      2026-06-12; server copy is non-canonical) - server-README pointer pending
- [ ] Bare spike app: sherpa-onnx dependency, bundled Kokoro int8 + voices,
      synthesize fixed 2,000-word text to PCM on-device
- [x] Measured on device (2026-06-12): sustained RTF 1.06x/30.7min, 19.5%/hr,
      thermal NONE, peak PSS 793-1080MB, APK 203MB - see `_state.md`
- [x] Audio container DECIDED: ADTS AAC via MediaCodec (appendable,
      frame-boundary truncatable, ExoPlayer-native, deterministic per-chunk
      with a fresh codec) - AdtsAacEncoder, instrumented-tested 2026-06-12
- [x] Gate decision recorded in `_state.md`: **PASS - proceed** (2026-06-12)

## Phase 1 - engine

- [x] **Server repo:** `tools/generate_pipeline_vectors.py` + 24-case
      pipeline-vectors.json committed (sha256 7566642d...) - 2026-06-12
- [x] Port cleanMarkdown + chunk - all 24 vectors green on JVM (engine/text/TextPipeline.kt) - 2026-06-12
- [x] Room schema per 11-data-model.md (v1 baseline, exportSchema) - 2026-06-12
- [x] NarrationEngine durability/resume + instrumented kill-test (DB-reopen +
      crash-garbage, byte-identical, on emulator) - 2026-06-12
- [x] Job log writer + coverage assertions (in RoomResumeTest) - 2026-06-12

## Phase 2 - vertical slice (21-vertical-slice-plan.md)

- [x] Share-intent → Confirm (derived title, estimate) → narrate → library row
      (verified end-to-end on emulator via uiautomator/state, 2026-06-12)
- [x] NarrationService (Media3 MediaSessionService) + MediaSession w/ metadata
      (session live with title/artist on emulator) - 2026-06-12
- [x] Playhead governor: 2s loop persists playhead + re-resolves the growing
      ADTS file on STATE_ENDED while narrating - 2026-06-12 (device validation pending)
- [x] ci.yml flavor-aware (both flavors, per-flavor guards); release.yml
      tag-triggered signed dual-flavor release w/ aapt proof in notes - dry run
      via v0.3.1 tag 2026-06-12
- [ ] One week of daily real use - exit gate

## Phase 3 - v1 surface

- [x] Library long-press sheet: rename / delete (in-app non-exported command,
      real deletion; ADR-008) /
      source view / export via SAF - 2026-06-12
- [x] Player screen over MediaController: seek slider, 15s skips, speed chips
      (0.8-2x), sleep timer (15/30/60, service-side), catching-up state - 2026-06-12
- [x] Voice picker w/ bundled previews + AUTHORITATIVE sid map (from sherpa's
      generate_voices_bin.py - af_heart=3; early builds spoke af_alloy=0);
      calibrated estimate (median of completed orations) - 2026-06-12
- [x] About: provenance + no-network claim + on-device activity log - 2026-06-12
      (enforced by AboutScreenTest per flavor since 2026-10-15; constitution 6)
- [x] PRD edge cases (code + JVM/emulator verified) - 2026-10-15:
      storage-full = NarrationResult.StorageFull, partial trimmed to the last
      durable chunk, STOPPED with the cause shown, resume byte-identical;
      queueing = FIFO single worker (already in place); thermal catch-up =
      playhead governor + "Catching up" (already in place); encoding/intake =
      Intake (UTF-8 w/ replacement, BOM dropped, empty refused, 400 KB cap),
      shared/opened .txt/.md files (PRD F1). Still needs the on-device pass
      (storage-full and thermal can't be produced on the emulator honestly).
- [x] Lint in CI; fixed a crash on Android 10-13 (TextPipeline used
      Matcher.appendReplacement(StringBuilder), API 34) - 2026-10-15

## Phase 4 - release 1.0

- [x] Keystore: 4096-bit RSA, 32-char random password, SOPS/age-encrypted
      backup at ~/.config/sotto/release-signing.env.sops (verified by decrypt
      BEFORE plaintext removal), CI secrets pushed; signing via SOTTO_* env -
      2026-06-12
- [x] README (claim + verification command + flavor table), PRIVACY.md,
      adaptive launcher icon from the brand mark - 2026-06-12
- [x] License DECIDED: GPL-3.0 (espeak-ng inside sherpa-onnx is GPL-3.0, so
      the combined work is copyleft regardless; matches app-repo conventions).
      LICENSE + ATTRIBUTIONS.md committed - 2026-06-12
- [x] Repo public (pre-flip audit: gitleaks clean over full history, no
      keystore/credentials ever committed, CI secrets only reachable from
      maintainer-pushed v* tags) - 2026-10-15
- [ ] Publish `local` + `sync` artifacts together - GitHub release (decided:
      sync is in 1.0, so Phase 5 completes first)

## Phase 5 - sync (ADR-007, 12-api-contract.md)

- [x] **Server repo:** /api/v1 token auth + account-page token management - 2026-06-12
- [x] **Server repo:** library endpoints, sidecar-honoring; .aac/.m4a first-class
      across the web app - 2026-06-12
- [x] App sync source set: stdlib-only API client, Connect screen,
      EncryptedSharedPreferences token - 2026-06-12
- [x] Pull/download/push/rename-LWW per the contract - 2026-06-12
- [x] Sync-flavor CI guard (INTERNET only) - shipped with Phase 4's flavor split
- [x] E2E both directions against the LIVE server (emulator, throwaway account,
      cleaned up): connect → sync (1 new) → download → playing; narrate →
      upload → server sidecars + audit line - 2026-06-12

## Phase 3 addenda

- [x] fp32 A/B: ear-verdict **fp32 wins** (the int8 "ring" is gone). v0.4.x
      open decision: make fp32 the default if it stays >=1x RTF on-device.
- [x] Read-along: the Player screen shows the full source text (scrollable),
      readable while the oration is still synthesizing (v0.4.1).

- [x] In-app Write/paste entry (v0.3.2). Planning note: PRD S1 had it from the
      start and the slice deferred it, but Phase 3's checklist never picked it
      up - Jacob's request caught the dropped thread. Lesson: when a slice
      defers an item, file it into a named phase immediately.

## Open questions

- [x] ~~Ship `sync` flavor at 1.0 or as 1.1?~~ **Decided 2026-06-12: sync ships
      at 1.0.** Phase 5 server work therefore precedes the 1.0 release; both
      artifacts (`local`, `sync`) publish together.
- [ ] Final display name (Concept Brief candidates)
- [ ] F-Droid: pursue at 1.0 or later? Model-asset policy question
      (32-compliance-checklist.md)
- [ ] Playhead-position sync (v1.1 candidate, needs API extension)
