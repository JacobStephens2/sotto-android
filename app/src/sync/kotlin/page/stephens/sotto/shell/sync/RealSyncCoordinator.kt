package page.stephens.sotto.shell.sync

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import page.stephens.sotto.engine.narrate.NarrationFacts
import page.stephens.sotto.engine.store.JobLog
import page.stephens.sotto.engine.store.DownloadPreparation
import page.stephens.sotto.engine.store.DownloadPublication
import page.stephens.sotto.engine.store.OrationEntity
import page.stephens.sotto.engine.store.OrationIdentity
import page.stephens.sotto.engine.store.OrationPublication
import page.stephens.sotto.engine.store.SottoDatabase
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

internal class RealSyncCoordinator(
    private val db: SottoDatabase,
    private val filesDir: File,
    private val api: RemoteServer,
    private val credentials: CredentialStore,
    private val narrationFacts: StateFlow<NarrationFacts>,
    private val publication: OrationPublication,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val pollIntervalMs: Long = 2_500L,
    private val maxPollFailures: Int = 5,
) : SyncCoordinator {

    private class Session(
        val epoch: Long,
        val connectionId: SyncConnectionId,
        val serverUrl: String,
        val email: String,
        val token: String,
        val job: CompletableJob,
        val scope: CoroutineScope,
    ) {
        var account: ServerAccount? = null
        var latestAccountProbe = 0L
    }

    private class InFlightSync {
        val result = CompletableDeferred<Result<String>>()
        lateinit var job: Job
    }

    private class NarrationRequest(val session: Session, val id: String) {
        lateinit var job: Job
    }

    private class ActiveDownload(
        val job: Job,
        val deferred: Deferred<Result<Unit>>,
        var pct: Int = 0,
    )

    private data class ActiveUpload(
        val epoch: Long,
        val identity: OrationIdentity,
        val job: Job,
        val candidateNames: Set<String>,
        val deferred: Deferred<Result<String>>,
        var localCommitted: Boolean = false,
    )

    private data class RenamePush(
        val orationId: String,
        val serverName: String,
        val title: String,
        val previousMtime: Long,
    )

    private val coordinatorJob = SupervisorJob()
    private val scope = CoroutineScope(coordinatorJob + ioDispatcher)
    private val coordinatorLock = Any()
    private val authMutex = Mutex()
    private val credentialMutex = Mutex()
    private val initDone = CompletableDeferred<Unit>()

    private var nextEpoch = 0L
    private var touchedAuth = false
    private var currentSession: Session? = null
    private var activeConnectJob: Job? = null
    private var activeSync: InFlightSync? = null
    private val serverNarration = ServerNarration()
    private val activeDownloads = mutableMapOf<OrationIdentity, ActiveDownload>()
    private val activeUploads = mutableMapOf<String, ActiveUpload>()

    private val _state = MutableStateFlow(SyncState())
    override val state: StateFlow<SyncState> = _state.asStateFlow()

    init {
        scope.launch {
            try {
                sweepAbandonedStaging()
                credentialMutex.withLock {
                    if (!touchedAuth) {
                        val stored = runCatching { credentials.load() }.getOrNull()
                        if (stored != null) {
                            installSessionLocked(stored.serverUrl, stored.email, stored.token)
                        } else {
                            _state.update { it.copy(initialized = true) }
                        }
                    } else {
                        _state.update { it.copy(initialized = true) }
                    }
                }
            } finally {
                initDone.complete(Unit)
            }
        }
        scope.launch {
            narrationFacts
                .map { it.deletingIds }
                .distinctUntilChanged()
                .collect { deleting -> cancelTransfersForDeleted(deleting) }
        }
    }

    override suspend fun awaitInitialized() {
        initDone.await()
    }

    override suspend fun connect(serverUrl: String, email: String, password: String): Result<String> {
        initDone.await()
        val retained = scope.async {
            authMutex.withLock {
                val job = coroutineContext[Job]
                synchronized(coordinatorLock) { activeConnectJob = job }
                _state.update { it.copy(authBusy = true) }
                try {
                    val cleanEmail = email.trim()
                    require(cleanEmail.isNotBlank()) { "Email is required" }
                    val normalizedServer = normalizeServerUrl(serverUrl)
                    val token = api.requestToken(normalizedServer, cleanEmail, password, CLIENT_LABEL)

                    val previousSession: Session?
                    credentialMutex.withLock {
                        touchedAuth = true
                        credentials.save(SyncCredentials(normalizedServer, cleanEmail, token))
                        previousSession = installSessionLocked(normalizedServer, cleanEmail, token)
                    }
                    previousSession?.job?.cancelAndJoin()
                    runCatching { JobLog(db.joblog(), clock).log("sync-connect", cleanEmail) }
                    Result.success("Connected as $cleanEmail")
                } catch (c: CancellationException) {
                    _state.update { it.copy(authBusy = false) }
                    throw c
                } catch (t: Throwable) {
                    val msg = "Could not connect: ${t.message}"
                    _state.update { it.copy(authBusy = false, authStatus = msg) }
                    Result.failure(t)
                } finally {
                    synchronized(coordinatorLock) {
                        if (activeConnectJob === job) activeConnectJob = null
                    }
                }
            }
        }
        return retained.await()
    }

    override suspend fun disconnect(): String {
        initDone.await()
        val retained = scope.async {
            synchronized(coordinatorLock) { activeConnectJob?.cancel() }
            authMutex.withLock {
                val oldSession: Session?
                credentialMutex.withLock {
                    touchedAuth = true
                    oldSession = clearSessionLocked(
                        authBusy = true,
                        authStatus = _state.value.authStatus,
                        narrationState = ServerNarrationState.Idle,
                    )
                    credentials.clear()
                }
                oldSession?.job?.cancelAndJoin()
                runCatching { JobLog(db.joblog(), clock).log("sync-disconnect", "") }
                _state.update {
                    it.copy(
                        authBusy = false,
                        authStatus = "Disconnected.",
                        accountSyncStatus = null,
                        serverNarration = ServerNarrationState.Idle,
                    )
                }
                "Disconnected."
            }
        }
        return retained.await()
    }

    override suspend fun syncNow(): Result<String> {
        initDone.await()
        val flight = synchronized(coordinatorLock) {
            val session = currentSession
                ?: return Result.failure(IllegalStateException("Not connected"))
            reserveReconciliationLocked(session)
        }
        flight.job.start()
        return flight.result.await()
    }

    private fun reserveReconciliationLocked(session: Session): InFlightSync {
        activeSync?.let { return it }
        val flight = InFlightSync()
        flight.job = session.scope.launch(start = CoroutineStart.LAZY) {
            finishReconciliation(flight, runReconciliation(session))
        }
        activeSync = flight
        _state.update { it.copy(syncingLibrary = true) }
        flight.job.invokeOnCompletion { error ->
            if (error != null) finishReconciliation(flight, Result.failure(error))
        }
        return flight
    }

    private fun finishReconciliation(flight: InFlightSync, result: Result<String>) {
        synchronized(coordinatorLock) {
            if (activeSync === flight) {
                activeSync = null
                _state.update { it.copy(syncingLibrary = false) }
            }
        }
        flight.result.complete(result)
    }

    override suspend fun download(identity: OrationIdentity): Result<Unit> {
        initDone.await()
        val entry = synchronized(coordinatorLock) {
            val session = currentSession
                ?: return Result.failure(IllegalStateException("Not connected"))
            if (identity.id in narrationFacts.value.deletingIds) {
                return Result.failure(CancellationException("Oration is being deleted"))
            }
            activeDownloads[identity]?.takeIf { it.deferred.isActive && !it.job.isCancelled }
                ?: reserveDownloadLocked(session, identity)
        }
        // Preparation can wait for rollback under the publication monitor.
        entry.job.start()
        return entry.deferred.await()
    }

    private fun reserveDownloadLocked(session: Session, identity: OrationIdentity): ActiveDownload {
        val result = CompletableDeferred<Result<Unit>>()
        val job = session.scope.launch(start = CoroutineStart.LAZY) {
            result.complete(runDownload(session, identity))
        }
        val entry = ActiveDownload(job, result)
        activeDownloads[identity] = entry
        publishTransferStateLocked()
        job.invokeOnCompletion { err ->
            synchronized(coordinatorLock) {
                if (activeDownloads[identity] === entry) {
                    activeDownloads.remove(identity)
                    publishTransferStateLocked()
                }
            }
            if (!result.isCompleted) {
                result.complete(Result.failure(err ?: CancellationException("Download cancelled")))
            }
        }
        return entry
    }

    override suspend fun upload(orationId: String, expectedCreatedAt: Long): Result<String> {
        initDone.await()
        val session = synchronized(coordinatorLock) { currentSession }
            ?: return Result.failure(IllegalStateException("Not connected"))
        val requested = OrationIdentity(orationId, expectedCreatedAt)
        val admission = try {
            withContext(ioDispatcher) {
                // Order admission after any preceding upload's link commit.
                val reservation = db.runInTransaction<Result<ActiveUpload>> {
                    val oration = db.orations().byId(orationId)
                    synchronized(coordinatorLock) {
                        if (currentSession?.epoch != session.epoch) {
                            return@runInTransaction Result.failure(CancellationException("Sync session superseded"))
                        }
                        if (orationId in narrationFacts.value.deletingIds) {
                            return@runInTransaction Result.failure(CancellationException("Oration is being deleted"))
                        }
                        if (oration == null || !requested.matches(oration)) {
                            return@runInTransaction Result.failure(IllegalArgumentException("Oration missing or replaced"))
                        }
                        val existing = activeUploads[orationId]?.takeIf { it.deferred.isActive }
                        if (existing != null) {
                            return@runInTransaction if (existing.identity == requested) {
                                Result.success(existing)
                            } else {
                                Result.failure(IllegalStateException("Previous upload for this Oration ID is still finishing"))
                            }
                        }
                        if (!oration.isEligibleForUpload()) {
                            return@runInTransaction Result.failure(IllegalArgumentException("Oration is not eligible for upload"))
                        }
                        Result.success(reserveUploadLocked(session, oration))
                    }
                }
                // Start outside Room and the lock, before returning to the caller's context.
                reservation.onSuccess { it.job.start() }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            return Result.failure(e)
        }
        return admission.getOrElse { return Result.failure(it) }.deferred.await()
    }

    private fun reserveUploadLocked(session: Session, oration: OrationEntity): ActiveUpload {
        val slug = slugifyTitle(oration.title)
        val primaryName = "$slug.aac"
        val altName = "$slug-${oration.id.take(6)}.aac"
        val result = CompletableDeferred<Result<String>>()
        val job = session.scope.launch(start = CoroutineStart.LAZY) {
            result.complete(runUpload(session, oration, primaryName, altName))
        }
        val identity = OrationIdentity(oration.id, oration.createdAt)
        val entry = ActiveUpload(session.epoch, identity, job, setOf(primaryName, altName), result)
        activeUploads[oration.id] = entry
        publishTransferStateLocked()
        job.invokeOnCompletion { err ->
            synchronized(coordinatorLock) {
                if (activeUploads[oration.id] === entry) {
                    activeUploads.remove(oration.id)
                    publishTransferStateLocked()
                }
            }
            if (!result.isCompleted) {
                result.complete(Result.failure(err ?: CancellationException("Upload cancelled")))
            }
        }
        return entry
    }

    override suspend fun refreshAccount(force: Boolean): Result<ServerAccount> = serverNarration.refreshAccount(force)

    override fun narrateOnServer(
        text: String,
        title: String,
        selection: ServerNarrationSelection,
    ): ServerNarrationAdmission = serverNarration.submit(text, title, selection)

    override fun acknowledgeServerNarration(requestId: String): Boolean = serverNarration.acknowledge(requestId)

    override fun shutdown(): Deferred<Unit> {
        coordinatorJob.cancel()
        val done = CompletableDeferred<Unit>()
        coordinatorJob.invokeOnCompletion { done.complete(Unit) }
        return done
    }

    // --- Execution paths --------------------------------------------------

    private suspend fun runReconciliation(session: Session): Result<String> {
        checkSessionActive(session)
        try {
            val entries = api.library(session.serverUrl, session.token)
            val dao = db.orations()
            val pendingPushes = mutableListOf<RenamePush>()
            var newCount = 0
            var renamedLocal = 0
            var renamedRemote = 0

            db.runInTransaction {
                checkSessionActive(session)
                val activeUploadTargets = synchronized(coordinatorLock) {
                    activeUploads.values
                        .filter { it.epoch == session.epoch && !it.localCommitted }
                        .flatMap { it.candidateNames }
                        .toSet()
                }
                for (e in entries) {
                    val row = dao.byServerName(e.name)
                    if (row == null) {
                        if (e.name in activeUploadTargets) continue
                        dao.insert(
                            OrationEntity(
                                id = idGenerator(),
                                title = e.title,
                                status = "COMPLETE",
                                voiceId = e.voice ?: "af_heart",
                                words = e.words ?: 0,
                                chunksTotal = null,
                                audioBytes = e.size,
                                audioDurationMs = (e.durationSecs ?: 0) * 1000,
                                narratedMs = (e.secs ?: 0) * 1000,
                                createdAt = e.mtime * 1000,
                                updatedAt = e.mtime * 1000,
                                serverName = e.name,
                                serverMtime = e.mtime,
                                downloaded = false,
                            ),
                        )
                        newCount++
                    } else if (e.title != row.title) {
                        if (e.mtime > (row.serverMtime ?: 0) && e.mtime * 1000 >= row.updatedAt) {
                            dao.rename(row.id, e.title, e.mtime * 1000)
                            dao.markSynced(row.id, e.name, e.mtime)
                            JobLog(db.joblog(), clock).log("renamed", e.title, row.id, "server")
                            renamedLocal++
                        } else {
                            pendingPushes.add(RenamePush(row.id, e.name, row.title, e.mtime))
                        }
                    } else {
                        dao.markSynced(row.id, e.name, e.mtime)
                    }
                }
            }

            for (push in pendingPushes) {
                checkSessionActive(session)
                api.rename(session.serverUrl, session.token, push.serverName, push.title)
                dao.markSynced(push.orationId, push.serverName, push.previousMtime)
                renamedRemote++
            }

            if (renamedRemote > 0) {
                refreshServerMtimesBestEffort(session)
            }

            JobLog(db.joblog(), clock).log(
                "sync-pull",
                "",
                detail = "$newCount new, $renamedLocal/$renamedRemote renames",
            )
            val summary =
                "Synced: $newCount new from server, $renamedLocal renamed here, $renamedRemote renamed there"
            updateStateIfSessionActive(session) { it.copy(accountSyncStatus = summary) }
            return Result.success(summary)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t is UnauthorizedApiException) {
                expireSessionIfEpochMatches(session.epoch)
            }
            val msg = "Sync failed: ${t.message}"
            if (t !is UnauthorizedApiException) {
                updateStateIfSessionActive(session) { it.copy(accountSyncStatus = msg) }
                runCatching { JobLog(db.joblog(), clock).log("error", "sync", detail = t.message ?: t.toString()) }
            }
            return Result.failure(t)
        }
    }

    private suspend fun refreshServerMtimesBestEffort(session: Session) {
        try {
            val entries = api.library(session.serverUrl, session.token)
            val dao = db.orations()
            db.runInTransaction {
                checkSessionActive(session)
                for (e in entries) {
                    val row = dao.byServerName(e.name) ?: continue
                    if (row.title == e.title) {
                        dao.markSynced(row.id, e.name, e.mtime)
                    }
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (u: UnauthorizedApiException) {
            expireSessionIfEpochMatches(session.epoch)
        } catch (_: Throwable) {
            // Follow-up refresh after an already-completed push/upload is strictly best-effort.
        }
    }

    private suspend fun runDownload(session: Session, identity: OrationIdentity): Result<Unit> {
        val transferJob = checkNotNull(coroutineContext[Job])
        fun valid(): Boolean = synchronized(coordinatorLock) {
            transferJob.isActive && currentSession?.epoch == session.epoch &&
                identity.id !in narrationFacts.value.deletingIds
        }
        var stagingDir: File? = null
        var failureTitle = identity.id
        return try {
            val prepared = publication.prepareDownload(identity)
            if (!valid()) throw CancellationException("Download invalidated during preparation")
            val transfer = when (prepared) {
                is DownloadPreparation.Ready -> prepared
                DownloadPreparation.AlreadyAvailable -> return Result.success(Unit)
                DownloadPreparation.NotServerEntry -> return Result.failure(IllegalArgumentException("not a server entry"))
                is DownloadPreparation.Rejected -> throw CancellationException("Download rejected: ${prepared.reason}")
                is DownloadPreparation.StorageFailure -> throw prepared.cause
            }
            failureTitle = transfer.title
            stagingDir = File(filesDir, "$STAGING_DIR_NAME/${identity.id}-${idGenerator()}")
            val total = transfer.audioBytes.coerceAtLeast(1L)
            val stagedAudio = File(stagingDir, "audio.aac")
            val stagedText = File(stagingDir, "source.md")

            if (!valid()) throw CancellationException("Download invalidated before audio transfer")
            api.downloadAudio(session.serverUrl, session.token, transfer.serverName, stagedAudio) { read ->
                val pct = ((read * 100) / total).toInt().coerceIn(0, 100)
                synchronized(coordinatorLock) {
                    val entry = activeDownloads[identity]
                    if (entry?.job === transferJob && transferJob.isActive && entry.pct != pct) {
                        entry.pct = pct
                        publishTransferStateLocked()
                    }
                }
            }
            if (!valid()) throw CancellationException("Download invalidated before source transfer")
            val hasText = api.downloadText(session.serverUrl, session.token, transfer.serverName, stagedText)

            val result = publication.publishDownload(transfer.attempt, stagedAudio, stagedText.takeIf { hasText }, ::valid)
            when (result) {
                DownloadPublication.Published, DownloadPublication.AlreadyAvailable -> Result.success(Unit)
                is DownloadPublication.Rejected -> throw CancellationException("Download rejected: ${result.reason}")
                is DownloadPublication.StorageFailure -> throw result.cause
            }
        } catch (t: Throwable) {
            if (t is UnauthorizedApiException) {
                expireSessionIfEpochMatches(session.epoch)
            } else if (t !is CancellationException) {
                runCatching { JobLog(db.joblog(), clock).log("error", failureTitle, identity.id, "download: $t") }
            }
            if (t is CancellationException) throw t
            Result.failure(t)
        } finally {
            runCatching { stagingDir?.deleteRecursively() }
        }
    }

    private suspend fun runUpload(
        session: Session,
        oration: OrationEntity,
        primaryName: String,
        altName: String,
    ): Result<String> {
        val audio = File(filesDir, "orations/${oration.id}/audio.aac")
        if (!audio.exists()) {
            return Result.failure(IllegalArgumentException("no audio to upload"))
        }
        return try {
            val text = File(filesDir, "orations/${oration.id}/source.md").takeIf { it.exists() }
            val meta = JSONObject()
                .put("title", oration.title)
                .put("words", oration.words)
                .put("secs", oration.narratedMs / 1000)
                .put("voice", oration.voiceId)
                .put("duration_secs", audio.length() * 8 / 64_000)
                .toString()

            val finalName = try {
                api.upload(session.serverUrl, session.token, primaryName, audio, text, meta, ifNoneMatch = true)
                primaryName
            } catch (e: ApiException) {
                if (e.code != 409) throw e
                api.upload(session.serverUrl, session.token, altName, audio, text, meta, ifNoneMatch = false)
                altName
            }

            linkUploadedOration(session, oration, finalName)

            // Mark candidate target names committed so follow-up refresh matches the updated row
            // while keeping the upload in activeUploads until refresh finishes.
            synchronized(coordinatorLock) {
                activeUploads[oration.id]?.takeIf { it.epoch == session.epoch }?.localCommitted = true
            }
            refreshServerMtimesBestEffort(session)
            Result.success("Uploaded as $finalName")
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t is UnauthorizedApiException) {
                expireSessionIfEpochMatches(session.epoch)
            } else {
                runCatching { JobLog(db.joblog(), clock).log("error", oration.title, oration.id, "upload: $t") }
            }
            Result.failure(t)
        }
    }

    private suspend fun linkUploadedOration(session: Session, oration: OrationEntity, name: String) {
        val completedAt = clock()
        val commit = Any()
        try {
            db.withTransaction {
                // Account changes stay outside the link commit, including the end of the Room transaction.
                credentialMutex.lock(commit)
                checkSessionActive(session)
                if (oration.id in narrationFacts.value.deletingIds) {
                    throw CancellationException("Oration deleted during upload")
                }
                val linked = db.orations().linkUpload(oration.id, oration.createdAt, name, completedAt / 1000)
                if (linked == 0) {
                    throw CancellationException("Oration missing, replaced, or already linked after upload")
                }
                JobLog(db.joblog()) { completedAt }.log("uploaded", oration.title, oration.id, name)
                coroutineContext.ensureActive()
                if (oration.id in narrationFacts.value.deletingIds) {
                    throw CancellationException("Oration deleted during upload")
                }
            }
        } finally {
            if (credentialMutex.holdsLock(commit)) credentialMutex.unlock(commit)
        }
    }

    private inner class ServerNarration {
        private var active: NarrationRequest? = null

        suspend fun refreshAccount(force: Boolean): Result<ServerAccount> {
            initDone.await()
            val (session, probe) = synchronized(coordinatorLock) {
                val current = currentSession
                    ?: return Result.failure(IllegalStateException("Not connected"))
                if (!force) current.account?.let { return Result.success(it) }
                current to ++current.latestAccountProbe
            }
            return session.scope.async {
                try {
                    val account = api.account(session.serverUrl, session.token)
                    synchronized(coordinatorLock) {
                        if (currentSession === session && probe == session.latestAccountProbe) {
                            session.account = account
                            val offer = account.takeIf { it.mayOpenai && it.openaiVoices.isNotEmpty() }
                                ?.let {
                                    ServerNarrationOffer.fromVoices(
                                        session.connectionId, it.openaiVoices, _state.value.serverNarrationOffer,
                                    )
                                }
                            _state.update { it.copy(serverNarrationOffer = offer) }
                        }
                    }
                    Result.success(account)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (t is UnauthorizedApiException) expireSessionIfEpochMatches(session.epoch)
                    Result.failure(t)
                }
            }.await()
        }

        fun submit(text: String, title: String, selection: ServerNarrationSelection): ServerNarrationAdmission {
            val (request, previous) = synchronized(coordinatorLock) {
                val session = currentSession
                if (session == null || !session.job.isActive || !isEligibleLocked(selection)) {
                    return ServerNarrationAdmission.Rejected(SERVER_SELECTION_UNAVAILABLE)
                }
                val reserved = NarrationRequest(session, idGenerator())
                reserved.job = session.scope.launch(start = CoroutineStart.LAZY) {
                    run(reserved, text, title, selection)
                }
                val superseded = active
                active = reserved
                _state.update { it.copy(serverNarration = ServerNarrationState.Progress(reserved.id, 0)) }
                reserved.job.invokeOnCompletion {
                    synchronized(coordinatorLock) {
                        if (active === reserved) active = null
                    }
                }
                reserved to superseded
            }
            previous?.job?.cancel(CancellationException("Replaced by newer server narration request"))
            request.job.start()
            return ServerNarrationAdmission.Accepted(request.id)
        }

        fun acknowledge(requestId: String): Boolean = synchronized(coordinatorLock) {
            val current = _state.value.serverNarration
            if (current.requestIdOrNull != requestId || current is ServerNarrationState.Progress) {
                return@synchronized false
            }
            _state.update { it.copy(serverNarration = ServerNarrationState.Idle) }
            true
        }

        fun invalidateLocked() {
            active = null
        }

        fun expiryOutcomeLocked(): ServerNarrationState {
            val current = _state.value.serverNarration
            return if (current is ServerNarrationState.Progress && current.requestId == active?.id) {
                ServerNarrationState.Failed(current.requestId, SESSION_EXPIRED_MESSAGE)
            } else {
                current
            }
        }

        private fun isEligibleLocked(selection: ServerNarrationSelection): Boolean =
            _state.value.serverNarrationOffer?.accepts(selection) == true

        private fun ownsLocked(request: NarrationRequest): Boolean =
            currentSession === request.session && active === request && request.job.isActive

        private fun publish(request: NarrationRequest, outcome: ServerNarrationState): Boolean =
            synchronized(coordinatorLock) {
                if (!ownsLocked(request)) return@synchronized false
                _state.update { it.copy(serverNarration = outcome) }
                true
            }

        private suspend fun reconcileResult(request: NarrationRequest, name: String) {
            val earlier = synchronized(coordinatorLock) {
                if (!ownsLocked(request)) return
                activeSync
            }
            earlier?.result?.await()
            val fresh = synchronized(coordinatorLock) {
                if (!ownsLocked(request)) return
                reserveReconciliationLocked(request.session)
            }
            fresh.job.start()
            val error = fresh.result.await().exceptionOrNull()
            publish(request, ServerNarrationState.Completed(request.id, name, error?.let { it.message ?: it.toString() }))
        }

        private suspend fun run(
            request: NarrationRequest,
            text: String,
            title: String,
            selection: ServerNarrationSelection,
        ) {
            val session = request.session
            val voice = selection.voice

            fun fail(message: String) {
                if (publish(request, ServerNarrationState.Failed(request.id, message))) {
                    runCatching { JobLog(db.joblog(), clock).log("error", title, detail = "server-narrate: $message") }
                }
            }

            try {
                // Claim the POST against supersession before releasing the lock for network I/O.
                val eligible = synchronized(coordinatorLock) {
                    if (!ownsLocked(request)) return
                    isEligibleLocked(selection)
                }
                if (!eligible) {
                    fail(SERVER_SELECTION_UNAVAILABLE)
                    return
                }
                val jobId = api.narrate(session.serverUrl, session.token, text, voice, title)
                runCatching { JobLog(db.joblog(), clock).log("server-narrate", title, detail = "voice=$voice job=$jobId") }

                var consecutiveFailures = 0
                while (coroutineContext.isActive) {
                    delay(pollIntervalMs)
                    val job = try {
                        api.jobStatus(session.serverUrl, session.token, jobId)
                    } catch (err: Throwable) {
                        when {
                            err is CancellationException || err is UnauthorizedApiException -> throw err
                            err is ApiException && err.code == 404 -> {
                                fail("Server narration no longer exists (404)")
                                return
                            }
                        }
                        consecutiveFailures++
                        if (consecutiveFailures >= maxPollFailures) {
                            fail("Could not reach server (${err.message ?: "poll error"})")
                            return
                        }
                        continue
                    }

                    consecutiveFailures = 0
                    when {
                        job.status == "stopped" -> {
                            fail(job.error ?: "Server narration stopped")
                            return
                        }
                        job.status == "error" || job.error != null -> {
                            fail(job.error ?: "Server narration failed")
                            return
                        }
                        job.status == "done" -> {
                            val name = job.name?.takeIf { it.isNotBlank() }
                            if (name == null) {
                                fail("Server narration finished without a library entry")
                            } else {
                                reconcileResult(request, name)
                            }
                            return
                        }
                        job.status == "queued" || job.status == "running" -> {
                            publish(request, ServerNarrationState.Progress(request.id, job.pct.coerceIn(0, 100)))
                        }
                        else -> {
                            fail("Unexpected server narration status: ${job.status}")
                            return
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (u: UnauthorizedApiException) {
                expireSessionIfEpochMatches(session.epoch)
            } catch (t: Throwable) {
                fail(t.message ?: "could not submit")
            }
        }
    }

    // --- Session & staging housekeeping ----------------------------------

    private inline fun updateStateIfSessionActive(
        session: Session,
        crossinline transform: (SyncState) -> SyncState,
    ) {
        synchronized(coordinatorLock) {
            if (currentSession?.epoch == session.epoch) {
                _state.update { transform(it) }
            }
        }
    }

    private fun installSessionLocked(serverUrl: String, email: String, token: String): Session? =
        synchronized(coordinatorLock) {
            val old = currentSession
            val epoch = ++nextEpoch
            val sJob = SupervisorJob(coordinatorJob)
            val sScope = CoroutineScope(sJob + ioDispatcher)
            val connectionId = SyncConnectionId(UUID.randomUUID().toString())
            currentSession = Session(epoch, connectionId, serverUrl, email, token, sJob, sScope)
            activeSync = null
            serverNarration.invalidateLocked()
            activeDownloads.clear()
            activeUploads.clear()
            _state.value = SyncState(
                initialized = true, accountEmail = email, serverUrl = serverUrl, connectionId = connectionId,
            )
            old
        }

    private fun clearSessionLocked(
        authBusy: Boolean,
        authStatus: String?,
        narrationState: ServerNarrationState,
    ): Session? = synchronized(coordinatorLock) {
        val old = currentSession
        currentSession = null
        activeSync = null
        serverNarration.invalidateLocked()
        activeDownloads.clear()
        activeUploads.clear()
        _state.update { cur ->
            SyncState(
                initialized = cur.initialized,
                authBusy = authBusy,
                authStatus = authStatus,
                serverNarration = narrationState,
            )
        }
        old
    }

    private suspend fun expireSessionIfEpochMatches(failedEpoch: Long) {
        withContext(NonCancellable) {
            val expired: Session? = credentialMutex.withLock {
                val matched = synchronized(coordinatorLock) {
                    val cur = currentSession
                    if (cur == null || cur.epoch != failedEpoch) return@synchronized null
                    clearSessionLocked(
                        authBusy = false,
                        authStatus = SESSION_EXPIRED_MESSAGE,
                        narrationState = serverNarration.expiryOutcomeLocked(),
                    )
                }
                if (matched != null) {
                    credentials.clear()
                }
                matched
            }
            if (expired != null) {
                expired.job.cancel()
                runCatching { JobLog(db.joblog(), clock).log("error", "sync", detail = "401 unauthorized") }
            }
        }
    }

    private fun cancelTransfersForDeleted(deletingIds: Set<String>) {
        if (deletingIds.isEmpty()) return
        val jobsToCancel = synchronized(coordinatorLock) {
            buildList {
                for ((identity, download) in activeDownloads) {
                    if (identity.id in deletingIds) add(download.job)
                }
                for (id in deletingIds) {
                    activeUploads[id]?.job?.let { add(it) }
                }
            }
        }
        jobsToCancel.forEach { it.cancel(CancellationException("Oration deleted")) }
    }

    private fun checkSessionActive(session: Session) {
        val active = synchronized(coordinatorLock) { currentSession?.epoch == session.epoch }
        if (!active) throw CancellationException("Sync session superseded")
    }

    private fun publishTransferStateLocked() {
        val downloadsSnapshot = activeDownloads.mapValues { it.value.pct }
        val uploadsSnapshot = activeUploads.values.mapTo(mutableSetOf()) { it.identity }
        _state.update { it.copy(activeDownloads = downloadsSnapshot, activeUploads = uploadsSnapshot) }
    }

    private fun sweepAbandonedStaging() {
        val stagingRoot = File(filesDir, STAGING_DIR_NAME)
        if (!stagingRoot.isDirectory) return
        stagingRoot.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    companion object {
        private const val CLIENT_LABEL = "sotto-android"
        private const val STAGING_DIR_NAME = "sync-staging"
        private const val SESSION_EXPIRED_MESSAGE = "Session expired - reconnect your account."
        private const val SERVER_SELECTION_UNAVAILABLE = "This server voice is no longer available. Choose how to narrate again."

        private fun normalizeServerUrl(raw: String): String {
            val trimmed = raw.trim().ifBlank { EncryptedCredentialStore.DEFAULT_SERVER }
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }

        private fun slugifyTitle(title: String): String =
            title.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(50)
                .ifBlank { "oration" }
    }
}
