package page.stephens.sotto.shell.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import page.stephens.sotto.engine.narrate.NarrationFacts
import page.stephens.sotto.engine.store.OrationPublication
import page.stephens.sotto.engine.store.DurableSourcePublisher
import page.stephens.sotto.engine.store.DurableStagedFilePublisher
import page.stephens.sotto.engine.store.StagedFilePublisher
import page.stephens.sotto.engine.store.OrationEntity
import page.stephens.sotto.engine.store.OrationIdentity
import page.stephens.sotto.engine.store.SottoDatabase
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class SyncCoordinatorTest {

    private lateinit var db: SottoDatabase
    private lateinit var filesDir: File
    private lateinit var narrationFacts: MutableStateFlow<NarrationFacts>
    private lateinit var store: InMemoryCredentialStore
    private lateinit var server: FakeRemoteServer
    private val coordinators = mutableListOf<SyncCoordinator>()
    private var nowMs = 1_000_000L
    private val nextId = AtomicInteger(1)
    private lateinit var publication: OrationPublication

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            SottoDatabase::class.java,
        ).allowMainThreadQueries().build()
        filesDir = Files.createTempDirectory("sotto-sync-coord").toFile()
        publication = OrationPublication(db, File(filesDir, "orations"))
        narrationFacts = MutableStateFlow(NarrationFacts())
        store = InMemoryCredentialStore()
        server = FakeRemoteServer()
    }

    @After
    fun tearDown() {
        runBlocking {
            coordinators.forEach { it.shutdown().await() }
            coordinators.clear()
            db.close()
            filesDir.deleteRecursively()
        }
    }

    private fun buildCoordinator(
        pollIntervalMs: Long = 5L,
        maxPollFailures: Int = 3,
        clock: () -> Long = { nowMs },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): SyncCoordinator = RealSyncCoordinator(
        db = db,
        filesDir = filesDir,
        api = server,
        credentials = store,
        narrationFacts = narrationFacts,
        publication = publication,
        ioDispatcher = ioDispatcher,
        clock = clock,
        idGenerator = { "id-${nextId.getAndIncrement()}" },
        pollIntervalMs = pollIntervalMs,
        maxPollFailures = maxPollFailures,
    ).also { coordinators.add(it) }

    private fun SyncCoordinator.serverSelection(voice: String = "onyx"): ServerNarrationSelection =
        checkNotNull(state.value.serverNarrationOffer?.selectionFor(voice))

    private fun SyncCoordinator.submitNarration(text: String, title: String): String =
        (narrateOnServer(text, title, serverSelection()) as ServerNarrationAdmission.Accepted).requestId

    @Test
    fun `startup sweeps abandoned staging directories and loads saved credentials`() = runBlocking {
        val abandoned = File(filesDir, "sync-staging/old-attempt").apply { mkdirs() }
        File(abandoned, "audio.aac").writeText("partial")
        val keptOration = File(filesDir, "orations/existing").apply { mkdirs() }
        File(keptOration, "audio.aac").writeText("real")
        store.save(SyncCredentials("https://example.test", "saved@example.com", "tok-saved"))

        val coord = buildCoordinator()
        coord.awaitInitialized()

        assertFalse(abandoned.exists())
        assertTrue(File(keptOration, "audio.aac").exists())
        assertTrue(coord.state.value.initialized)
        assertEquals("saved@example.com", coord.state.value.accountEmail)
        assertEquals("https://example.test", coord.state.value.serverUrl)
    }

    @Test
    fun `connect normalizes URL and disconnect cancels active transfers off-main`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()

        val res = coord.connect("sotto.local:8080", " user@example.com ", "pw")
        assertTrue(res.isSuccess)
        assertEquals("https://sotto.local:8080", coord.state.value.serverUrl)
        assertEquals("user@example.com", coord.state.value.accountEmail)
        assertEquals("tok-user@example.com", store.load()?.token)

        val row = OrationEntity(
            id = "dl-disconnect",
            title = "Long Read",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 10,
            chunksTotal = null,
            audioBytes = 100,
            createdAt = 1_000,
            updatedAt = 1_000,
            serverName = "long.aac",
            serverMtime = 10,
            downloaded = false,
        )
        db.orations().insert(row)

        val dlStarted = CompletableDeferred<Unit>()
        val dlCancelled = CompletableDeferred<Unit>()
        server.onDownloadAudio = { _, dest, _ ->
            dest.parentFile?.mkdirs()
            dest.writeText("partial")
            dlStarted.complete(Unit)
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                dlCancelled.complete(Unit)
            }
        }

        val identity = OrationIdentity(row.id, row.createdAt)
        val dlDeferred = async { coord.download(identity) }
        dlStarted.await()
        assertEquals(mapOf(identity to 0), coord.state.value.activeDownloads)

        val msg = coord.disconnect()
        assertEquals("Disconnected.", msg)
        withTimeout(2_000) { dlCancelled.await() }
        val dlResult = dlDeferred.await()
        assertTrue(dlResult.isFailure)
        assertNull(store.load())
        assertNull(coord.state.value.accountEmail)
        assertTrue(coord.state.value.activeDownloads.isEmpty())
        assertFalse(File(filesDir, "orations/dl-disconnect/audio.aac").exists())
        assertTrue(db.joblog().recent().any { it.event == "sync-disconnect" })
    }

    @Test
    fun `Library 401 expires only its originating connection and that connection's active narration`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        assertTrue(coord.connect("http://s1", "a@example.com", "pw1").isSuccess)

        val epoch1Started = CompletableDeferred<Unit>()
        val releaseEpoch1 = CompletableDeferred<Unit>()
        server.onLibrary = { token ->
            if (token == "tok-a@example.com") {
                epoch1Started.complete(Unit)
                withContext(NonCancellable) {
                    releaseEpoch1.await()
                    throw UnauthorizedApiException("revoked epoch 1")
                }
            }
            throw UnauthorizedApiException("revoked epoch 2")
        }

        val staleSync = async { coord.syncNow() }
        val request = try {
            withTimeout(2_000) { epoch1Started.await() }
            val replacement = async { coord.connect("http://s2", "b@example.com", "pw2") }
            try {
                withTimeout(2_000) { coord.state.first { it.accountEmail == "b@example.com" } }
                assertTrue(coord.refreshAccount().isSuccess)
                server.onJobStatus = { awaitCancellation() }
                coord.submitNarration("New account text", "New account oration")
            } finally {
                releaseEpoch1.complete(Unit)
                assertTrue(replacement.await().isSuccess)
            }
        } finally {
            releaseEpoch1.complete(Unit)
        }

        assertTrue(staleSync.await().exceptionOrNull() is UnauthorizedApiException)
        assertEquals("b@example.com", coord.state.value.accountEmail)
        assertEquals("tok-b@example.com", store.load()?.token)
        assertEquals(ServerNarrationState.Progress(request, 0), coord.state.value.serverNarration)

        val activeFail = coord.syncNow()
        assertTrue(activeFail.isFailure)
        assertNull(coord.state.value.accountEmail)
        assertNull(store.load())
        assertEquals(
            ServerNarrationState.Failed(request, "Session expired - reconnect your account."),
            coord.state.value.serverNarration,
        )
    }

    @Test
    fun `syncNow coalesces concurrent refreshes without duplicate serverName rows`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")

        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.onLibrary = {
            calls.incrementAndGet()
            entered.complete(Unit)
            release.await()
            listOf(RemoteEntry("essay.aac", "Essay", 100, 10, "af_heart", 2048, 20, 42, true))
        }

        val first = async { coord.syncNow() }
        entered.await()
        val concurrent = (1..3).map {
            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { coord.syncNow() }
        }
        release.complete(Unit)

        val results = (listOf(first) + concurrent).awaitAll()
        assertEquals(1, calls.get())
        results.forEach { assertTrue(it.isSuccess) }
        assertEquals(1, db.orations().all().count { it.serverName == "essay.aac" })
    }

    @Test
    fun `a listing released after reconnect cannot write rows or logs`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("https://old.test", "old@example.com", "pw").isSuccess)
        val original = OrationEntity(
            "essay", "Saved Title", "COMPLETE", "af_heart", 12, null,
            createdAt = 100_000L, updatedAt = 100_000L, serverName = "essay.aac", serverMtime = 100L,
        )
        db.orations().insert(original)
        val staleListing = listOf(
            RemoteEntry("essay.aac", "Old Account Title", 12, 10, "af_heart", 400, 10, 120L, false),
            RemoteEntry("stale.aac", "Old Account Oration", 12, 10, "af_heart", 400, 10, 120L, false),
        )
        val current = RemoteEntry("current.aac", "New Account Oration", 12, 10, "af_heart", 400, 10, 130L, false)
        val requested = CopyOnWriteArrayList<String>()
        val oldEntered = CompletableDeferred<Unit>()
        val releaseOldListing = CompletableDeferred<Unit>()
        val currentEntered = CompletableDeferred<Unit>()
        val releaseCurrentListing = CompletableDeferred<Unit>()
        server.onLibrary = { token ->
            requested.add(token)
            if (token == "tok-old@example.com") {
                withContext(NonCancellable) {
                    oldEntered.complete(Unit)
                    releaseOldListing.await()
                }
                staleListing
            } else {
                currentEntered.complete(Unit)
                releaseCurrentListing.await()
                listOf(current)
            }
        }

        withTimeout(10_000) {
            val oldPull = async { coord.syncNow() }
            try {
                oldEntered.await()
                val reconnect = async { coord.connect("https://new.test", "new@example.com", "pw") }
                coord.state.first { it.accountEmail == "new@example.com" }
                val currentPull = async { coord.syncNow() }
                currentEntered.await()
                releaseOldListing.complete(Unit)
                assertTrue(oldPull.await().isFailure)
                assertTrue(reconnect.await().isSuccess)
                assertTrue(coord.state.value.syncingLibrary)
                assertNull(coord.state.value.accountSyncStatus)

                releaseCurrentListing.complete(Unit)
                val summary = "Synced: 1 new from server, 0 renamed here, 0 renamed there"
                assertEquals(summary, currentPull.await().getOrThrow())
                assertEquals(summary, coord.state.value.accountSyncStatus)
                assertFalse(coord.state.value.syncingLibrary)
                assertEquals(listOf("tok-old@example.com", "tok-new@example.com"), requested)
                assertEquals(listOf(current.name, original.serverName), db.orations().all().map { it.serverName })
                assertEquals(original, db.orations().byId(original.id))
                assertTrue(server.renames.isEmpty())
                assertFalse(db.joblog().recent().any { it.event == "renamed" })
                assertEquals(
                    listOf("1 new, 0/0 renames"),
                    db.joblog().recent().filter { it.event == "sync-pull" }.map { it.detail },
                )
            } finally {
                releaseOldListing.complete(Unit)
                releaseCurrentListing.complete(Unit)
            }
        }
    }

    @Test
    fun `a pull already writing its listing commits before reconnect`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ioDispatcher ->
            val pauseRenameLog = AtomicBoolean(false)
            val writingRenameLog = CompletableDeferred<Unit>()
            val releaseRenameLog = CountDownLatch(1)
            val replacementTokenRequested = CompletableDeferred<Unit>()
            val releaseReplacementToken = CompletableDeferred<Unit>()
            val coord = buildCoordinator(
                clock = {
                    if (pauseRenameLog.compareAndSet(true, false)) {
                        writingRenameLog.complete(Unit)
                        check(releaseRenameLog.await(10, TimeUnit.SECONDS))
                    }
                    nowMs
                },
                ioDispatcher = ioDispatcher,
            )
            try {
                assertTrue(coord.connect("https://old.test", "old@example.com", "pw").isSuccess)
                server.onTokenRequested = { email ->
                    if (email == "new@example.com") {
                        replacementTokenRequested.complete(Unit)
                        releaseReplacementToken.await()
                    }
                }
                val original = OrationEntity(
                    "essay", "Saved Title", "COMPLETE", "af_heart", 12, null,
                    createdAt = 100_000L, updatedAt = 100_000L, serverName = "essay.aac", serverMtime = 100L,
                    playheadMs = 8_000L, audioBytes = 500L,
                )
                db.orations().insert(original)
                val inserted = RemoteEntry("new.aac", "New Oration", 12, 10, "af_heart", 400, 10, 110L, false)
                val renamed = RemoteEntry("essay.aac", "Server Title", 12, 10, "af_heart", 400, 10, 120L, false)
                val requested = CopyOnWriteArrayList<String>()
                server.onLibrary = {
                    requested.add(it)
                    pauseRenameLog.set(true)
                    listOf(inserted, renamed)
                }

                withTimeout(10_000) {
                    val pull = async { coord.syncNow() }
                    writingRenameLog.await()
                    val reconnect = async { coord.connect("https://new.test", "new@example.com", "pw") }
                    replacementTokenRequested.await()
                    releaseReplacementToken.complete(Unit)
                    // The token response resumes on this lane before the observation runs.
                    withContext(ioDispatcher) {
                        assertEquals("old@example.com", coord.state.value.accountEmail)
                        assertEquals("old@example.com", store.load()?.email)
                        assertTrue(coord.state.value.syncingLibrary)
                    }
                    releaseRenameLog.countDown()

                    assertTrue(reconnect.await().isSuccess)
                    pull.await()
                    assertEquals(
                        original.copy(title = renamed.title, updatedAt = 120_000L, serverMtime = 120L),
                        db.orations().byId(original.id),
                    )
                    assertEquals(inserted.title, db.orations().byServerName(inserted.name)?.title)
                    val renameLog = db.joblog().recent().single { it.event == "renamed" }
                    assertEquals(original.id, renameLog.orationId)
                    assertEquals(renamed.title, renameLog.title)
                    assertEquals("server", renameLog.detail)
                    assertEquals(listOf("tok-old@example.com"), requested)
                    assertTrue(server.renames.isEmpty())
                    assertEquals("new@example.com", coord.state.value.accountEmail)
                    assertNull(coord.state.value.accountSyncStatus)
                    assertFalse(coord.state.value.syncingLibrary)
                }
            } finally {
                releaseRenameLog.countDown()
                releaseReplacementToken.complete(Unit)
                coord.shutdown().await()
                coordinators.remove(coord)
            }
        }
    }

    @Test
    fun `remote rename pulls e_mtime_ms and logs renamed cleanly after setPlayhead updates`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")

        db.orations().insert(
            OrationEntity(
                id = "o-playhead",
                title = "Original",
                status = "COMPLETE",
                voiceId = "af_heart",
                words = 50,
                chunksTotal = null,
                audioBytes = 1024,
                createdAt = 100_000L,
                updatedAt = 100_000L,
                serverName = "orig.aac",
                serverMtime = 100L,
                downloaded = true,
            ),
        )
        // Frequent playhead saves must NOT overwrite updatedAt.
        db.orations().setPlayhead("o-playhead", 88_000L)
        server.libraryEntries = listOf(
            RemoteEntry("orig.aac", "Renamed Remotely", 50, 10, "af_heart", 1024, 10, 105L, false),
        )

        val syncRes = coord.syncNow()
        assertTrue(syncRes.isSuccess)
        val row = db.orations().byId("o-playhead")!!
        assertEquals("Renamed Remotely", row.title)
        assertEquals(105_000L, row.updatedAt)
        assertEquals(105L, row.serverMtime)
        assertEquals(88_000L, row.playheadMs)
        assertEquals(1, db.joblog().count("o-playhead", "renamed"))
    }

    @Test
    fun `local rename push and upload run best-effort refresh for authoritative serverMtime`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")

        // Part A: local rename push captures updated serverMtime via follow-up refresh
        db.orations().insert(
            OrationEntity(
                id = "o-push",
                title = "Phone Rename",
                status = "COMPLETE",
                voiceId = "af_heart",
                words = 50,
                chunksTotal = null,
                audioBytes = 1024,
                createdAt = 100_000L,
                updatedAt = 200_000L,
                serverName = "push.aac",
                serverMtime = 100L,
                downloaded = true,
            ),
        )
        var libCalls = 0
        server.onLibrary = {
            libCalls++
            if (libCalls == 1) {
                listOf(RemoteEntry("push.aac", "Old Server Title", 50, 10, "af_heart", 1024, 10, 100L, false))
            } else {
                listOf(RemoteEntry("push.aac", "Phone Rename", 50, 10, "af_heart", 1024, 10, 250L, false))
            }
        }
        assertTrue(coord.syncNow().isSuccess)
        assertEquals(listOf("push.aac" to "Phone Rename"), server.renames)
        assertEquals(250L, db.orations().byId("o-push")!!.serverMtime)

        // Part B: upload succeeds even when follow-up library refresh fails; when refresh succeeds, mtime updates
        val uploadRow = OrationEntity(
            id = "o-up",
            title = "Fresh Essay",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 20,
            chunksTotal = 1,
            chunksDone = 1,
            audioBytes = 500,
            createdAt = 300_000L,
            updatedAt = 300_000L,
            downloaded = true,
        )
        db.orations().insert(uploadRow)
        val upDir = File(filesDir, "orations/o-up").apply { mkdirs() }
        File(upDir, "audio.aac").writeBytes(byteArrayOf(1, 2, 3, 4))
        server.onLibrary = { throw IOException("transient refresh hiccup") }

        val upRes = coord.upload(uploadRow.id, uploadRow.createdAt)
        assertTrue(upRes.isSuccess)
        val synced = db.orations().byId("o-up")!!
        assertEquals("fresh-essay.aac", synced.serverName)
        assertEquals(1, db.joblog().count("o-up", "uploaded"))
    }

    @Test
    fun `a delayed rename receipt leaves the replacement Oration untouched`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("https://example.test", "user@example.com", "pw").isSuccess)
        val row = OrationEntity(
            "original", "Phone Title", "COMPLETE", "af_heart", 50, null,
            createdAt = 100_000L, updatedAt = 200_000L, serverName = "essay.aac", serverMtime = 100L,
        )
        db.orations().insert(row)
        val listing = RemoteEntry("essay.aac", "Server Title", 50, 10, "af_heart", 1024, 10, 110L, false)
        val listingTokens = CopyOnWriteArrayList<String>()
        server.onLibrary = { token ->
            listingTokens.add(token)
            if (listingTokens.size == 1) listOf(listing) else throw IOException("refresh unavailable")
        }
        val dispatched = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        server.onRename = {
            dispatched.complete(Unit)
            reply.await()
        }

        withTimeout(10_000) {
            val pull = async { coord.syncNow() }
            try {
                dispatched.await()
                val replacement = row.copy(
                    createdAt = 201_000L, updatedAt = 201_000L, serverName = null, serverMtime = null,
                    playheadMs = 123L, audioBytes = 456L,
                )
                db.orations().delete(row.id)
                db.orations().insert(replacement)
                reply.complete(Unit)

                val summary = "Synced: 0 new from server, 0 renamed here, 1 renamed there"
                assertEquals(summary, pull.await().getOrThrow())
                assertEquals(summary, coord.state.value.accountSyncStatus)
                assertEquals(listOf("essay.aac" to "Phone Title"), server.renames)
                assertEquals(List(2) { "tok-user@example.com" }, listingTokens)
                assertEquals(replacement, db.orations().byId(row.id))
                assertEquals(
                    listOf("0 new, 0/1 renames"),
                    db.joblog().recent().filter { it.event == "sync-pull" }.map { it.detail },
                )
            } finally {
                reply.complete(Unit)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)
    @Test
    fun `a title push skips an Oration whose active deletion just finished`() = runBlocking {
        val row = OrationEntity(
            "essay", "Local Title", "COMPLETE", "af_heart", 12, null,
            createdAt = 100_000L, updatedAt = 200_000L, serverName = "essay.aac", serverMtime = 100L,
        )
        db.orations().insert(row)
        narrationFacts.value = NarrationFacts(deletingIds = setOf(row.id))
        val finishDeletionOnRead = AtomicBoolean(false)
        val deleteRow = CompletableDeferred<Unit>()
        val deletionCommitted = CountDownLatch(1)
        val observedFacts = object : StateFlow<NarrationFacts> by narrationFacts {
            override val value: NarrationFacts
                get() {
                    if (finishDeletionOnRead.compareAndSet(true, false)) {
                        deleteRow.complete(Unit)
                        // A deletion on another worker waits for this Room transaction to end.
                        if (!db.inTransaction()) check(deletionCommitted.await(10, TimeUnit.SECONDS))
                    }
                    return narrationFacts.value
                }
        }
        val coord = RealSyncCoordinator(
            db, filesDir, server, store, observedFacts, publication,
        ).also { coordinators.add(it) }
        assertTrue(coord.connect("https://example.test", "user@example.com", "pw").isSuccess)
        val requests = AtomicInteger()
        server.onLibrary = {
            if (requests.incrementAndGet() == 1) {
                finishDeletionOnRead.set(true)
                listOf(RemoteEntry("essay.aac", "Server Title", 12, 10, "af_heart", 400, 10, 110L, false))
            } else {
                emptyList()
            }
        }

        withTimeout(10_000) {
            val deletion = async(Dispatchers.IO) {
                deleteRow.await()
                try {
                    db.orations().delete(row.id)
                    narrationFacts.value = NarrationFacts()
                } finally {
                    deletionCommitted.countDown()
                }
            }
            val result = coord.syncNow()
            deletion.await()
            assertNull(db.orations().byId(row.id))
            assertTrue(narrationFacts.value.deletingIds.isEmpty())
            assertTrue(server.renames.isEmpty())
            assertEquals("Synced: 0 new from server, 0 renamed here, 0 renamed there", result.getOrThrow())
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun `a queued rename is skipped when its Oration is replaced before dispatch`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("https://example.test", "user@example.com", "pw").isSuccess)
        val first = OrationEntity(
            "first", "First Phone Title", "COMPLETE", "af_heart", 50, null,
            createdAt = 100_000L, updatedAt = 200_000L, serverName = "first.aac", serverMtime = 100L,
        )
        val queued = first.copy(id = "queued", title = "Queued Phone Title", serverName = "queued.aac")
        db.orations().insert(first)
        db.orations().insert(queued)
        val listing = listOf(
            RemoteEntry("first.aac", "First Server Title", 50, 10, "af_heart", 1024, 10, 110L, false),
            RemoteEntry("queued.aac", "Queued Server Title", 50, 10, "af_heart", 1024, 10, 111L, false),
        )
        val listingTokens = CopyOnWriteArrayList<String>()
        server.onLibrary = { token ->
            listingTokens.add(token)
            if (listingTokens.size == 1) listing else throw IOException("refresh unavailable")
        }
        val firstDispatched = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        server.onRename = { name ->
            if (name == "first.aac") {
                firstDispatched.complete(Unit)
                reply.await()
            }
        }

        withTimeout(10_000) {
            val pull = async { coord.syncNow() }
            try {
                firstDispatched.await()
                val replacement = queued.copy(createdAt = 201_000L)
                db.orations().delete(queued.id)
                db.orations().insert(replacement)
                db.orations().setPlayhead(first.id, 42L)
                reply.complete(Unit)

                val summary = "Synced: 0 new from server, 0 renamed here, 1 renamed there"
                assertEquals(summary, pull.await().getOrThrow())
                assertEquals(summary, coord.state.value.accountSyncStatus)
                assertEquals(listOf("first.aac" to first.title), server.renames)
                assertEquals(List(2) { "tok-user@example.com" }, listingTokens)
                assertEquals(first.copy(serverMtime = 110L, playheadMs = 42L), db.orations().byId(first.id))
                assertEquals(replacement, db.orations().byId(queued.id))
                assertEquals(
                    listOf("0 new, 0/1 renames"),
                    db.joblog().recent().filter { it.event == "sync-pull" }.map { it.detail },
                )
            } finally {
                reply.complete(Unit)
            }
        }
    }

    @Test
    fun `upload uses current saved metadata and rejects another request after linking`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val observed = OrationEntity(
            "o-renamed", "Old Title", "COMPLETE", "af_heart", 4, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        val saved = observed.copy(
            title = "Current Essay",
            status = "STOPPED",
            voiceId = "am_adam",
            words = 25,
            narratedMs = 2_100L,
            updatedAt = 1_234L,
        )
        db.orations().insert(observed)
        db.orations().update(saved)
        val dir = File(filesDir, "orations/${saved.id}").apply { mkdirs() }
        File(dir, "audio.aac").writeBytes(ByteArray(24_000))

        assertEquals("Uploaded as current-essay.aac", coord.upload(observed.id, observed.createdAt).getOrThrow())
        val request = server.uploads.single()
        assertEquals("current-essay.aac", request.name)
        val metadata = JSONObject(request.metaJson)
        assertEquals("Current Essay", metadata.getString("title"))
        assertEquals(25, metadata.getInt("words"))
        assertEquals("am_adam", metadata.getString("voice"))
        assertEquals(2, metadata.getInt("secs"))
        assertEquals(3, metadata.getInt("duration_secs"))
        assertEquals("current-essay.aac", db.orations().byId(saved.id)!!.serverName)
        assertEquals(1_234L, db.orations().byId(saved.id)!!.updatedAt)
        val uploaded = db.joblog().recent().single { it.event == "uploaded" }
        assertEquals("Current Essay", uploaded.title)

        assertTrue(coord.upload(observed.id, observed.createdAt).isFailure)
        assertEquals(1, server.uploads.size)
        assertEquals(1, db.joblog().count(saved.id, "uploaded"))
    }

    @Test
    fun `upload rejects missing replaced and ineligible rows without transfer or log`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val observed = OrationEntity(
            "gate", "Essay", "COMPLETE", "af_heart", 10, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        val dir = File(filesDir, "orations/${observed.id}").apply { mkdirs() }
        File(dir, "audio.aac").writeBytes(byteArrayOf(1))

        val rejectedRows = listOf(
            null,
            observed.copy(createdAt = 2_000L),
            observed.copy(downloaded = false),
            observed.copy(serverName = "already-linked.aac"),
            observed.copy(status = "QUEUED"),
            observed.copy(status = "NARRATING"),
            observed.copy(status = "ERROR"),
        )
        for (saved in rejectedRows) {
            db.orations().delete(observed.id)
            if (saved != null) db.orations().insert(saved)
            assertTrue("Expected rejection for saved row $saved", coord.upload(observed.id, observed.createdAt).isFailure)
            assertEquals(saved, db.orations().byId(observed.id))
        }
        assertTrue(server.uploads.isEmpty())
        assertEquals(0, db.joblog().count(observed.id, "uploaded"))
    }

    @Test
    fun `deletion that finishes before the facts collector resumes cancels the upload`() = runBlocking {
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val coord = buildCoordinator(ioDispatcher = worker)
        try {
            coord.connect("http://s", "a@example.com", "pw").getOrThrow()
            val row = OrationEntity(
                "essay", "Essay", "COMPLETE", "af_heart", 10, 1,
                createdAt = 1, updatedAt = 1,
            )
            db.orations().insert(row)
            val dir = File(filesDir, "orations/essay").apply { mkdirs() }
            File(dir, "audio.aac").writeText("local")
            val entered = CompletableDeferred<Unit>()
            server.onUpload = {
                entered.complete(Unit)
                awaitCancellation()
            }
            withTimeout(10_000) {
                val upload = async { coord.upload(row.id, row.createdAt) }
                entered.await()
                withContext(worker) {
                    narrationFacts.value = NarrationFacts(deletingIds = setOf(row.id))
                    publication.remove(row.id)
                    narrationFacts.value = NarrationFacts()
                }
                assertTrue(upload.await().exceptionOrNull() is CancellationException)
                assertTrue(coord.state.value.activeUploads.isEmpty())
            }
        } finally {
            coord.shutdown().await()
            worker.close()
        }
    }

    @Test
    fun `session cancellation before dispatch settles shared download and upload waiters`() = runBlocking {
        val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val coord = buildCoordinator(ioDispatcher = worker)
        try {
            coord.connect("http://s", "a@example.com", "pw").getOrThrow()
            val row = OrationEntity("queued", "Essay", "COMPLETE", "af_heart", 10, 1, createdAt = 1, updatedAt = 1)
            db.orations().insert(row)
            val remote = OrationIdentity("remote", 2)
            withTimeout(10_000) {
                // Occupy the sole worker through admission so no session child can start.
                withContext(worker) {
                    val readers = List(2) { async(start = CoroutineStart.UNDISPATCHED) { coord.download(remote) } }
                    val writers = List(2) {
                        async(start = CoroutineStart.UNDISPATCHED) { coord.upload(row.id, row.createdAt) }
                    }
                    assertEquals(mapOf(remote to 0), coord.state.value.activeDownloads)
                    assertEquals(setOf(OrationIdentity(row.id, row.createdAt)), coord.state.value.activeUploads)
                    val done = coord.shutdown()
                    for (result in readers.awaitAll() + writers.awaitAll()) {
                        assertTrue(result.exceptionOrNull() is CancellationException)
                    }
                    done.await()
                }
            }
            assertTrue(coord.state.value.activeDownloads.isEmpty())
            assertTrue(coord.state.value.activeUploads.isEmpty())
        } finally {
            coord.shutdown().await()
            worker.close()
        }
    }

    @Test
    fun `shared download settles while upload stays busy after callers leave`() = runBlocking(Dispatchers.IO) {
        val coord = buildCoordinator()
        coord.connect("http://s", "a@example.com", "pw").getOrThrow()
        val local = OrationEntity("local", "Essay", "COMPLETE", "af_heart", 10, 1, createdAt = 1, updatedAt = 1)
        val remote = local.copy(id = "remote", serverName = "remote.aac", downloaded = false, audioBytes = 8)
        val upload = OrationIdentity(local.id, local.createdAt)
        val download = OrationIdentity(remote.id, remote.createdAt)
        db.orations().insert(local)
        db.orations().insert(remote)
        File(filesDir, "orations/local").mkdirs()
        File(filesDir, "orations/local/audio.aac").writeText("local")
        val uploading = CompletableDeferred<Unit>()
        val downloading = CompletableDeferred<(Long) -> Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        val finishDownload = CompletableDeferred<Unit>()
        val downloads = AtomicInteger()
        server.onUpload = {
            uploading.complete(Unit)
            finishUpload.await()
            true
        }
        server.onDownloadAudio = { _, dest, progress ->
            downloads.incrementAndGet()
            dest.parentFile!!.mkdirs()
            dest.writeText("book")
            downloading.complete(progress)
            finishDownload.await()
        }

        withTimeout(10_000) {
            val firstDownload = async { coord.download(download) }
            val progress = downloading.await()
            val firstUpload = async { coord.upload(local.id, local.createdAt) }
            uploading.await()
            // Capture the snapshot as soon as the shared result reaches a waiter.
            val reader = async(Dispatchers.Unconfined) { coord.download(download) to coord.state.value }
            val uploader = async(start = CoroutineStart.UNDISPATCHED) { coord.upload(local.id, local.createdAt) }
            firstDownload.cancel()
            firstUpload.cancel()
            progress(2)
            assertEquals(mapOf(download to 25), coord.state.value.activeDownloads)
            assertEquals(setOf(upload), coord.state.value.activeUploads)
            finishDownload.complete(Unit)
            val (result, snapshot) = reader.await()
            result.getOrThrow()
            assertTrue(snapshot.activeDownloads.isEmpty())
            assertEquals(setOf(upload), snapshot.activeUploads)
            assertFalse(uploader.isCompleted)
            finishUpload.complete(Unit)
            assertEquals("Uploaded as essay.aac", uploader.await().getOrThrow())
            assertTrue(coord.state.value.activeUploads.isEmpty())
        }
        assertEquals(1, downloads.get())
        assertEquals("essay.aac", server.uploads.single().name)
        assertEquals("book", File(filesDir, "orations/remote/audio.aac").readText())
        assertEquals(remote.copy(downloaded = true, audioBytes = 4), db.orations().byId(remote.id))
        assertEquals("essay.aac", db.orations().byId(local.id)!!.serverName)
        assertEquals(1, db.joblog().count(remote.id, "downloaded"))
        assertEquals(1, db.joblog().count(local.id, "uploaded"))
    }

    @Test
    fun `upload dedupes concurrent calls and prevents syncNow from creating a duplicate row`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")

        val row = OrationEntity(
            id = "o-race",
            title = "Race Essay",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 20,
            chunksTotal = 1,
            chunksDone = 1,
            audioBytes = 500,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            downloaded = true,
        )
        db.orations().insert(row)
        File(filesDir, "orations/o-race").apply { mkdirs() }
        File(filesDir, "orations/o-race/audio.aac").writeBytes(byteArrayOf(7, 8, 9))

        val uploadEntered = CompletableDeferred<Unit>()
        val releaseUpload = CompletableDeferred<Unit>()
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val remote = RemoteEntry("race-essay.aac", "Race Essay", 20, 1, "af_heart", 3, 1, 999L, false)
        server.onUpload = { name ->
            // The server can list the accepted upload before the PUT response reaches the app.
            server.libraryEntries = listOf(remote.copy(name = name), remote.copy(name = "race-essay-o-race.aac"))
            uploadEntered.complete(Unit)
            releaseUpload.await()
            true
        }
        server.onLibrary = {
            if (db.orations().byId(row.id)?.serverName != null) {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
            }
            server.libraryEntries
        }

        withTimeout(10_000) {
            withContext(Dispatchers.IO) {
                // The joiners run admission on the same dispatcher before their first suspension.
                val first = async { coord.upload(row.id, row.createdAt) }
                uploadEntered.await()
                val joinDuringPut = async(start = CoroutineStart.UNDISPATCHED) { coord.upload(row.id, row.createdAt) }
                assertFalse(joinDuringPut.isCompleted)
                assertTrue(coord.syncNow().isSuccess)
                assertEquals(1, db.orations().all().size)

                releaseUpload.complete(Unit)
                refreshEntered.await()
                val joinDuringRefresh = async(start = CoroutineStart.UNDISPATCHED) { coord.upload(row.id, row.createdAt) }
                assertFalse(joinDuringRefresh.isCompleted)
                releaseRefresh.complete(Unit)
                val results = awaitAll(first, joinDuringPut, joinDuringRefresh)
                assertEquals(List(3) { "Uploaded as race-essay.aac" }, results.map { it.getOrThrow() })
            }
        }
        assertEquals(1, server.uploads.size)
        assertEquals(1, db.orations().all().size)
        assertEquals("race-essay.aac", db.orations().byId("o-race")!!.serverName)
        assertEquals(999L, db.orations().byId("o-race")!!.serverMtime)
    }

    @Test
    fun `upload completion leaves replaced and already linked rows alone`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val row = OrationEntity(
            "gate", "Gate Essay", "COMPLETE", "af_heart", 10, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        val dir = File(filesDir, "orations/${row.id}").apply { mkdirs() }
        File(dir, "audio.aac").writeBytes(byteArrayOf(1))
        db.orations().insert(row)
        val changedRows = listOf(
            row.copy(title = "Replacement Essay", createdAt = 2_000L),
            row.copy(serverName = "other-upload.aac", serverMtime = 15L),
        )
        for (changed in changedRows) {
            db.orations().update(row)
            server.onUpload = {
                db.orations().update(changed)
                true
            }

            assertTrue(coord.upload(row.id, row.createdAt).isFailure)
            assertEquals(changed, db.orations().byId(row.id))
            assertEquals(0, db.joblog().count(row.id, "uploaded"))
        }
        assertEquals(2, server.uploads.size)
    }

    @Test
    fun `upload completion is fenced by account replacement and deletion`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "old@example.com", "pw").isSuccess)
        val row = OrationEntity(
            "o-fenced", "Essay", "COMPLETE", "af_heart", 10, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        val dir = File(filesDir, "orations/${row.id}").apply { mkdirs() }
        File(dir, "audio.aac").writeBytes(byteArrayOf(1))
        db.orations().insert(row)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.onUpload = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            true
        }
        withTimeout(10_000) {
            val oldUpload = async { coord.upload(row.id, row.createdAt) }
            try {
                entered.await()
                val account = async { coord.connect("http://s", "new@example.com", "pw") }
                coord.state.first { it.accountEmail == "new@example.com" }
                release.complete(Unit)
                assertTrue(account.await().isSuccess)
                assertTrue(oldUpload.await().isFailure)
            } finally {
                release.complete(Unit)
            }
        }
        assertEquals(row, db.orations().byId(row.id))

        server.onUpload = {
            narrationFacts.value = NarrationFacts(deletingIds = setOf(row.id))
            true
        }
        assertTrue(coord.upload(row.id, row.createdAt).isFailure)
        assertEquals(row, db.orations().byId(row.id))
        assertEquals(0, db.joblog().count(row.id, "uploaded"))
        assertEquals(2, server.uploads.size)
    }

    @Test
    fun `upload linking rejects an account replaced after upload validation`() = runBlocking {
        val row = OrationEntity(
            "o-late-link", "Essay", "COMPLETE", "af_heart", 10, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        uploadAcrossAccountReplacement(row)
        assertEquals(row, db.orations().byId(row.id))
        assertEquals(0, db.joblog().count(row.id, "uploaded"))
    }

    @Test
    fun `account replacement after upload validation prevents the stale link`() = runBlocking {
        val row = OrationEntity(
            "o-stale-link", "Essay", "COMPLETE", "af_heart", 10, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        assertTrue(uploadAcrossAccountReplacement(row).isFailure)
        assertNull(db.orations().byId(row.id)?.serverName)
        assertEquals(0, db.joblog().count(row.id, "uploaded"))
    }

    private suspend fun uploadAcrossAccountReplacement(row: OrationEntity): Result<String> {
        val pauseBeforeLink = AtomicBoolean(false)
        val beforeLink = CompletableDeferred<Unit>()
        val releaseLink = CountDownLatch(1)
        val coord = buildCoordinator(clock = {
            if (pauseBeforeLink.compareAndSet(true, false)) {
                beforeLink.complete(Unit)
                check(releaseLink.await(10, TimeUnit.SECONDS))
            }
            nowMs
        })
        assertTrue(coord.connect("http://s", "old@example.com", "pw").isSuccess)
        val dir = File(filesDir, "orations/${row.id}").apply { mkdirs() }
        File(dir, "audio.aac").writeBytes(byteArrayOf(1))
        db.orations().insert(row)
        server.onUpload = {
            pauseBeforeLink.set(true)
            true
        }

        return withTimeout(10_000) {
            val oldUpload = async { coord.upload(row.id, row.createdAt) }
            try {
                beforeLink.await()
                val reconnect = async { coord.connect("http://s", "new@example.com", "pw") }
                coord.state.first { it.accountEmail == "new@example.com" }
                releaseLink.countDown()
                assertTrue(reconnect.await().isSuccess)
                oldUpload.await()
            } finally {
                releaseLink.countDown()
            }
        }
    }

    @Test
    fun `account replacement waits for old publication rollback and keeps newer successful bytes`() = runBlocking {
        val placed = CountDownLatch(1)
        val releasePlacement = CountDownLatch(1)
        val roomHeld = CountDownLatch(1)
        val releaseRoom = CountDownLatch(1)
        val promotions = AtomicInteger()
        publication = OrationPublication(db, File(filesDir, "orations"), DurableSourcePublisher,
            stagedFiles = object : StagedFilePublisher by DurableStagedFilePublisher {
                override fun promote(staged: File, target: File) {
                    DurableStagedFilePublisher.promote(staged, target)
                    if (target.name == "audio.aac" && promotions.incrementAndGet() == 1) {
                        placed.countDown()
                        check(releasePlacement.await(10, TimeUnit.SECONDS))
                    }
                }
            })
        val coord = buildCoordinator()
        coord.awaitInitialized()
        assertTrue(coord.connect("http://s", "old@example.com", "pw").isSuccess)
        val row = OrationEntity(
            "replacement", "Essay", "COMPLETE", "af_heart", 10, null,
            createdAt = 1, updatedAt = 2, serverName = "essay.aac", downloaded = false,
        )
        db.orations().insert(row)
        val transfers = AtomicInteger()
        server.onDownloadAudio = { _, dest, _ ->
            dest.parentFile!!.mkdirs()
            dest.writeText(if (transfers.incrementAndGet() == 1) "old bytes" else "new bytes")
        }
        val pool = Executors.newSingleThreadExecutor()
        val identity = OrationIdentity(row.id, row.createdAt)
        try {
            val old = async(Dispatchers.Default) { coord.download(identity) }
            assertTrue(placed.await(5, TimeUnit.SECONDS))
            assertEquals("old bytes", File(filesDir, "orations/replacement/audio.aac").readText())
            val held = pool.submit {
                db.runInTransaction {
                    roomHeld.countDown()
                    check(releaseRoom.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(roomHeld.await(5, TimeUnit.SECONDS))
            val reconnect = async(Dispatchers.Default) { coord.connect("http://s", "new@example.com", "pw") }
            withTimeout(5_000) { coord.state.first { it.accountEmail == "new@example.com" } }
            val newer = async(Dispatchers.Default) { coord.download(identity) }
            withTimeout(5_000) { coord.state.first { identity in it.activeDownloads } }
            assertFalse(newer.isCompleted)
            assertFalse(old.isCompleted)
            releasePlacement.countDown()
            releaseRoom.countDown()
            held.get(5, TimeUnit.SECONDS)
            assertTrue(withTimeout(5_000) { old.await() }.isFailure)
            assertTrue(withTimeout(5_000) { reconnect.await() }.isSuccess)
            assertTrue(withTimeout(5_000) { newer.await() }.isSuccess)
            assertEquals("new bytes", File(filesDir, "orations/replacement/audio.aac").readText())
            assertEquals(row.copy(downloaded = true, audioBytes = 9), db.orations().byId(row.id))
            assertEquals(1, db.joblog().count(row.id, "downloaded"))
            assertEquals(listOf("audio.aac"), File(filesDir, "orations/replacement").list()!!.toList())
            assertEquals(2, transfers.get())
        } finally {
            releasePlacement.countDown()
            releaseRoom.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `stale download identity leaves a same-name replacement untouched`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val previous = OrationEntity(
            "replacement", "Previous", "COMPLETE", "af_heart", 10, null,
            createdAt = 1, updatedAt = 1, serverName = "essay.aac", downloaded = false,
        )
        val current = previous.copy(title = "Current", createdAt = 2, updatedAt = 2)
        db.orations().insert(current)
        val audio = File(filesDir, "orations/replacement/audio.aac")
        audio.parentFile!!.mkdirs()
        audio.writeText("kept")
        val calls = AtomicInteger()
        server.onDownloadAudio = { _, dest, _ ->
            calls.incrementAndGet()
            dest.parentFile!!.mkdirs()
            dest.writeText("unexpected")
        }

        val result = coord.download(OrationIdentity(previous.id, previous.createdAt))
        assertEquals(0, calls.get())
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals("kept", audio.readText())
        assertEquals(current, db.orations().byId(current.id))
        assertEquals(0, db.joblog().count(current.id, "downloaded"))
    }

    @Test
    fun `matching downloaded identity preserves already available bytes without transfer`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val snapshot = OrationEntity(
            "available", "Saved", "COMPLETE", "af_heart", 10, null,
            audioBytes = 90, createdAt = 1, updatedAt = 2,
            serverName = "saved.aac", downloaded = false,
        )
        val current = snapshot.copy(downloaded = true, audioBytes = 4)
        db.orations().insert(current)
        val audio = File(filesDir, "orations/available/audio.aac")
        audio.parentFile!!.mkdirs()
        audio.writeText("kept")
        val calls = AtomicInteger()
        server.onDownloadAudio = { _, dest, _ ->
            calls.incrementAndGet()
            dest.parentFile!!.mkdirs()
            dest.writeText("replacement")
        }

        assertTrue(coord.download(OrationIdentity(snapshot.id, snapshot.createdAt)).isSuccess)
        assertEquals("kept", audio.readText())
        assertEquals(current, db.orations().byId("available"))
        assertEquals(0, calls.get())
        assertEquals(0, db.joblog().count("available", "downloaded"))
    }

    @Test
    fun `reconnect ignores late progress and cleanup for the same download identity`() = runBlocking {
        val coord = buildCoordinator()
        coord.connect("http://s", "old@example.com", "pw").getOrThrow()
        val row = OrationEntity(
            "essay", "Essay", "COMPLETE", "af_heart", 10, null,
            audioBytes = 20, createdAt = 1, updatedAt = 1, serverName = "essay.aac", downloaded = false,
        )
        db.orations().insert(row)
        val identity = OrationIdentity(row.id, row.createdAt)
        val oldProgress = CompletableDeferred<(Long) -> Unit>()
        val started = CompletableDeferred<Unit>()
        val drainOld = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        server.onDownloadAudio = { _, dest, progress ->
            dest.parentFile!!.mkdirs()
            if (calls.incrementAndGet() == 1) {
                dest.writeText("old")
                progress(3)
                oldProgress.complete(progress)
                withContext(NonCancellable) { withTimeout(10_000) { drainOld.await() } }
            } else {
                dest.writeText("current")
                progress(10)
                started.complete(Unit)
                finish.await()
            }
        }

        withTimeout(10_000) {
            val previous = async { coord.download(identity) }
            val late = oldProgress.await()
            try {
                val reconnect = async { coord.connect("http://s", "new@example.com", "pw") }
                val connected = coord.state.first { it.accountEmail == "new@example.com" }
                assertTrue(connected.activeDownloads.isEmpty())
                val current = async { coord.download(identity) }
                started.await()
                late(19)
                assertEquals(mapOf(identity to 50), coord.state.value.activeDownloads)
                drainOld.complete(Unit)
                reconnect.await().getOrThrow()
                assertTrue(previous.await().exceptionOrNull() is CancellationException)
                late(20)
                assertEquals(mapOf(identity to 50), coord.state.value.activeDownloads)
                val repeat = async(start = CoroutineStart.UNDISPATCHED) { coord.download(identity) }
                finish.complete(Unit)
                current.await().getOrThrow()
                repeat.await().getOrThrow()
            } finally {
                drainOld.complete(Unit)
            }
        }
        assertEquals(2, calls.get())
        assertTrue(coord.state.value.activeDownloads.isEmpty())
        assertEquals("current", File(filesDir, "orations/essay/audio.aac").readText())
        assertEquals(row.copy(downloaded = true, audioBytes = 7), db.orations().byId(row.id))
        assertEquals(1, db.joblog().count(row.id, "downloaded"))
    }

    @Test
    fun `deleting one ID cancels overlapping downloads and the busy upload for all waiters`() = runBlocking {
        val coord = buildCoordinator()
        coord.connect("http://s", "a@example.com", "pw").getOrThrow()
        val row = OrationEntity(
            "essay", "Essay", "COMPLETE", "af_heart", 10, null,
            audioBytes = 20, createdAt = 1, updatedAt = 1, serverName = "essay.aac", downloaded = false,
        )
        db.orations().insert(row)
        val old = OrationIdentity(row.id, 1)
        val replacement = OrationIdentity(row.id, 2)
        val local = row.copy(createdAt = 3, serverName = null, downloaded = true)
        File(filesDir, "orations/essay").mkdirs()
        val audio = File(filesDir, "orations/essay/audio.aac").apply { writeText("local") }
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val uploading = CompletableDeferred<Unit>()
        val downloads = AtomicInteger()
        server.onDownloadAudio = { _, _, progress ->
            progress(5)
            if (downloads.incrementAndGet() == 1) first.complete(Unit) else second.complete(Unit)
            awaitCancellation()
        }
        server.onUpload = {
            uploading.complete(Unit)
            awaitCancellation()
        }

        withTimeout(10_000) {
            val previous = async { coord.download(old) }
            first.await()
            db.orations().update(row.copy(createdAt = 2))
            val current = async { coord.download(replacement) }
            second.await()
            val joined = async(start = CoroutineStart.UNDISPATCHED) { coord.download(replacement) }
            db.orations().update(local)
            val upload = async { coord.upload(local.id, local.createdAt) }
            uploading.await()
            db.orations().update(local.copy(createdAt = 4))
            assertTrue(coord.upload(local.id, 3).exceptionOrNull() is IllegalArgumentException)
            assertTrue(coord.upload(local.id, 4).exceptionOrNull() is IllegalStateException)
            assertEquals(mapOf(old to 25, replacement to 25), coord.state.value.activeDownloads)
            assertEquals(setOf(OrationIdentity(row.id, 3)), coord.state.value.activeUploads)
            narrationFacts.value = NarrationFacts(deletingIds = setOf(row.id))
            for (result in listOf(previous.await(), current.await(), joined.await(), upload.await())) {
                assertTrue(result.exceptionOrNull() is CancellationException)
            }
        }
        assertTrue(coord.state.value.activeDownloads.isEmpty())
        assertTrue(coord.state.value.activeUploads.isEmpty())
        assertEquals(2, downloads.get())
        assertEquals(1, server.uploads.size)
        assertEquals("local", audio.readText())
        assertEquals(local.copy(createdAt = 4), db.orations().byId(row.id))
        assertEquals(0, db.joblog().count(row.id, "downloaded"))
        assertEquals(0, db.joblog().count(row.id, "uploaded"))
    }

    @Test
    fun `same-name replacement has independent download progress and outcome`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val oldRow = OrationEntity(
            "replacement", "Previous", "COMPLETE", "af_heart", 10, null,
            audioBytes = 40, createdAt = 1, updatedAt = 1, serverName = "essay.aac", downloaded = false,
        )
        val newRow = oldRow.copy(title = "Current", audioBytes = 200, createdAt = 2, updatedAt = 2)
        val oldIdentity = OrationIdentity(oldRow.id, oldRow.createdAt)
        val newIdentity = OrationIdentity(newRow.id, newRow.createdAt)
        db.orations().insert(oldRow)

        val oldStarted = CompletableDeferred<(Long) -> Unit>()
        val newStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val releaseNew = CompletableDeferred<Unit>()
        val stagingDirs = CopyOnWriteArrayList<File>()
        server.onDownloadAudio = { name, dest, onBytes ->
            assertEquals("essay.aac", name)
            val directory = dest.parentFile!!
            directory.mkdirs()
            stagingDirs.add(directory)
            if (stagingDirs.size == 1) {
                dest.writeText("old bytes")
                onBytes(10)
                oldStarted.complete(onBytes)
                releaseOld.await()
            } else {
                dest.writeText("new bytes")
                onBytes(60)
                newStarted.complete(Unit)
                releaseNew.await()
            }
        }

        withTimeout(5_000) {
            val old = async { coord.download(oldIdentity) }
            val oldProgress = oldStarted.await()
            db.orations().update(newRow)
            val replacement = async { coord.download(newIdentity) }
            newStarted.await()
            assertEquals(mapOf(oldIdentity to 25, newIdentity to 30), coord.state.value.activeDownloads)
            oldProgress(32)
            assertEquals(mapOf(oldIdentity to 80, newIdentity to 30), coord.state.value.activeDownloads)

            releaseOld.complete(Unit)
            assertTrue(old.await().exceptionOrNull() is CancellationException)
            oldProgress(40)
            assertEquals(mapOf(newIdentity to 30), coord.state.value.activeDownloads)
            val audio = File(filesDir, "orations/replacement/audio.aac")
            assertFalse(audio.exists())
            assertEquals(newRow, db.orations().byId(newRow.id))
            assertEquals(0, db.joblog().count(newRow.id, "downloaded"))

            releaseNew.complete(Unit)
            assertTrue(replacement.await().isSuccess)
            assertEquals("new bytes", audio.readText())
            assertEquals(newRow.copy(downloaded = true, audioBytes = 9), db.orations().byId(newRow.id))
            assertEquals(1, db.joblog().count(newRow.id, "downloaded"))
            assertEquals(2, stagingDirs.distinct().size)
            assertTrue(stagingDirs.none(File::exists))
        }
    }

    @Test
    fun `download uses the saved server name and logs failure with the saved title`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
        val row = OrationEntity(
            "server-essay", "Original", "COMPLETE", "af_heart", 10, null,
            createdAt = 1, updatedAt = 1, serverName = "original.aac", downloaded = false,
        )
        val identity = OrationIdentity(row.id, row.createdAt)
        db.orations().insert(row)
        db.orations().update(row.copy(serverName = "current.aac", title = "Current"))
        val failure = IOException("network dropped")
        server.onDownloadAudio = { name, _, _ ->
            assertEquals("current.aac", name)
            throw failure
        }

        assertEquals(failure, coord.download(identity).exceptionOrNull())
        val log = db.joblog().recent().single { it.orationId == row.id && it.event == "error" }
        assertEquals("Current", log.title)
        assertTrue(log.detail.contains("network dropped"))
        assertEquals(0, db.joblog().count(row.id, "downloaded"))
    }

    @Test
    fun `download stages outside orations across sweepOrphans, tolerates 404 text, and dedupes`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")

        val row = OrationEntity(
            id = "o-dl",
            title = "Server Essay",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 10,
            chunksTotal = null,
            audioBytes = 10,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            serverName = "server-essay.aac",
            serverMtime = 50L,
            downloaded = false,
        )
        db.orations().insert(row)

        val dlStarted = CompletableDeferred<Unit>()
        val releaseDl = CompletableDeferred<Unit>()
        val dlCalls = AtomicInteger(0)
        server.onDownloadAudio = { _, dest, _ ->
            dlCalls.incrementAndGet()
            assertFalse(dest.absolutePath.contains("/orations/"))
            dest.parentFile?.mkdirs()
            dest.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
            dlStarted.complete(Unit)
            releaseDl.await()
        }
        server.onDownloadText = { _, _ -> false }

        val identity = OrationIdentity(row.id, row.createdAt)
        val first = async { coord.download(identity) }
        dlStarted.await()
        val duplicate = async(start = CoroutineStart.UNDISPATCHED) { coord.download(identity) }
        // OrationPublication.sweepOrphans must NOT disturb active staging!
        publication.sweepOrphans()
        releaseDl.complete(Unit)

        assertTrue(first.await().isSuccess)
        assertTrue(duplicate.await().isSuccess)
        assertEquals(1, dlCalls.get())
        val updated = db.orations().byId("o-dl")!!
        assertTrue(updated.downloaded)
        assertEquals(5L, updated.audioBytes)
        assertTrue(File(filesDir, "orations/o-dl/audio.aac").exists())
        assertFalse(File(filesDir, "orations/o-dl/source.md").exists())
        assertEquals(1, db.joblog().count("o-dl", "downloaded"))
    }

    @Test
    fun `deletingIds cancels download and zero-row rollback deletes only attempt-owned files`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")

        // Case 1: deletingIds becomes active during download
        val deletingRow = OrationEntity(
            id = "o-del",
            title = "Deleted Mid Download",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 10,
            chunksTotal = null,
            audioBytes = 10,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            serverName = "del.aac",
            serverMtime = 1L,
            downloaded = false,
        )
        db.orations().insert(deletingRow)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        server.onDownloadAudio = { _, dest, _ ->
            dest.parentFile?.mkdirs()
            dest.writeText("temp")
            started.complete(Unit)
            try {
                CompletableDeferred<Unit>().await()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val job = async { coord.download(OrationIdentity(deletingRow.id, deletingRow.createdAt)) }
        started.await()
        narrationFacts.value = NarrationFacts(deletingIds = setOf("o-del"))
        withTimeout(2_000) { cancelled.await() }
        assertTrue(job.await().isFailure)
        assertFalse(File(filesDir, "orations/o-del/audio.aac").exists())
        assertEquals(0, db.joblog().count("o-del", "downloaded"))

        // Case 2: Row deleted from Room right before promotion -> zero-row rollback cleans ONLY attempt-owned files
        narrationFacts.value = NarrationFacts()
        val ghostRow = deletingRow.copy(id = "o-ghost", serverName = "ghost.aac")
        db.orations().insert(ghostRow)
        val existingUnrelated = File(filesDir, "orations/o-ghost/keep.txt").apply {
            parentFile?.mkdirs()
            writeText("keep-me")
        }
        server.onDownloadAudio = { _, dest, _ ->
            dest.parentFile?.mkdirs()
            dest.writeBytes(byteArrayOf(9, 9, 9))
            // Delete DB row right before download finishes so setDownloaded returns 0 rows.
            db.orations().delete("o-ghost")
        }
        server.onDownloadText = { _, dest ->
            dest.parentFile?.mkdirs()
            dest.writeText("ghost text")
            true
        }
        val ghostRes = coord.download(OrationIdentity(ghostRow.id, ghostRow.createdAt))
        assertTrue(ghostRes.isFailure)
        assertFalse(File(filesDir, "orations/o-ghost/audio.aac").exists())
        assertFalse(File(filesDir, "orations/o-ghost/source.md").exists())
        assertTrue(existingUnrelated.exists())
        assertEquals(0, db.joblog().count("o-ghost", "downloaded"))
    }

    @Test
    fun `server narration pulls a fresh Library after an older snapshot`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val coord = buildCoordinator(ioDispatcher = dispatcher)
            assertTrue(coord.connect("https://example.test", "reader@example.com", "pw").isSuccess)
            assertTrue(coord.refreshAccount().isSuccess)
            val oldSnapshotTaken = CompletableDeferred<Unit>()
            val releaseOldSnapshot = CompletableDeferred<Unit>()
            val terminalPoll = CompletableDeferred<Unit>()
            val pulls = mutableListOf<String>()
            server.onLibrary = { token ->
                pulls += token
                if (pulls.size == 1) {
                    oldSnapshotTaken.complete(Unit)
                    releaseOldSnapshot.await()
                    emptyList()
                } else {
                    listOf(RemoteEntry("new.aac", "New oration", 10, 2, "onyx", 4096, 2, 123, true))
                }
            }
            server.onJobStatus = {
                terminalPoll.complete(Unit)
                ServerJob("done", 100, "new.aac", null)
            }

            try {
                val oldSync = async { coord.syncNow() }
                try {
                    withTimeout(2_000) { oldSnapshotTaken.await() }
                    coord.submitNarration("Faux document", "New oration")
                    withTimeout(2_000) { terminalPoll.await() }
                    // The dispatcher drains the poll handler before the older pull can finish.
                    withContext(dispatcher) { assertEquals(1, pulls.size) }
                } finally {
                    releaseOldSnapshot.complete(Unit)
                }
                assertTrue(oldSync.await().isSuccess)
                val completed = withTimeout(2_000) {
                    coord.state.first { it.serverNarration is ServerNarrationState.Completed }
                }.serverNarration as ServerNarrationState.Completed
                assertEquals("new.aac", completed.name)
                assertNull(completed.syncError)
                assertEquals(listOf("tok-reader@example.com", "tok-reader@example.com"), pulls)
                assertEquals("New oration", db.orations().byServerName("new.aac")?.title)
            } finally {
                coord.shutdown().await()
            }
        }
    }

    @Test
    fun `server narration state machine reconciles on done and fails loudly on bad terminal or poll errors`() = runBlocking {
        val coord = buildCoordinator(pollIntervalMs = 5L, maxPollFailures = 3)
        coord.awaitInitialized()
        coord.connect("http://s", "a@example.com", "pw")
        assertTrue(coord.refreshAccount().isSuccess)

        // 1. Success path: transient failures reset after a good poll, then "done" + name triggers syncNow
        val pollSeq = ArrayDeque(
            listOf<Result<ServerJob>>(
                Result.failure(IOException("flaky 1")),
                Result.failure(IOException("flaky 2")),
                Result.success(ServerJob("running", 40, null, null)),
                Result.failure(IOException("flaky 3")),
                Result.success(ServerJob("done", 100, "nar.aac", null)),
            ),
        )
        server.onJobStatus = { pollSeq.removeFirst().getOrThrow() }
        server.libraryEntries = listOf(RemoteEntry("nar.aac", "Server Story", 120, 30, "onyx", 4096, 30, 888L, true))

        val req1 = coord.submitNarration("hello world", "Server Story")
        withTimeout(2_000) {
            while (coord.state.value.serverNarration !is ServerNarrationState.Completed) {
                kotlinx.coroutines.delay(5)
            }
        }
        val doneState = coord.state.value.serverNarration as ServerNarrationState.Completed
        assertEquals(req1, doneState.requestId)
        assertEquals("nar.aac", doneState.name)
        assertEquals("Server Story", db.orations().byServerName("nar.aac")?.title)
        coord.acknowledgeServerNarration(req1)
        assertEquals(ServerNarrationState.Idle, coord.state.value.serverNarration)

        server.onJobStatus = { ServerJob("done", 100, "nar.aac", null) }
        server.onLibrary = { throw IOException("Library unavailable") }
        val warningRequest = coord.submitNarration("Faux document", "With warning")
        val warning = withTimeout(2_000) {
            coord.state.first { it.serverNarration is ServerNarrationState.Completed }.serverNarration
        }
        assertEquals(ServerNarrationState.Completed(warningRequest, "nar.aac", "Library unavailable"), warning)
        assertTrue(coord.acknowledgeServerNarration(warningRequest))

        // 2. Loud failures across all edge conditions
        val failureCases = listOf<() -> ServerJob>(
            { ServerJob("stopped", 20, null, null) },
            { ServerJob("error", 20, null, null) }, // null error must still fail loudly
            { ServerJob("done", 100, null, null) }, // done without name
            { ServerJob("mystery", 10, null, null) }, // unrecognized status
            { throw ApiException(404, "missing") },
            { throw IOException("down") }, // hits maxPollFailures = 3
        )
        for (caseFn in failureCases) {
            server.onJobStatus = { caseFn() }
            val req = coord.submitNarration("body", "Case")
            withTimeout(2_000) {
                while (coord.state.value.serverNarration !is ServerNarrationState.Failed) {
                    kotlinx.coroutines.delay(5)
                }
            }
            val failed = coord.state.value.serverNarration as ServerNarrationState.Failed
            assertEquals(req, failed.requestId)
            assertTrue(failed.message.isNotBlank())
            coord.acknowledgeServerNarration(req)
        }

        // 3. 401 expires session and terminates loudly
        server.onJobStatus = { throw UnauthorizedApiException("expired") }
        val expiredId = coord.submitNarration("body", "Auth Fail")
        withTimeout(2_000) {
            while (coord.state.value.serverNarration !is ServerNarrationState.Failed) {
                kotlinx.coroutines.delay(5)
            }
        }
        assertNull(coord.state.value.accountEmail)
        assertEquals(
            ServerNarrationState.Failed(expiredId, "Session expired - reconnect your account."),
            coord.state.value.serverNarration,
        )
        withTimeout(2_000) { while (store.load() != null) kotlinx.coroutines.delay(5) }
        assertNull(store.load())
    }

    @Test
    fun `a superseded reservation sends no POST and rejection preserves the current request`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val coord = buildCoordinator(ioDispatcher = dispatcher)
            assertTrue(coord.connect("https://example.test", "user@example.com", "pw").isSuccess)
            assertTrue(coord.refreshAccount().isSuccess)
            try {
                val (first, second) = withContext(dispatcher) {
                    val first = coord.submitNarration("first text", "First")
                    assertEquals(ServerNarrationState.Progress(first, 0), coord.state.value.serverNarration)
                    val invalid = coord.serverSelection().copy(voice = "af_heart")
                    val rejected = coord.narrateOnServer("invalid text", "Invalid", invalid)
                    assertTrue(rejected is ServerNarrationAdmission.Rejected)
                    assertEquals(ServerNarrationState.Progress(first, 0), coord.state.value.serverNarration)
                    val second = coord.submitNarration("second text", "Second")
                    assertTrue(server.narrationPosts.isEmpty())
                    first to second
                }
                org.junit.Assert.assertNotEquals(first, second)
                val done = withTimeout(2_000) {
                    coord.state.first { it.serverNarration is ServerNarrationState.Completed }
                }
                assertEquals(second, done.serverNarration.requestIdOrNull)
                assertEquals(
                    listOf(NarrationPost("tok-user@example.com", "second text", "onyx", "Second")),
                    server.narrationPosts,
                )
                assertFalse(coord.acknowledgeServerNarration(first))
                assertEquals(done.serverNarration, coord.state.value.serverNarration)
                assertTrue(coord.acknowledgeServerNarration(second))
            } finally {
                coord.shutdown().await()
            }
        }
    }

    @Test
    fun `a same-email reconnect rejects the old offer and ignores its late capability response`() = runBlocking {
        val coord = buildCoordinator()
        assertTrue(coord.connect("https://example.test", "reader@example.com", "pw").isSuccess)
        assertTrue(coord.refreshAccount().isSuccess)
        val oldSelection = coord.serverSelection()
        val oldProbeStarted = CompletableDeferred<Unit>()
        val releaseOldProbe = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        server.onAccount = {
            if (calls.incrementAndGet() == 1) {
                withContext(NonCancellable) {
                    oldProbeStarted.complete(Unit)
                    releaseOldProbe.await()
                    ServerAccount("reader@example.com", true, listOf("echo"), "echo")
                }
            } else {
                ServerAccount("reader@example.com", true, listOf("onyx", "alloy"), "alloy")
            }
        }
        val oldProbe = async { runCatching { coord.refreshAccount(force = true) } }
        try {
            withTimeout(2_000) { oldProbeStarted.await() }
            val reconnect = async { coord.connect("https://example.test", "reader@example.com", "pw") }
            try {
                withTimeout(2_000) { coord.state.first { it.connectionId != oldSelection.connectionId } }
                assertNull(coord.state.value.serverNarrationOffer)
                assertTrue(coord.refreshAccount().isSuccess)
                assertTrue(coord.narrateOnServer("Old text", "Old choice", oldSelection) is ServerNarrationAdmission.Rejected)
                assertTrue(server.narrationPosts.isEmpty())
            } finally {
                releaseOldProbe.complete(Unit)
                assertTrue(reconnect.await().isSuccess)
            }
        } finally {
            releaseOldProbe.complete(Unit)
        }
        oldProbe.await()
        assertEquals(listOf("onyx", "alloy"), coord.state.value.serverNarrationOffer?.voices)
        val selection = coord.serverSelection("alloy")
        assertTrue(coord.narrateOnServer("New text", "New choice", selection) is ServerNarrationAdmission.Accepted)
        withTimeout(2_000) { coord.state.first { it.serverNarration is ServerNarrationState.Completed } }
        assertEquals(listOf(NarrationPost("tok-reader@example.com", "New text", "alloy", "New choice")), server.narrationPosts)
    }

    @Test
    fun `an older capability response cannot restore eligibility on the same connection`() = runBlocking {
        val coord = buildCoordinator()
        val email = "reader@example.com"
        assertTrue(coord.connect("https://example.test", email, "pw").isSuccess)
        val olderProbeStarted = CompletableDeferred<Unit>()
        val releaseOlderProbe = CompletableDeferred<Unit>()
        val probes = AtomicInteger()
        server.onAccount = {
            if (probes.incrementAndGet() == 1) {
                olderProbeStarted.complete(Unit)
                releaseOlderProbe.await()
                ServerAccount(email, true, listOf("onyx"), "onyx")
            } else {
                ServerAccount(email, false, emptyList(), "af_heart")
            }
        }

        val olderProbe = async { coord.refreshAccount() }
        try {
            withTimeout(2_000) { olderProbeStarted.await() }
            assertTrue(withTimeout(2_000) { coord.refreshAccount() }.isSuccess)
            assertNull(coord.state.value.serverNarrationOffer)
        } finally {
            releaseOlderProbe.complete(Unit)
        }
        withTimeout(2_000) { olderProbe.await() }
        assertNull(coord.state.value.serverNarrationOffer)
    }

    @Test
    fun `a late named poll cannot reconcile or complete a replacement request`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val coord = buildCoordinator(ioDispatcher = dispatcher)
            assertTrue(coord.connect("https://example.test", "reader@example.com", "pw").isSuccess)
            assertTrue(coord.refreshAccount().isSuccess)
            val firstPollStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val secondPollStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val pulls = AtomicInteger()
            server.onLibrary = {
                pulls.incrementAndGet()
                listOf(RemoteEntry("new.aac", "New oration", 10, 2, "onyx", 4096, 2, 123, true))
            }
            server.onJobStatus = { submittedTitle ->
                if (submittedTitle == "First") {
                    withContext(NonCancellable) {
                        firstPollStarted.complete(Unit)
                        releaseFirst.await()
                        ServerJob("done", 100, "old.aac", null)
                    }
                } else {
                    secondPollStarted.complete(Unit)
                    releaseSecond.await()
                    ServerJob("done", 100, "new.aac", null)
                }
            }
            try {
                val first = coord.submitNarration("First body", "First")
                withTimeout(2_000) { firstPollStarted.await() }
                val second = coord.submitNarration("Second body", "Second")
                withTimeout(2_000) { secondPollStarted.await() }
                releaseFirst.complete(Unit)
                withContext(dispatcher) {
                    assertEquals(0, pulls.get())
                    assertEquals(ServerNarrationState.Progress(second, 0), coord.state.value.serverNarration)
                }
                releaseSecond.complete(Unit)
                val done = withTimeout(2_000) {
                    coord.state.first { it.serverNarration is ServerNarrationState.Completed }.serverNarration
                }
                assertEquals(ServerNarrationState.Completed(second, "new.aac"), done)
                assertFalse(coord.acknowledgeServerNarration(first))
                assertEquals(1, pulls.get())
                assertEquals("New oration", db.orations().byServerName("new.aac")?.title)
            } finally {
                releaseFirst.complete(Unit)
                coord.shutdown().await()
            }
        }
    }

    @Test
    fun `a capability change before dispatch rejects a reserved server submission`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val coord = buildCoordinator(ioDispatcher = dispatcher)
            assertTrue(coord.connect("https://example.test", "reader@example.com", "pw").isSuccess)
            assertTrue(coord.refreshAccount().isSuccess)
            val probeStarted = CompletableDeferred<Unit>()
            val probeResponse = CompletableDeferred<ServerAccount>()
            server.onAccount = {
                probeStarted.complete(Unit)
                probeResponse.await()
            }
            try {
                val refresh = async { coord.refreshAccount(force = true) }
                withTimeout(2_000) { probeStarted.await() }
                val request = withContext(dispatcher) {
                    probeResponse.complete(ServerAccount("reader@example.com", true, emptyList(), "af_heart"))
                    coord.submitNarration("Faux document", "Reserved")
                }
                assertTrue(refresh.await().isSuccess)
                val failed = withTimeout(2_000) {
                    coord.state.first { it.serverNarration is ServerNarrationState.Failed }
                }
                assertEquals(request, failed.serverNarration.requestIdOrNull)
                assertNull(failed.serverNarrationOffer)
                assertTrue(server.narrationPosts.isEmpty())
                withContext(dispatcher) {
                    val failures = db.joblog().recent().filter { it.title == "Reserved" && it.event == "error" }
                    assertEquals(1, failures.size)
                }
            } finally {
                coord.shutdown().await()
            }
        }
    }

    @Test
    fun `withdrawn voice requires fresh opt-in after it returns`() = runBlocking {
        val coord = buildCoordinator()
        val email = "reader@example.com"
        assertTrue(coord.connect("https://example.test", email, "pw").isSuccess)
        assertTrue(coord.refreshAccount().isSuccess)
        val oldSelection = coord.serverSelection("onyx")

        server.onAccount = { ServerAccount(email, true, listOf("alloy"), "alloy") }
        assertTrue(coord.refreshAccount(force = true).isSuccess)
        assertEquals(listOf("alloy"), coord.state.value.serverNarrationOffer?.voices)

        server.onAccount = { ServerAccount(email, true, listOf("onyx"), "onyx") }
        assertTrue(coord.refreshAccount(force = true).isSuccess)
        assertEquals(listOf("onyx"), coord.state.value.serverNarrationOffer?.voices)

        val admission = coord.narrateOnServer("A draft", "Draft", oldSelection)
        assertTrue(admission is ServerNarrationAdmission.Rejected)
        assertTrue(server.narrationPosts.isEmpty())
    }

    @Test
    fun `a replaced request waiting for an older Library pull never starts a fresh pull`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val coord = buildCoordinator(ioDispatcher = dispatcher)
            assertTrue(coord.connect("https://example.test", "reader@example.com", "pw").isSuccess)
            assertTrue(coord.refreshAccount().isSuccess)
            val oldPullStarted = CompletableDeferred<Unit>()
            val releaseOldPull = CompletableDeferred<Unit>()
            val terminalPoll = CompletableDeferred<Unit>()
            val pulls = AtomicInteger()
            server.onLibrary = {
                pulls.incrementAndGet()
                oldPullStarted.complete(Unit)
                releaseOldPull.await()
                emptyList()
            }
            server.onJobStatus = { submittedTitle ->
                if (submittedTitle == "First") {
                    terminalPoll.complete(Unit)
                    ServerJob("done", 100, "first.aac", null)
                } else {
                    ServerJob("stopped", 0, null, null)
                }
            }
            try {
                val oldPull = async { coord.syncNow() }
                try {
                    withTimeout(2_000) { oldPullStarted.await() }
                    coord.submitNarration("First body", "First")
                    withTimeout(2_000) { terminalPoll.await() }
                    val second = withContext(dispatcher) { coord.submitNarration("Second body", "Second") }
                    val failed = withTimeout(2_000) {
                        coord.state.first { it.serverNarration is ServerNarrationState.Failed }
                    }
                    assertEquals(second, failed.serverNarration.requestIdOrNull)
                    assertTrue(failed.syncingLibrary)
                } finally {
                    releaseOldPull.complete(Unit)
                }
                assertTrue(oldPull.await().isSuccess)
                withContext(dispatcher) { assertEquals(1, pulls.get()) }
                assertNull(db.orations().byServerName("first.aac"))
            } finally {
                coord.shutdown().await()
            }
        }
    }

    @Test
    fun `stale epoch reconciliation finally must not clear newer epoch syncingLibrary`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        assertTrue(coord.connect("https://example.test", "one@example.com", "pw").isSuccess)

        val epoch1Entered = CompletableDeferred<Unit>()
        val releaseEpoch1Unwind = CompletableDeferred<Unit>()
        val epoch2Entered = CompletableDeferred<Unit>()
        val releaseEpoch2 = CompletableDeferred<Unit>()
        server.onLibrary = { token ->
            if (token == "tok-one@example.com") {
                epoch1Entered.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        releaseEpoch1Unwind.await()
                    }
                }
                emptyList()
            } else {
                epoch2Entered.complete(Unit)
                releaseEpoch2.await()
                emptyList()
            }
        }

        val sync1 = async { coord.syncNow() }
        withTimeout(2_000) { epoch1Entered.await() }

        val connect2 = async { coord.connect("https://example.test", "two@example.com", "pw") }
        withTimeout(2_000) {
            while (coord.state.value.accountEmail != "two@example.com") kotlinx.coroutines.delay(5)
        }

        val sync2 = async { coord.syncNow() }
        withTimeout(2_000) { epoch2Entered.await() }
        assertTrue(coord.state.value.syncingLibrary)

        releaseEpoch1Unwind.complete(Unit)
        withTimeout(2_000) { sync1.await() }
        withTimeout(2_000) { connect2.await() }

        try {
            assertTrue(coord.state.value.syncingLibrary)
        } finally {
            releaseEpoch2.complete(Unit)
            sync2.await()
        }
    }

    @Test
    fun `expired epoch sync cleanup does not clear newer epoch syncingLibrary flag`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        assertTrue(coord.connect("https://s1.example.test", "a@example.com", "pw1").isSuccess)
        val sync1Entered = CompletableDeferred<Unit>()
        val releaseSync1 = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val sync2Entered = CompletableDeferred<Unit>()
        val releaseSync2 = CompletableDeferred<Unit>()
        server.onLibrary = { token ->
            if (token == "tok-a@example.com") {
                sync1Entered.complete(Unit)
                try {
                    releaseSync1.await()
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        releaseCleanup.await()
                    }
                }
                emptyList()
            } else {
                sync2Entered.complete(Unit)
                releaseSync2.await()
                emptyList()
            }
        }
        val sync1 = async { coord.syncNow() }
        withTimeout(2_000) { sync1Entered.await() }
        server.onJobStatus = { throw UnauthorizedApiException("expired") }
        assertTrue(coord.refreshAccount().isSuccess)
        coord.submitNarration("x", "X")
        withTimeout(2_000) { while (coord.state.value.accountEmail != null) kotlinx.coroutines.delay(5) }
        assertTrue(coord.connect("https://s2.example.test", "b@example.com", "pw2").isSuccess)
        val sync2 = async { coord.syncNow() }
        withTimeout(2_000) { sync2Entered.await() }
        assertTrue(coord.state.value.syncingLibrary)
        releaseCleanup.complete(Unit)
        withTimeout(2_000) { sync1.await() }
        try {
            assertTrue("Stale epoch cleared active epoch syncingLibrary", coord.state.value.syncingLibrary)
        } finally {
            releaseSync2.complete(Unit)
            sync2.await()
        }
    }

    @Test
    fun `401 during post-rename refresh does not overwrite expired state with accountSyncStatus`() = runBlocking {
        val coord = buildCoordinator()
        coord.awaitInitialized()
        assertTrue(coord.connect("https://example.test", "user@example.com", "pw").isSuccess)

        val remote = RemoteEntry("remote.aac", "Remote Title", 10, 5, "onyx", 100, 5, 100L, false)
        db.orations().insert(
            OrationEntity(
                id = "o1",
                title = "Local Rename",
                status = "COMPLETE",
                voiceId = "af_heart",
                words = 10,
                chunksTotal = null,
                audioBytes = 100,
                createdAt = 1_000L,
                updatedAt = 200_000L,
                serverName = "remote.aac",
                serverMtime = 100L,
                downloaded = false,
            ),
        )
        val calls = AtomicInteger(0)
        server.onLibrary = {
            if (calls.incrementAndGet() == 1) listOf(remote) else throw UnauthorizedApiException("expired")
        }

        coord.syncNow()

        assertNull(coord.state.value.accountEmail)
        assertNull(coord.state.value.accountSyncStatus)
    }

    @Test
    fun `upload dispatches missing audio check onto ioDispatcher off caller thread`() = runBlocking {
        val ioDispatches = AtomicInteger(0)
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val ioThreadName = "test-io-worker"
        val worker = java.util.concurrent.Executor { cmd ->
            ioDispatches.incrementAndGet()
            exec.execute {
                val prev = Thread.currentThread().name
                Thread.currentThread().name = ioThreadName
                try {
                    cmd.run()
                } finally {
                    Thread.currentThread().name = prev
                }
            }
        }.asCoroutineDispatcher()
        val coord = RealSyncCoordinator(
            db = db,
            filesDir = filesDir,
            api = server,
            credentials = store,
            narrationFacts = narrationFacts,
            publication = publication,
            ioDispatcher = worker,
            clock = { nowMs },
            idGenerator = { "id-${nextId.getAndIncrement()}" },
        ).also { coordinators.add(it) }
        try {
            coord.awaitInitialized()
            assertTrue(coord.connect("http://s", "a@example.com", "pw").isSuccess)
            val before = ioDispatches.get()
            val row = OrationEntity(
                id = "o-missing",
                title = "Missing",
                status = "COMPLETE",
                voiceId = "af_heart",
                words = 5,
                chunksTotal = null,
                audioBytes = 10,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                downloaded = true,
            )
            db.orations().insert(row)
            val res = coord.upload(row.id, row.createdAt)
            assertEquals("no audio to upload", res.exceptionOrNull()?.message)
            assertTrue("Expected upload missing-audio check to dispatch to ioDispatcher", ioDispatches.get() > before)
        } finally {
            coordinators.remove(coord)
            coord.shutdown().await()
            exec.shutdownNow()
        }
    }

    private class InMemoryCredentialStore : CredentialStore {
        private var current: SyncCredentials? = null
        override fun load(): SyncCredentials? = synchronized(this) { current }
        override fun save(credentials: SyncCredentials) = synchronized(this) { current = credentials }
        override fun clear() = synchronized(this) { current = null }
    }

    private data class UploadRequest(val name: String, val metaJson: String)
    private data class NarrationPost(val token: String, val text: String, val voice: String, val title: String)

    private class FakeRemoteServer : RemoteServer {
        var libraryEntries: List<RemoteEntry> = emptyList()
        val renames = CopyOnWriteArrayList<Pair<String, String>>()
        val uploads = CopyOnWriteArrayList<UploadRequest>()
        val narrationPosts = CopyOnWriteArrayList<NarrationPost>()
        var onTokenRequested: (suspend (String) -> Unit)? = null
        var onAccount: (suspend (String) -> ServerAccount)? = null
        var onLibrary: (suspend (String) -> List<RemoteEntry>)? = null
        var onDownloadAudio: (suspend (String, File, (Long) -> Unit) -> Unit)? = null
        var onDownloadText: (suspend (String, File) -> Boolean)? = null
        var onUpload: (suspend (String) -> Boolean)? = null
        var onRename: (suspend (String) -> Unit)? = null
        var onJobStatus: (suspend (String) -> ServerJob)? = null

        override suspend fun requestToken(serverUrl: String, email: String, password: String, label: String): String {
            onTokenRequested?.invoke(email)
            return "tok-$email"
        }

        override suspend fun account(serverUrl: String, token: String): ServerAccount =
            onAccount?.invoke(token) ?: ServerAccount(token.removePrefix("tok-"), true, listOf("onyx"), "onyx")

        override suspend fun library(serverUrl: String, token: String): List<RemoteEntry> =
            onLibrary?.invoke(token) ?: libraryEntries

        override suspend fun downloadAudio(
            serverUrl: String,
            token: String,
            name: String,
            dest: File,
            onBytes: ((Long) -> Unit)?,
        ) {
            val hook = onDownloadAudio
            if (hook != null) {
                hook(name, dest, onBytes ?: {})
                onBytes?.invoke(dest.length())
            } else {
                dest.parentFile?.mkdirs()
                dest.writeBytes(byteArrayOf(1, 2, 3))
                onBytes?.invoke(3L)
            }
        }

        override suspend fun downloadText(serverUrl: String, token: String, name: String, dest: File): Boolean =
            onDownloadText?.invoke(name, dest) ?: false

        override suspend fun upload(
            serverUrl: String,
            token: String,
            name: String,
            audio: File,
            text: File?,
            metaJson: String,
            ifNoneMatch: Boolean,
        ): Boolean {
            uploads.add(UploadRequest(name, metaJson))
            return onUpload?.invoke(name) ?: true
        }

        override suspend fun rename(serverUrl: String, token: String, name: String, title: String) {
            renames.add(name to title)
            onRename?.invoke(name)
        }

        override suspend fun narrate(serverUrl: String, token: String, text: String, voice: String, title: String): String {
            narrationPosts.add(NarrationPost(token, text, voice, title))
            return title
        }

        override suspend fun jobStatus(serverUrl: String, token: String, jobId: String): ServerJob =
            onJobStatus?.invoke(jobId) ?: ServerJob("done", 100, "nar.aac", null)
    }
}
