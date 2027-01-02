package page.stephens.sotto.engine.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueuePersistenceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "queue-persistence-test.db"
    private lateinit var db: SottoDatabase

    @Before
    fun openDatabase() {
        context.deleteDatabase(name)
        db = open()
    }

    @After
    fun closeDatabase() {
        db.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `ordinary pickup excludes the diagnostic gate and breaks request ties by ID after reopen`() {
        db.orations().insert(row("gate", createdAt = 1))
        db.orations().insert(row("zeta"))
        db.orations().insert(row("alpha"))
        db.close()
        db = open()

        assertEquals("alpha", db.orations().nextQueued()?.id)
        db.orations().delete("alpha")
        assertEquals("zeta", db.orations().nextQueued()?.id)
        db.orations().delete("zeta")
        assertNull(db.orations().nextQueued())
    }

    @Test
    fun `a retry persists its new request time and keeps progress while duplicate admission stays coalesced`() {
        db.orations().insert(row("already-queued", createdAt = 300).copy(queuedAt = 90))
        val retries = listOf("STOPPED", "ERROR").mapIndexed { index, status ->
            row("retry-$index", createdAt = 10).copy(
                status = status,
                queuedAt = 10,
                chunksDone = 3,
                audioBytes = 1024,
                audioDurationMs = 12_000,
                narratedMs = 5_000,
                playheadMs = 4_000,
                errorMessage = "Previous interruption",
                serverName = "saved.md",
                serverMtime = 75,
            )
        }
        retries.forEachIndexed { index, original ->
            db.orations().insert(original)
            val requestedAt = 100L + index
            assertEquals(1, db.orations().enqueueRetry(original.id, requestedAt))
            assertEquals(0, db.orations().enqueueRetry(original.id, 200))
        }
        db.close()
        db = open()

        retries.forEachIndexed { index, original ->
            assertEquals(
                original.copy(status = "QUEUED", queuedAt = 100L + index, updatedAt = 100L + index, errorMessage = null),
                db.orations().byId(original.id),
            )
        }
        assertEquals("already-queued", db.orations().nextQueued()?.id)
        db.orations().delete("already-queued")
        assertEquals("retry-0", db.orations().nextQueued()?.id)
        db.orations().delete("retry-0")
        assertEquals("retry-1", db.orations().nextQueued()?.id)
    }

    @Test
    fun `playhead and sync bookkeeping preserve updatedAt and return affected row counts while rename updates it`() {
        val original = row("sync-row", createdAt = 100).copy(
            status = "STOPPED",
            updatedAt = 500L,
            downloaded = false,
            serverName = null,
            serverMtime = null,
        )
        db.orations().insert(original)

        db.orations().setPlayhead("sync-row", 12_345L)
        assertEquals(12_345L, db.orations().byId("sync-row")!!.playheadMs)
        assertEquals(500L, db.orations().byId("sync-row")!!.updatedAt)

        assertEquals(1, db.orations().markSynced("sync-row", "essay.aac", 900L))
        assertEquals(0, db.orations().markSynced("missing-row", "essay.aac", 900L))
        val synced = db.orations().byId("sync-row")!!
        assertEquals("essay.aac", synced.serverName)
        assertEquals(900L, synced.serverMtime)
        assertEquals(500L, synced.updatedAt)

        assertEquals(1, db.orations().setDownloaded("sync-row", 4096L))
        assertEquals(0, db.orations().setDownloaded("missing-row", 4096L))
        val downloaded = db.orations().byId("sync-row")!!
        assertEquals(true, downloaded.downloaded)
        assertEquals(4096L, downloaded.audioBytes)
        assertEquals("COMPLETE", downloaded.status)
        assertEquals(500L, downloaded.updatedAt)

        db.orations().rename("sync-row", "Renamed title", 777L)
        val renamed = db.orations().byId("sync-row")!!
        assertEquals("Renamed title", renamed.title)
        assertEquals(777L, renamed.updatedAt)
    }

    @Test
    fun `completed orations give their rate with the voice that spoke them`() {
        fun done(id: String, voice: String, ms: Long, status: String = "COMPLETE") =
            db.orations().insert(row(id).copy(voiceId = voice, status = status, words = 100, narratedMs = ms))
        done("slow-1", "af_heart", 30_000)
        done("slow-2", "bm_george", 40_000)
        done("fast-1", "ph_harper", 5_000)
        done("fast-unfinished", "ph_hugh", 9_000, status = "STOPPED")
        assertEquals(listOf(CompletedRate("af_heart", 0.3), CompletedRate("bm_george", 0.4), CompletedRate("ph_harper", 0.05)),
            db.orations().completedRates().sortedBy { it.voiceId })
    }

    private fun open(): SottoDatabase =
        Room.databaseBuilder(context, SottoDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()

    private fun row(id: String, createdAt: Long = 100) = OrationEntity(
        id = id,
        title = "A saved oration",
        status = "QUEUED",
        voiceId = "af_heart",
        words = 300,
        chunksTotal = 6,
        createdAt = createdAt,
        updatedAt = 150,
    )
}
