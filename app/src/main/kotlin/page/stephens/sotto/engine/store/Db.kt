package page.stephens.sotto.engine.store

// Room schema per docs/11-data-model.md. Room is authoritative for metadata and
// progress; the filesystem holds the audio and source text under
// filesDir/orations/<id>/. Sync columns stay null/false in the `local` flavor
// (invariant 5).

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import page.stephens.sotto.engine.narrate.Progress
import page.stephens.sotto.engine.narrate.ProgressStore

enum class OrationStatus { QUEUED, NARRATING, STOPPED, COMPLETE, ERROR }

@Entity(tableName = "orations")
data class OrationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val status: String,                 // OrationStatus.name
    val voiceId: String,
    val words: Int,
    val chunksTotal: Int?,
    val chunksDone: Int = 0,
    val audioBytes: Long = 0,
    val audioDurationMs: Long = 0,
    val narratedMs: Long = 0,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "0") val queuedAt: Long = createdAt,
    val playheadMs: Long = 0,
    val errorMessage: String? = null,
    // sync flavor only; always null/false in `local` (invariant 5)
    val serverName: String? = null,
    val serverMtime: Long? = null,
    val downloaded: Boolean = true,
)

data class OrationIdentity(val id: String, val createdAt: Long) {
    fun matches(oration: OrationEntity): Boolean = id == oration.id && createdAt == oration.createdAt
}

@Entity(tableName = "joblog")
data class JobLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val orationId: String?,
    val title: String,
    val event: String,    // created|queued|started|resumed|chunk-done|stopped|completed|error|deleted|exported|renamed
    val detail: String,
)

data class CompletedRate(val voiceId: String, val secondsPerWord: Double)

@Dao
interface OrationDao {
    @Query("SELECT * FROM orations WHERE id = :id")
    fun byId(id: String): OrationEntity?

    @Query("SELECT * FROM orations ORDER BY createdAt DESC")
    fun all(): List<OrationEntity>

    @Query("SELECT * FROM orations ORDER BY createdAt DESC")
    fun allFlow(): kotlinx.coroutines.flow.Flow<List<OrationEntity>>

    @Query("UPDATE orations SET chunksTotal = :total, updatedAt = :now WHERE id = :id")
    fun setChunksTotal(id: String, total: Int, now: Long)

    @Query("UPDATE orations SET playheadMs = :pos WHERE id = :id")
    fun setPlayhead(id: String, pos: Long)

    @Query("SELECT * FROM orations WHERE id = :id")
    fun byIdFlow(id: String): kotlinx.coroutines.flow.Flow<OrationEntity?>

    @Query("SELECT * FROM orations WHERE status = 'QUEUED' AND id != 'gate' AND downloaded = 1 ORDER BY queuedAt ASC, id ASC LIMIT 1")
    fun nextQueued(): OrationEntity?

    @Query("UPDATE orations SET title = :title, updatedAt = :now WHERE id = :id")
    fun rename(id: String, title: String, now: Long)

    @Query("SELECT * FROM orations WHERE serverName = :name")
    fun byServerName(name: String): OrationEntity?

    @Query("UPDATE orations SET serverName = :name, serverMtime = :mtime WHERE id = :id")
    fun markSynced(id: String, name: String, mtime: Long): Int

    @Query(
        """UPDATE orations SET serverName = :name, serverMtime = :mtime
           WHERE id = :id AND createdAt = :expectedCreatedAt AND serverName IS NULL""",
    )
    fun linkUpload(id: String, expectedCreatedAt: Long, name: String, mtime: Long): Int

    @Query("UPDATE orations SET downloaded = 1, audioBytes = :bytes, status = 'COMPLETE' WHERE id = :id")
    fun setDownloaded(id: String, bytes: Long): Int

