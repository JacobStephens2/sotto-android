# ADR-008: In-app narration commands use a non-exported entry point

Status: accepted
Date: 2026-11-11

Ownership clarification (2026-11-12):
[ADR-009](ADR-009-retained-narration-ownership.md) moves ordinary worker
coordination behind an attachment owned by the media service. This ADR still
governs command entry and exported Media3 transport access.

Session authorization update (2026-11-18, issue #32):
Exported `NarrationService` restricts Media3 session access across both
`onGetSession` and `MediaSession.Callback.onConnect` (installed via
`MediaSession.Builder.setCallback`) using one controller authorization check.
It accepts only same-UID controllers (`Process.myUid()`) and verified trusted
controllers (`controllerInfo.isTrusted`, checking `controllerInfo.packageName`
against `PackageManager.getPackagesForUid(controllerInfo.uid)` when UID packages
are resolvable and `uid != Process.SYSTEM_UID`). `onGetSession` continues to
return the session for negative-UID internal `MediaSessionService` intents
(`controllerInfo.uid < 0`). All other controllers are rejected (`null` from
`onGetSession`; `MediaSession.ConnectionResult.reject()` from `onConnect`).

Media-button update (2026-11-25, issue #38):
`NarrationService.onStartCommand` forwards `Intent.ACTION_MEDIA_BUTTON` to the
Media3 session only when the intent data is the active session URI, or when the
caller is still inside a binder transaction and is this app
(`Binder.getCallingUidOrThrow() == Process.myUid()`) or the system
(`Process.SYSTEM_UID`). `ActivityThread` delivers `onStartCommand` after that
transaction ends, and `Binder.getCallingUid()` then reports this process for
every caller, so a media-button start with no session URI and no live caller
is ignored. Media3 notification actions carry that URI, so play, pause, and
seek on the playback notification keep working. Any other media-button start
is ignored and is not passed to `MediaSessionService`. Same-UID and verified
trusted controller access is unchanged.

Random session id update (2026-12-02, issue #42):
`NarrationService` builds its `MediaSession` with a random per-session id
(`MediaSession.Builder.setId(UUID.randomUUID().toString())`) instead of the
Media3 default empty id. Media3 1.4.1 builds the session URI from that id plus
`SystemClock.elapsedRealtime()` at build time, and another app can read
elapsedRealtime itself when it starts the exported service, so a default-id
URI was forgeable by guessing that timing. A random id makes the URI the
media-button check accepts unguessable. Notification actions still carry the
active session URI, and same-UID, verified trusted, system, and this-app
media-button access is unchanged.

## Decision

Start narration, play, stop narration, the sleep timer, and delete are accepted
only by `InAppNarrationService`, which is not exported and has no intent-filter.
The UI is the caller. `NarrationService` stays the exported `MediaSessionService`
and ignores those actions. It still binds the Media3 session, so transport
controls (play, pause, seek) keep working through the session.

## Context

`NarrationService` has to be exported: the system binds
`androidx.media3.session.MediaSessionService` to drive the media session. Those
five actions were handled in its `onStartCommand`, and any other app can start
an exported service. That let another app start narration, play an oration,
stop narration, arm the sleep timer, or delete an oration and its files.

The commands need the player and the narration worker, which stay in the one
foreground media service (ADR-003). The non-exported service only accepts the
intent and hands it to that owner inside the process. A blank start of the
exported service wakes the owner when it is not running; the command is not
put on that intent.

## Consequences

- Another app's intent with those actions does nothing. Same-app code can still
  start `InAppNarrationService`; the UI is the only caller in this codebase.
- A stop that arrives before synthesis starts does not load the model. The
  oration is marked stopped unless it was already complete.
- Rules out handling narrate, play, stop narration, sleep timer, or delete in
  `NarrationService.onStartCommand`. Does not rule out ordinary Media3
  transport controls for same-UID or verified trusted controllers; rules out
  granting `MediaSession` access to untrusted or UID-mismatched controllers.
- Rules out forwarding a media-button start that neither carries the active
  session URI nor comes from this app or the system while that caller is still
  inside a binder transaction. A start that arrives with no session URI after
  the platform has cleared the caller is ignored. Does not rule out
  notification actions, which carry that URI.
- Rules out building the `MediaSession` with the Media3 default empty id:
  the session URI derived from it depends only on elapsedRealtime, which
  another app can read, so it cannot serve as proof of a notification start.
  A random per-session id is required; it changes on each service creation
  and nothing in the app may depend on a stable session id.
