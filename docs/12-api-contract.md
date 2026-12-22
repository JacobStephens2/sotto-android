# API Contract - sotto server sync API v1

The HTTP contract between sotto-android's `sync` flavor and the sotto server
(app.py). This document is normative for both sides; the server work it implies
is tracked in tasks.md and does not exist yet. Versioned under `/api/v1/`.

## Design constraints

- Additive to app.py - no change to existing session-cookie web auth.
- Token auth, because the app is not a browser: no cookies, no CSRF.
- The server's library remains filename-keyed (slug + sidecars); the API
  exposes that model rather than inventing a new one.
- The app narrates on-device by default; this API moves finished orations and
  metadata, and (additively) lets a connected account ask the server to narrate
  - the one way to reach the paid OpenAI backend, which never runs on-device.

## Authentication

`POST /api/v1/token`
Body: `{"email": "...", "password": "..."}`
→ `201 {"token": "<opaque>", "created": "..."}`

- Verifies against users.json exactly like web login; rate-limited (5/min/IP);
  every issue/revoke writes an audit line (server boundary 5).
- Token: `secrets.token_urlsafe(32)`, stored **hashed** server-side in
  `state/api_tokens.json` with `{email, created, last_used, label}`.
- Tokens are listed and revocable on the web account page.
- All other endpoints: `Authorization: Bearer <token>` → 401 if absent/invalid.

`GET /api/v1/me`
→ `200 {"email": "...", "may_openai": true, "kokoro_voices": [...],
"openai_voices": ["onyx", ...], "default_voice": "af_heart"}`
Connection test and capability probe. `openai_voices` is non-empty only for
accounts in the server's `LECTOR_OPENAI_ALLOWED` set. Confirm offers those
voices when the current connection reports `may_openai` and advertises at
least one voice.

## Server-side narration

`POST /api/v1/narrate`
Body: `{"text": "...", "voice": "onyx", "title": "...", "notify": false}`
→ `202 {"job_id": "<hex>", "status": "queued", "voice": "...", "backend": "openai|kokoro"}`

- Runs the same job machinery as the web `/convert`; the result **auto-saves**
  to the owner's Library (API clients have no manual save step).
- `voice` must be one the account may use (`/api/v1/me`); requesting an OpenAI
  voice without permission → `403 {"error": "voice"}` (loud, not a silent
  downgrade). `text` capped at 400 KB (413 over).

`GET /api/v1/jobs/<job_id>`
→ `200 {"status": "queued|running|done|stopped|error", "done": n, "total": n,
"pct": 0-100, "words": n, "error": null, "name": "slug.mp3"|null}`
- Owner-scoped (404 for others). `name` is set only once the result is in the
  Library. A `done` response with a name triggers a fresh Library pull.

## Library

`GET /api/v1/library`
→ `200 {"entries": [{"name": "r3-plan.mp3", "title": "R3 Plan", "words": 5979,
"secs": 1575, "voice": "am_michael", "size": 20231040, "duration_secs": 2528,
"mtime": 1781300000, "has_text": true}]}`
Fields come from the existing sidecars (`.title`, `.meta`, mp3_duration).

`GET /api/v1/library/<name>/audio` → `200 audio/mpeg` (existing X-Sendfile path)
`GET /api/v1/library/<name>/text` → `200 text/markdown` or 404 if no sidecar

`PUT /api/v1/library/<name>`
Multipart: `audio` (required, audio/mpeg or m4a), `text` (optional), and a
`meta` JSON part `{"title", "words", "secs", "voice"}`.
→ `201` created | `200` replaced. Server writes the file plus `.md`, `.title`,
`.meta` sidecars - an uploaded oration is indistinguishable from a saved web
one. `name` must match `[a-z0-9-]{1,60}\.(mp3|m4a)`; size capped (413 over).

`PATCH /api/v1/library/<name>` Body `{"title": "..."}` → `200`. Rename =
rewrite `.title` (same semantics as the web rename; file name never changes).

`DELETE /api/v1/library/<name>` → `204`. Deletes entry + sidecars and revokes
any share link for it. (App UI confirms loudly; there is no tombstone sync -
see Sync semantics.)

## Errors

JSON body `{"error": "<machine-key>", "detail": "<human>"}` with conventional
status codes: 400 validation, 401 auth, 404 unknown entry, 409 name conflict on
PUT with `If-None-Match: *`, 413 too large, 429 rate-limited.

## Sync semantics (client-side rules, here because both sides must agree)

- Identity: `serverName` (the filename) is the sync key; the app stores it on
  its Oration row. Audio content is immutable per name - re-upload replaces.