    // Per-device seconds-per-word samples for the calibrated estimate
    // (the server's calibrated_rates, local; median taken in Kotlin). The voice
    // engines run at very different speeds, so the caller groups these by engine.
    @Query("SELECT voiceId, narratedMs * 1.0 / 1000 / words AS secondsPerWord FROM orations " +
        "WHERE status = 'COMPLETE' AND words >= 50 AND narratedMs > 0")
    fun completedRates(): List<CompletedRate>

    @Insert
    fun insert(o: OrationEntity)

    @Update
    fun update(o: OrationEntity)

    @Query("UPDATE orations SET chunksDone = :done, audioBytes = :bytes, narratedMs = :narratedMs, updatedAt = :now WHERE id = :id")
    fun saveProgress(id: String, done: Int, bytes: Long, narratedMs: Long, now: Long)

    @Query("UPDATE orations SET status = :status, updatedAt = :now, errorMessage = :error WHERE id = :id")
    fun setStatus(id: String, status: String, now: Long, error: String? = null)

    @Query("UPDATE orations SET status = 'QUEUED', queuedAt = :requestedAt, updatedAt = :requestedAt, errorMessage = NULL WHERE id = :id AND status IN ('STOPPED', 'ERROR')")
    fun enqueueRetry(id: String, requestedAt: Long): Int

    // Process-start recovery keeps ordinary request order and durable progress.
    @Query("UPDATE orations SET status = 'QUEUED', updatedAt = :now WHERE status = 'NARRATING' AND id != 'gate'")
    fun requeueInterrupted(now: Long): Int

    // The diagnostic checkpoint is resumed only by an explicit diagnostic run.
    @Query("UPDATE orations SET status = 'STOPPED', updatedAt = :now WHERE id = 'gate' AND status IN ('NARRATING', 'QUEUED')")
    fun stopInterruptedGate(now: Long): Int

    @Query("DELETE FROM orations WHERE id = :id")
    fun delete(id: String)
}

@Dao
interface JobLogDao {
    @Insert
    fun append(e: JobLogEntity)

    @Query("SELECT * FROM joblog ORDER BY id DESC LIMIT :limit")
    fun recent(limit: Int = 200): List<JobLogEntity>

    @Query("SELECT COUNT(*) FROM joblog WHERE orationId = :orationId AND event = :event")
    fun count(orationId: String, event: String): Int
}

@Database(entities = [OrationEntity::class, JobLogEntity::class], version = 2, exportSchema = true)
abstract class SottoDatabase : RoomDatabase() {
    abstract fun orations(): OrationDao
    abstract fun joblog(): JobLogDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE orations ADD COLUMN queuedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE orations SET queuedAt = createdAt")
            }
        }

        // Process-wide singleton: the activity's Flow collectors only see the
        // service's writes if both use the same instance (Room invalidation is
        // per-instance). Never closed; it lives as long as the process.
        @Volatile private var instance: SottoDatabase? = null
        fun open(context: Context): SottoDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext, SottoDatabase::class.java, "sotto.db",
                ).addMigrations(MIGRATION_1_2).build().also { instance = it }
            }
    }
}

/** The engine's ProgressStore, backed by the orations row (invariant 2: chunksDone
 *  and audioBytes move in one statement). */
class RoomProgressStore(
    private val dao: OrationDao,
    private val clock: () -> Long = System::currentTimeMillis,
) : ProgressStore {
    override fun load(orationId: String): Progress? =
        dao.byId(orationId)?.takeIf { it.chunksDone > 0 }
            ?.let { Progress(it.chunksDone, it.audioBytes, it.narratedMs) }

    override fun save(orationId: String, progress: Progress) =
        dao.saveProgress(orationId, progress.chunksDone, progress.audioBytes, progress.narratedMs, clock())
}

/** Append-only traceability (boundary 5). Never leaves the device. */
class JobLog(private val dao: JobLogDao, private val clock: () -> Long = System::currentTimeMillis) {
    fun log(event: String, title: String, orationId: String? = null, detail: String = "") =
        dao.append(JobLogEntity(at = clock(), orationId = orationId, title = title.take(80), event = event, detail = detail))
}
