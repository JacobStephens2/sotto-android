package page.stephens.sotto.shell.ui

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import page.stephens.sotto.engine.store.OrationEntity
import page.stephens.sotto.engine.store.OrationIdentity
import page.stephens.sotto.engine.store.SottoDatabase
import page.stephens.sotto.shell.service.NarrationCoordinatorProvider
import page.stephens.sotto.shell.sync.CredentialStore
import page.stephens.sotto.shell.sync.RealSyncCoordinator
import page.stephens.sotto.shell.sync.RemoteServer
import page.stephens.sotto.shell.sync.ServerAccount
import page.stephens.sotto.shell.sync.ServerNarrationAdmission
import page.stephens.sotto.shell.sync.ServerNarrationOffer
import page.stephens.sotto.shell.sync.ServerNarrationSelection
import page.stephens.sotto.shell.sync.ServerNarrationState
import page.stephens.sotto.shell.sync.SottoApi
import page.stephens.sotto.shell.sync.SyncConnectionId
import page.stephens.sotto.shell.sync.SyncCoordinator
import page.stephens.sotto.shell.sync.SyncCoordinatorProvider
import page.stephens.sotto.shell.sync.SyncCredentials
import page.stephens.sotto.shell.sync.SyncState
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class SyncUiTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var app: Context
    private lateinit var fake: FakeSyncCoordinator

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        fake = FakeSyncCoordinator()
        SyncCoordinatorProvider.setForTest(fake)
        ShadowToast.reset()
    }

    @After
    fun tearDown() {
        runBlocking(Dispatchers.IO) {
            SyncCoordinatorProvider.shutdownForTest()?.await()
            NarrationCoordinatorProvider.shutdownForTest()?.await()
            SottoDatabase.open(app).clearAllTables()
            File(app.filesDir, "orations").deleteRecursively()
        }
    }

    @Test
    fun `account connects, survives activity recreation, syncs across recreate, and disconnects off-main`() {
        ActivityScenario.launch(SottoActivity::class.java).use { scenario ->
            compose.onNodeWithText("Account").performClick()
            compose.waitForIdle()

            compose.onNodeWithText("Email").performTextInput("reader@example.com")
            compose.onNodeWithText("Password").performTextInput("secret")
            compose.onNodeWithText("Connect").performClick()
            compose.waitForIdle()

            compose.onNodeWithText("Connected as reader@example.com").assertIsDisplayed()

            // Recreate Activity while on Account screen; screen and status must persist.
            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithText("Connected as reader@example.com").assertIsDisplayed()
            compose.onNodeWithText("Connected as reader@example.com", substring = true).assertIsDisplayed()

            // Sync now mid-flight survives recreate() and surfaces completion text on the recreated Activity.
            val syncGate = CompletableDeferred<Result<String>>()
            fake.nextSyncResult = { syncGate.await() }
            compose.onNodeWithText("Sync now").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Syncing...").assertIsNotEnabled()

            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithText("Syncing...").assertIsNotEnabled()

            syncGate.complete(Result.success("Synced: 2 new from server, 0 renamed here, 0 renamed there"))
            fake.setAccountSyncStatus("Synced: 2 new from server, 0 renamed here, 0 renamed there")
            compose.waitForIdle()
            compose.onNodeWithText("Synced: 2 new from server", substring = true).assertIsDisplayed()

            // Disconnect suspends on coordinator off-main and persists Disconnected. across recreate().
            compose.onNodeWithText("Disconnect").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Connect").assertIsDisplayed()
            compose.onNodeWithText("Disconnected.").assertIsDisplayed()

            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithText("Connect").assertIsDisplayed()
            compose.onNodeWithText("Disconnected.").assertIsDisplayed()
        }
    }

    @Test
    fun `library shows download progress across recreation, failure toasts, and syncNow feedback`() {
        val row = OrationEntity(
            id = "srv-1",
            title = "Server Book",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 100,
            chunksTotal = null,
            audioBytes = 4096,
            audioDurationMs = 60_000,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            serverName = "book.aac",
            serverMtime = 10L,
            downloaded = false,
        )
        runBlocking(Dispatchers.IO) { SottoDatabase.open(app).orations().insert(row) }

        ActivityScenario.launch(SottoActivity::class.java).use { scenario ->
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Server Book").fetchSemanticsNodes().isNotEmpty()
            }

            // Unauthenticated Library refresh shows clear guidance Toast.
            compose.onNodeWithText("Library").performClick()
            ShadowLooper.idleMainLooper()
            assertEquals("Connect your account first (Account)", ShadowToast.getTextOfLatestToast())

            // Connected Library refresh surfaces summary Toast.
            fake.setConnected("reader@example.com")
            fake.nextSyncResult = { Result.success("Synced: 1 new from server, 0 renamed here, 0 renamed there") }
            compose.onNodeWithText("Library").performClick()
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            assertTrue(ShadowToast.getTextOfLatestToast().orEmpty().contains("Synced: 1 new"))

            // Tap server-only item -> coordinator shows download progress even across Activity recreate().
            val dlGate = CompletableDeferred<Result<Unit>>()
            val originalIdentity = OrationIdentity(row.id, row.createdAt)
            fake.nextDownload = { requested ->
                assertEquals(originalIdentity, requested)
                fake.setDownloadPct(requested, 45)
                dlGate.await()
            }
            compose.onNodeWithText("Server Book").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Downloading · 45%").assertIsDisplayed()

            scenario.recreate()
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Downloading · 45%").fetchSemanticsNodes().isNotEmpty()
            }

            // Duplicate tap during active download is ignored; progress clears when download ends.
            compose.onNodeWithText("Server Book").performClick()
            compose.waitForIdle()
            assertEquals(1, fake.downloadCalls.get())

            val replacement = row.copy(title = "Replacement Book", createdAt = 2_000L)
            runBlocking(Dispatchers.IO) { SottoDatabase.open(app).orations().update(replacement) }
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Replacement Book").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Downloading · 45%").assertDoesNotExist()
            val replacementIdentity = OrationIdentity(replacement.id, replacement.createdAt)
            val replacementGate = CompletableDeferred<Result<Unit>>()
            fake.nextDownload = { requested ->
                assertEquals(replacementIdentity, requested)
                fake.setDownloadPct(requested, 60)
                replacementGate.await()
            }
            compose.onNodeWithText("Replacement Book").performClick()
            compose.waitForIdle()
            assertEquals("Replacement tap should start its own download", 2, fake.downloadCalls.get())
            compose.onNodeWithText("Downloading · 60%").assertIsDisplayed()
            compose.onNodeWithText("Downloading · 45%").assertDoesNotExist()

            dlGate.complete(Result.success(Unit))
            replacementGate.complete(Result.success(Unit))
            fake.clearDownload(originalIdentity)
            fake.clearDownload(replacementIdentity)
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Downloading · 60%").fetchSemanticsNodes().isEmpty()
            }

            // A failing download on the active Activity surfaces a Download failed Toast.
            fake.nextDownload = { Result.failure(IOException("network dropped")) }
            compose.onNodeWithText("Replacement Book").performClick()
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            assertTrue(ShadowToast.getTextOfLatestToast().orEmpty().contains("Download failed: network dropped"))
        }
    }

    @Test
    fun `open oration sheet follows upload progress and removes the linked action`() {
        val localRow = OrationEntity(
            id = "loc-1",
            title = "Local Essay",
            status = "COMPLETE",
            voiceId = "af_heart",
            words = 80,
            chunksTotal = 1,
            chunksDone = 1,
            audioBytes = 2048,
            audioDurationMs = 15_000,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            downloaded = true,
        )
        val dao = SottoDatabase.open(app).orations()
        runBlocking(Dispatchers.IO) { dao.insert(localRow) }
        fake.setConnected("reader@example.com")

        ActivityScenario.launch(SottoActivity::class.java).use {
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Local Essay").fetchSemanticsNodes().isNotEmpty()
            }

            fake.nextUpload = { Result.failure(IOException("network dropped")) }
            compose.onNodeWithText("Local Essay").performTouchInput { longClick() }
            compose.onNodeWithText("Upload to account").performClick()
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            assertEquals("Upload failed: network dropped", ShadowToast.getTextOfLatestToast())

            val uploadGate = CompletableDeferred<Result<String>>()
            fake.nextUpload = {
                fake.setUploading(localRow, true)
                uploadGate.await()
            }

            // Starting the upload dismisses the sheet.
            compose.onNodeWithText("Local Essay").performTouchInput { longClick() }
            compose.waitForIdle()
            compose.onNodeWithText("Upload to account").performClick()
            compose.waitForIdle()
            assertEquals(2, fake.uploadCalls.get())
            assertEquals(OrationIdentity(localRow.id, localRow.createdAt), fake.lastUpload)

            // Opening sheet while still uploading renders Uploading... and disables duplicate clicks.
            compose.onNodeWithText("Local Essay").performTouchInput { longClick() }
            compose.waitForIdle()
            compose.onNodeWithText("Uploading...").assertIsNotEnabled().performClick()
            compose.waitForIdle()
            assertEquals(2, fake.uploadCalls.get())

            // Finishing upload shows success Toast.
            runBlocking(Dispatchers.IO) { dao.markSynced(localRow.id, "local-essay.aac", 10L) }
            fake.setUploading(localRow, false)
            uploadGate.complete(Result.success("Uploaded as local-essay.aac"))
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            assertEquals("Uploaded as local-essay.aac", ShadowToast.getTextOfLatestToast())
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("synced", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Export audio").assertIsDisplayed()
            compose.onNodeWithText("Uploading...").assertDoesNotExist()
            compose.onNodeWithText("Upload to account").assertDoesNotExist()
        }
    }

    @Test
    fun `open oration sheet follows a rename and closes on replacement or removal`() {
        val row = OrationEntity(
            "gate", "Gate Essay", "COMPLETE", "af_heart", 80, 1,
            createdAt = 1_000L, updatedAt = 1_000L,
        )
        val db = SottoDatabase.open(app)
        val dao = db.orations()
        runBlocking(Dispatchers.IO) { dao.insert(row) }
        fake.setConnected("reader@example.com")

        ActivityScenario.launch(SottoActivity::class.java).use {
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText(row.title).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(row.title).performTouchInput { longClick() }

            runBlocking(Dispatchers.IO) { dao.rename(row.id, "Renamed Essay", 2_000L) }
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Renamed Essay").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("View source text").performClick()
            assertEquals(2, compose.onAllNodesWithText("Renamed Essay").fetchSemanticsNodes().size)
            compose.onNodeWithText("Close").performClick()

            fake.setUploading(row, true)
            compose.onNodeWithText("Renamed Essay").performTouchInput { longClick() }
            compose.onNodeWithText("Export audio").assertIsDisplayed()
            compose.onNodeWithText("Uploading...").assertIsNotEnabled()
            runBlocking(Dispatchers.IO) {
                db.runInTransaction {
                    dao.delete(row.id)
                    dao.insert(row.copy(title = "Replacement Essay", createdAt = 3_000L))
                }
            }
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Replacement Essay").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Export audio").assertDoesNotExist()

            compose.onNodeWithText("Replacement Essay").performTouchInput { longClick() }
            compose.onNodeWithText("Export audio").assertIsDisplayed()
            compose.onNodeWithText("Uploading...").assertDoesNotExist()
            compose.onNodeWithText("Upload to account").assertIsNotEnabled()
            runBlocking(Dispatchers.IO) { dao.delete(row.id) }
            compose.waitUntil(3_000) {
                compose.onAllNodesWithText("Replacement Essay").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Export audio").assertDoesNotExist()
        }
    }

    @Test
    fun `confirm clears opt-in after reconnecting to the same account`() {
        val account = ServerAccount("reader@example.com", true, listOf("onyx"), "onyx")
        fake.setConnected(account.email, account)
        ActivityScenario.launch<SottoActivity>(sharedDraft()).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Narrate").assertExists()
            assertEquals(1, fake.accountProbes.get())
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            compose.onNodeWithText("Onyx · deep").assertIsDisplayed()
            scenario.recreate()
            compose.onNodeWithText("Narrate on server").assertExists()
            assertEquals(2, fake.accountProbes.get())
            fake.setConnected(account.email, account)
            compose.waitForIdle()
            compose.onNodeWithText("Heart · US female").assertIsDisplayed()
            compose.onNodeWithText("Narrate").assertExists()
            assertEquals(3, fake.accountProbes.get())
        }
    }

    @Test
    fun `restored local action works while sync initializes`() {
        val account = ServerAccount("reader@example.com", true, listOf("onyx"), "onyx")
        fake.setConnected(account.email, account)
        ActivityScenario.launch<SottoActivity>(sharedDraft()).use { scenario ->
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Narrate on the server (OpenAI)").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            compose.onNodeWithText("Narrate on server").assertExists()

            fake.beginInitialization()
            scenario.recreate()

            compose.onAllNodesWithText("choose")[0].performScrollTo().performClick()
            compose.onNodeWithText("Narrate").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("+  Write").fetchSemanticsNodes().isNotEmpty()
            }
            val row = runBlocking(Dispatchers.IO) { SottoDatabase.open(app).orations().all().single() }
            assertEquals("af_bella", row.voiceId)
            assertEquals(0, fake.narrationAdmissions)
        }
    }

    @Test
    fun `confirm clears a cached opt-in after eligibility is revoked`() {
        val eligible = ServerAccount("reader@example.com", true, listOf("onyx"), "onyx")
        val advertised = AtomicReference(eligible)
        val api = object : RemoteServer by SottoApi() {
            override suspend fun account(serverUrl: String, token: String): ServerAccount =
                advertised.get()
        }
        val credentials = object : CredentialStore {
            override fun load() = SyncCredentials("https://example.test", eligible.email, "token")
            override fun save(credentials: SyncCredentials) = Unit
            override fun clear() = Unit
        }
        val coordinator = RealSyncCoordinator(
            db = SottoDatabase.open(app),
            filesDir = app.filesDir,
            api = api,
            credentials = credentials,
            narrationFacts = NarrationCoordinatorProvider.get(app).facts,
            publication = NarrationCoordinatorProvider.publication(app),
        )
        SyncCoordinatorProvider.setForTest(coordinator)

        ActivityScenario.launch<SottoActivity>(sharedDraft()).use { scenario ->
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Narrate on the server (OpenAI)")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            compose.onNodeWithText("Narrate on server").assertExists()

            advertised.set(eligible.copy(mayOpenai = false, openaiVoices = emptyList()))
            scenario.recreate()

            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Narrate").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Narrate on the server (OpenAI)")
                        .fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Narrate on server").assertDoesNotExist()
        }
    }

    @Test
    fun `confirm restores the local voice when the selected server voice or eligibility disappears`() {
        val account = ServerAccount("reader@example.com", true, listOf("onyx", "alloy"), "alloy")
        fake.setConnected(account.email, account)
        ActivityScenario.launch<SottoActivity>(sharedDraft()).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
            // The first unselected local voice is Bella.
            compose.onAllNodesWithText("choose")[0].performScrollTo().performClick()
            compose.onNodeWithText("Narrate on the server (OpenAI)").performScrollTo().performClick()
            compose.onNodeWithText("Onyx · deep").assertIsDisplayed()
            fake.setCapabilities(account.copy(openaiVoices = listOf("alloy")))
            compose.onNodeWithText("Narrate").assertExists()
            fake.setCapabilities(account)
            compose.onNodeWithText("Narrate").assertExists()

            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            fake.setCapabilities(account.copy(mayOpenai = false))
            compose.onNodeWithText("Narrate on the server (OpenAI)").assertDoesNotExist()
            fake.setCapabilities(account)
            compose.onNodeWithText("Narrate").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("+  Write").fetchSemanticsNodes().isNotEmpty() }
            val row = runBlocking(Dispatchers.IO) { SottoDatabase.open(app).orations().all().single() }
            assertEquals("af_bella", row.voiceId)
            assertNull(fake.acceptedSelection)
        }
    }

    @Test
    fun `an obsolete server button rejects the submission and keeps the draft`() {
        val account = ServerAccount("reader@example.com", true, listOf("onyx"), "onyx")
        fake.setConnected(account.email, account)
        ActivityScenario.launch<SottoActivity>(sharedDraft()).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            val submit = compose.onNodeWithText("Narrate on server").performScrollTo()
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            compose.runOnIdle {
                fake.setConnected(account.email, account)
                assertTrue(submit())
            }
            compose.onNodeWithText("This server voice is no longer available.").assertExists()
            compose.onNodeWithText("New oration").assertIsDisplayed()
            compose.onNodeWithText("Narrate").assertExists()
            assertNull(fake.acceptedSelection)
            assertEquals(0, fake.narrationAdmissions)
            assertTrue(runBlocking(Dispatchers.IO) { SottoDatabase.open(app).orations().all().isEmpty() })
        }
    }

    @Test
    fun `two clicks on the same rendered server button admit one request`() {
        val account = ServerAccount("reader@example.com", true, listOf("onyx"), "onyx")
        fake.setConnected(account.email, account)
        ActivityScenario.launch<SottoActivity>(sharedDraft()).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            val submit = compose.onNodeWithText("Narrate on server").performScrollTo()
                .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

            compose.runOnIdle {
                assertTrue(submit())
                assertTrue(submit())
            }

            assertEquals(1, fake.narrationAdmissions)
            compose.onNodeWithText("Narrate on server").assertIsNotEnabled()
            compose.onNodeWithText("Narrating on server · 0%").assertExists()
        }
    }

    @Test
    fun `confirm tracks matched server narration across recreation and ignores unmatched completion`() {
        fake.setConnected("reader@example.com", ServerAccount("reader@example.com", true, listOf("onyx", "alloy"), "alloy"))
        // Seed a stale Completed state from an earlier screen; Confirm must NOT prematurely auto-close!
        fake.setNarrationState(ServerNarrationState.Completed(requestId = "stale-req", name = "old.aac"))

        ActivityScenario.launch<SottoActivity>(sharedDraft()).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("New oration").assertIsDisplayed()
            compose.onNodeWithText("Name").performTextReplacement("Night sky")
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            compose.waitForIdle()

            fake.narrateIdToReturn = "req-1"
            compose.onNodeWithText("Narrate on server").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(fake.state.value.serverNarrationOffer?.selectionFor("onyx"), fake.acceptedSelection)

            // Coordinator advances to polling 60%; recreate() preserves Confirm state and progress.
            fake.setNarrationState(ServerNarrationState.Progress("req-1", 60))
            compose.waitForIdle()
            compose.onNodeWithText("Narrating on server · 60%").performScrollTo().assertIsDisplayed()

            scenario.recreate()
            compose.waitForIdle()
            compose.onNodeWithText("Narrating on server · 60%").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Name").assertTextContains("Night sky")
            assertEquals(1, fake.narrationAdmissions)

            fake.setNarrationState(ServerNarrationState.Completed("unmatched", "other.aac"))
            compose.onNodeWithText("New oration").assertIsDisplayed()
            assertTrue(fake.acknowledgedRequestIds.isEmpty())

            fake.setNarrationState(ServerNarrationState.Completed("req-1", "brand-new.aac", "Pull failed"))
            compose.onNodeWithText("+  Write").assertIsDisplayed()
            assertEquals(listOf("req-1"), fake.acknowledgedRequestIds)
            assertEquals(1, ShadowToast.shownToastCount())
            assertEquals("Server narration finished, but sync failed: Pull failed", ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun `a matching server failure stays on Confirm for a retry`() {
        val account = ServerAccount("reader@example.com", true, listOf("onyx"), "onyx")
        fake.setConnected(account.email, account)
        ActivityScenario.launch<SottoActivity>(sharedDraft()).use {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Narrate on the server (OpenAI)").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Narrate on the server (OpenAI)").performClick()
            compose.onNodeWithText("Narrate on server").performScrollTo().performClick()
            fake.setNarrationState(ServerNarrationState.Failed("req-default", "Server busy"))
            compose.onNodeWithText("Server narration failed: Server busy").assertExists()
            compose.onNodeWithText("Narrate on server").assertIsEnabled()
            assertTrue(fake.acknowledgedRequestIds.isEmpty())

            fake.narrateIdToReturn = "retry"
            compose.onNodeWithText("Narrate on server").performScrollTo().performClick()
            assertEquals(2, fake.narrationAdmissions)
            fake.setNarrationState(ServerNarrationState.Completed("retry", "brand-new.aac"))
            compose.onNodeWithText("+  Write").assertIsDisplayed()
            assertEquals(listOf("retry"), fake.acknowledgedRequestIds)
        }
    }

    @Test
    fun `sync state collection stops when activity is stopped`() {
        ActivityScenario.launch(SottoActivity::class.java).use { scenario ->
            compose.waitForIdle()
            assertEquals(1, fake.subscriptionCount())
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            assertEquals(0, fake.subscriptionCount())
        }
    }

    @Test
    fun `server narration switch row meets 48dp touch target`() {
        fake.setConnected("reader@example.com", ServerAccount("reader@example.com", true, listOf("onyx"), "onyx"))
        ActivityScenario.launch<SottoActivity>(
            Intent(app, SottoActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "Hello world.")
            },
        ).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
            val bounds = compose.onNodeWithText("Narrate on the server (OpenAI)").fetchSemanticsNode().boundsInRoot
            val heightDp = with(compose.density) { bounds.height.toDp() }
            assertTrue("Switch row height $heightDp < 48.dp", heightDp >= 48.dp)
        }
    }

    private fun sharedDraft(): Intent = Intent(app, SottoActivity::class.java).apply {
        action = Intent.ACTION_SEND
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, "A sample passage about the night sky.")
    }

    private class FakeSyncCoordinator : SyncCoordinator {
        private val _state = MutableStateFlow(SyncState(initialized = true))
        override val state: StateFlow<SyncState> = _state.asStateFlow()
        fun subscriptionCount(): Int = _state.subscriptionCount.value

        var nextSyncResult: suspend () -> Result<String> = { Result.success("Synced: 0 new from server, 0 renamed here, 0 renamed there") }
        var nextDownload: suspend (OrationIdentity) -> Result<Unit> = { Result.success(Unit) }
        var nextUpload: suspend () -> Result<String> = { Result.success("Uploaded") }
        var narrateIdToReturn: String = "req-default"
        var acceptedSelection: ServerNarrationSelection? = null
        var narrationAdmissions = 0
            private set
        val accountProbes = AtomicInteger(0)
        val downloadCalls = AtomicInteger(0)
        val uploadCalls = AtomicInteger(0)
        var lastUpload: OrationIdentity? = null
        val acknowledgedRequestIds = mutableListOf<String>()
        private var account: ServerAccount? = null
        private var connectionNumber = 0

        fun setConnected(email: String, capabilities: ServerAccount? = null) {
            val connectionId = SyncConnectionId("connection-${++connectionNumber}")
            account = capabilities
            _state.update {
                it.copy(
                    accountEmail = email,
                    serverUrl = "https://example.test",
                    connectionId = connectionId,
                    serverNarrationOffer = offerFor(connectionId, capabilities, it.serverNarrationOffer),
                    authStatus = null,
                    serverNarration = ServerNarrationState.Idle,
                )
            }
        }

        fun beginInitialization() {
            _state.value = SyncState()
        }

        fun setCapabilities(capabilities: ServerAccount) {
            account = capabilities
            _state.update {
                it.copy(
                    serverNarrationOffer = offerFor(checkNotNull(it.connectionId), capabilities, it.serverNarrationOffer),
                )
            }
        }

        private fun offerFor(
            connectionId: SyncConnectionId,
            capabilities: ServerAccount?,
            previousOffer: ServerNarrationOffer?,
        ): ServerNarrationOffer? =
            capabilities?.takeIf { it.mayOpenai && it.openaiVoices.isNotEmpty() }
                ?.let { ServerNarrationOffer.fromVoices(connectionId, it.openaiVoices, previousOffer) }

        fun setAccountSyncStatus(msg: String?) {
            _state.update { it.copy(syncingLibrary = false, accountSyncStatus = msg) }
        }

        fun setDownloadPct(identity: OrationIdentity, pct: Int) {
            _state.update { it.copy(activeDownloads = it.activeDownloads + (identity to pct)) }
        }

        fun clearDownload(identity: OrationIdentity) {
            _state.update { it.copy(activeDownloads = it.activeDownloads - identity) }
        }

        fun setUploading(oration: OrationEntity, uploading: Boolean) {
            val identity = OrationIdentity(oration.id, oration.createdAt)
            _state.update {
                val next = if (uploading) it.activeUploads + identity else it.activeUploads - identity
                it.copy(activeUploads = next)
            }
        }

        fun setNarrationState(narration: ServerNarrationState) {
            _state.update { it.copy(serverNarration = narration) }
        }

        override suspend fun awaitInitialized() = Unit

        override suspend fun connect(serverUrl: String, email: String, password: String): Result<String> {
            val clean = email.trim()
            setConnected(clean)
            return Result.success("Connected as $clean")
        }

        override suspend fun disconnect(): String {
            account = null
            _state.update {
                it.copy(
                    accountEmail = null,
                    serverUrl = null,
                    connectionId = null,
                    serverNarrationOffer = null,
                    authBusy = false,
                    authStatus = "Disconnected.",
                    accountSyncStatus = null,
                    serverNarration = ServerNarrationState.Idle,
                )
            }
            return "Disconnected."
        }

        override suspend fun syncNow(): Result<String> {
            _state.update { it.copy(syncingLibrary = true) }
            val res = nextSyncResult()
            _state.update {
                it.copy(
                    syncingLibrary = false,
                    accountSyncStatus = res.getOrNull() ?: "Sync failed: ${res.exceptionOrNull()?.message}",
                )
            }
            return res
        }

        override suspend fun download(identity: OrationIdentity): Result<Unit> {
            downloadCalls.incrementAndGet()
            return nextDownload(identity)
        }

        override suspend fun upload(orationId: String, expectedCreatedAt: Long): Result<String> {
            uploadCalls.incrementAndGet()
            lastUpload = OrationIdentity(orationId, expectedCreatedAt)
            return nextUpload()
        }

        override suspend fun refreshAccount(force: Boolean): Result<ServerAccount> {
            accountProbes.incrementAndGet()
            return account?.let { Result.success(it) }
                ?: Result.failure(IllegalStateException("no capabilities"))
        }

        override fun narrateOnServer(
            text: String,
            title: String,
            selection: ServerNarrationSelection,
        ): ServerNarrationAdmission {
            if (_state.value.serverNarrationOffer?.accepts(selection) != true) {
                return ServerNarrationAdmission.Rejected("This server voice is no longer available.")
            }
            narrationAdmissions++
            acceptedSelection = selection
            val id = narrateIdToReturn
            _state.update { it.copy(serverNarration = ServerNarrationState.Progress(id, 0)) }
            return ServerNarrationAdmission.Accepted(id)
        }

        override fun acknowledgeServerNarration(requestId: String): Boolean {
            val current = _state.value.serverNarration
            if (current.requestIdOrNull != requestId || current is ServerNarrationState.Progress) return false
            acknowledgedRequestIds.add(requestId)
            _state.update { it.copy(serverNarration = ServerNarrationState.Idle) }
            return true
        }

        override fun shutdown(): Deferred<Unit> = CompletableDeferred(Unit)
    }
}
