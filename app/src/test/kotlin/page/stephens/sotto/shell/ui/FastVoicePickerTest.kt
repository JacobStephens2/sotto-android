package page.stephens.sotto.shell.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import page.stephens.sotto.BuildConfig
import page.stephens.sotto.engine.store.SottoDatabase
import page.stephens.sotto.shell.service.NarrationCoordinatorProvider
import page.stephens.sotto.shell.sync.SyncCoordinatorProvider
import page.stephens.sotto.shell.synth.PhononVoices
import java.io.File

// Runs in both builds: the fast voices appear exactly when the build carries them.
@RunWith(RobolectricTestRunner::class)
class FastVoicePickerTest {
    @get:Rule val compose = createAndroidComposeRule<SottoActivity>()

    @Before
    fun openConfirm() {
        compose.onNodeWithText("+  Write").performClick()
        compose.onNodeWithText("Paste or type what Sotto should read").performTextReplacement("A fast document.")
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Name").fetchSemanticsNodes().isNotEmpty() }
    }

    @After
    fun cleanUp() {
        val activity = compose.activity
        runBlocking(Dispatchers.IO) {
            SyncCoordinatorProvider.shutdownForTest()?.await()
            NarrationCoordinatorProvider.shutdownForTest()?.await()
            SottoDatabase.open(activity).clearAllTables()
            File(activity.filesDir, "orations").deleteRecursively()
        }
    }

    @Test
    fun `fast voices are labelled, offered only by a build that carries them, and not the default`() {
        val carried = if (BuildConfig.PHONON) PhononVoices.all.size else 0
        compose.onAllNodesWithText("fast voice", substring = true).assertCountEquals(carried)
        compose.onAllNodesWithText("chosen").assertCountEquals(1)
        compose.onNodeWithText("about 1 min to narrate", substring = true).assertExists()
    }

    @Test
    fun `a chosen fast voice is saved and claims no speed before it is timed`() {
        assumeTrue(BuildConfig.PHONON)
        // Heart starts chosen, so the last "choose" is the last fast voice.
        compose.onAllNodesWithText("choose")[5 + PhononVoices.all.size].performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("not timed on this phone yet", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Narrate").performScrollTo().performClick()
        val db = SottoDatabase.open(compose.activity)
        compose.waitUntil(10_000) { runBlocking(Dispatchers.IO) { db.orations().all().isNotEmpty() } }
        assertEquals(PhononVoices.all.last().id, runBlocking(Dispatchers.IO) { db.orations().all().single().voiceId })
    }
}