- **Pull**. Library and Account refresh share one retained pull on the
  connection that submitted it. A full listing is applied in one Room
  transaction. Unknown filenames insert as server-only Orations unless an
  unlinked upload on that connection has reserved the name. The listing's
  writes and pulled rename logs commit together. The pull summary is logged
  after the title pushes. These writes, rename receipts, and modification-time
  refresh writes finish before a connection change or skip their writes if
  the change wins. Only the current connection's current pull can publish
  the summary or clear its busy state.
- **Server narration**: Confirm defaults to on-device narration. A saved opt-in
  binds a voice to its offer on the current connection. Confirm refreshes
  capabilities when it enters the screen or changes connections. Only the
  latest probe on that connection can publish capabilities. Withdrawn offers
  expire even if the voice is later advertised again. The coordinator validates
  the selection before admitting the request and again before its POST can
  begin. A newer accepted request supersedes its predecessor.
  Progress and terminal results are keyed to the accepted request ID, including
  when Confirm is recreated. A matching-epoch `401` fails that connection's
  active request regardless of which sync operation received it. After a named
  `done`, the request waits for any earlier reconciliation and then joins or
  starts a fresh pull on the submitting connection if it still owns the request.
  The fresh pull publishes the saved Oration through the Library flow. A
  non-auth pull failure completes narration with a sync warning.
- **Download**: the user taps a server-only Oration. The client admits by local
  ID and creation time and uses the current Room filename and byte estimate.
  A stale identity is rejected before staging or requesting the file, even when
  the replacement uses the same filename. A matching downloaded server entry
  succeeds without a transfer or another downloaded log. Same-session requests
  for the same active Oration share staging under `filesDir/sync-staging/`,
  progress, and result. A replacement has its own reservation. Publication
  validates the current row, server target, removal generation, and caller
  validity before committing audio, its actual byte count, and the downloaded log.
- **Push**: The Library offers explicit upload for a connected account and a
  downloaded COMPLETE/STOPPED Oration without `serverName`. The coordinator
  admits uploads by ID and expected creation time, using the title and metadata
  from the current Room row. Same-session requests for the same in-flight
  Oration share one transfer through its library refresh. Reconciliation
  skips new rows for reserved names while the upload is unlinked.
- **Upload names and linking**: upload with `If-None-Match: *` and retry on
  `409` using `<slug>-<6 chars of id>`. At completion, the current session
  can link only the same, still-unlinked Oration outside active deletion. The
  link and one uploaded log commit together, ordered with account changes and
  preserving `updatedAt`.
- **Renames**. A differing remote title wins when its modification time
  exceeds the stored server modification time and is at least the local
  `updatedAt` after conversion from seconds to milliseconds. The pull updates
  `title`, `updatedAt`, and `serverMtime` with one local `"renamed"` log entry.
  Otherwise the client plans a title push. Before PATCH and again on receipt
  it checks ID, creation time, filename, title, `updatedAt`, and the stored
  `serverMtime`, and skips an Oration being deleted. A matching receipt records
  the listing's `mtime` as the baseline for refresh. A successful PATCH counts
  in the summary even if its receipt was skipped.
- **Modification-time refresh**. After a successful title PATCH or upload,
  a fresh listing updates only `serverMtime` for current rows with matching
  filenames and titles. It preserves the playhead, audio facts, and
  `updatedAt`. A transient failure leaves an already committed upload link
  and success intact. A matching `401` still expires the connection.
- **Client transport and polling**: dynamic URL path segments (`jobId`,
  `name`) are RFC 3986 percent-encoded cleanly, rejecting blank or path
  traversal values. Error streams are always drained and closed; HTTP `401`
  maps to a typed session-expiry error that cancels the matching session epoch
  and clears stale credentials without disturbing a newer login. File
  downloads verify temp-to-final renames, unlink leftover `.tmp` files in
  `finally`, treat optional `/text` `404` as absent source, apply configurable
  timeouts, and close active sockets promptly on coroutine cancellation. Server
  narration polling (`ServerNarrationState`) runs on the retained coordinator
  scope (`POST /api/v1/narrate`, `GET /api/v1/jobs/<id>`), surfacing errors on
  `"stopped"`, `"error"` (even when `error == null`), `"done"` with null `name`,
  unrecognized statuses, `404`/`401`, or bounded consecutive transient poll
  failures.
- Deletes do **not** propagate automatically in v1 - deleting locally keeps the
  server copy and vice versa. Explicit "delete on server too" affordance
  instead. Simplest honest semantics; revisit only with real pain.
- Playhead position does not sync in v1 (candidate for v1.1 via a
  `PATCH .../meta` extension).

## Versioning

Breaking changes bump the path (`/api/v2/`). The app sends
`User-Agent: sotto-android/<version> (<flavor>)`; the server may log it,
never branches on it.
