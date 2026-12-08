package page.stephens.sotto.shell.sync

import android.content.Context
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow
import page.stephens.sotto.engine.store.OrationEntity
import page.stephens.sotto.engine.store.OrationIdentity
import page.stephens.sotto.engine.store.OrationStatus
import java.util.UUID

/** What the account may do server-side (docs/12-api-contract.md, /api/v1/me).
 *  `openaiVoices` is non-empty only for accounts the server allows onto the
 *  paid OpenAI backend; everyone else narrates with Kokoro, on-device or server. */
data class ServerAccount(
    val email: String,
    val mayOpenai: Boolean,
    val openaiVoices: List<String>,
    val defaultVoice: String,
)

@JvmInline
value class SyncConnectionId(val value: String)

@ConsistentCopyVisibility
data class ServerNarrationOffer internal constructor(
    val connectionId: SyncConnectionId,
    private val selections: List<ServerNarrationSelection>,
) {
    val voices: List<String> = selections.map { it.voice }

    fun selectionFor(voice: String): ServerNarrationSelection? = selections.firstOrNull { it.voice == voice }

    fun accepts(selection: ServerNarrationSelection): Boolean =
        selection == selectionFor(selection.voice)

    internal companion object {
        fun fromVoices(
            connectionId: SyncConnectionId,
            voices: List<String>,
            previousOffer: ServerNarrationOffer?,
        ): ServerNarrationOffer {
            val previous = previousOffer?.takeIf { it.connectionId == connectionId }
            // A withdrawn voice needs a new choice even if Confirm missed the withdrawal.
            val selections = voices.distinct().map { voice ->
                previous?.selectionFor(voice)
                    ?: ServerNarrationSelection(connectionId, voice, UUID.randomUUID().toString())
            }
            return ServerNarrationOffer(connectionId, selections)
        }
    }
}

data class ServerNarrationSelection(
    val connectionId: SyncConnectionId,
    val voice: String,
    val offerId: String,
)

sealed interface ServerNarrationAdmission {
    data class Accepted(val requestId: String) : ServerNarrationAdmission
    data class Rejected(val reason: String) : ServerNarrationAdmission
}

/** Server-side OpenAI narration lifecycle owned by [SyncCoordinator] across Activity recreation. */
sealed interface ServerNarrationState {
    val requestIdOrNull: String? get() = null

    data object Idle : ServerNarrationState
    data class Progress(val requestId: String, val pct: Int) : ServerNarrationState {
        override val requestIdOrNull: String get() = requestId
    }

    data class Completed(val requestId: String, val name: String, val syncError: String? = null) : ServerNarrationState {
        override val requestIdOrNull: String get() = requestId
    }

    data class Failed(val requestId: String, val message: String) : ServerNarrationState {
        override val requestIdOrNull: String get() = requestId
    }
}

/** Reactive snapshot of opt-in sync session, reconciliation, transfers, and server narration. */
data class SyncState(
    val initialized: Boolean = false,
    val accountEmail: String? = null,
    val serverUrl: String? = null,
    val connectionId: SyncConnectionId? = null,
    val serverNarrationOffer: ServerNarrationOffer? = null,
    val syncingLibrary: Boolean = false,
    val activeDownloads: Map<OrationIdentity, Int> = emptyMap(),
    val activeUploads: Set<OrationIdentity> = emptySet(),
    val authBusy: Boolean = false,
    val authStatus: String? = null,
    val accountSyncStatus: String? = null,
    val serverNarration: ServerNarrationState = ServerNarrationState.Idle,
)

/** Process-scoped sync boundary; `null` in the `local` flavor, retained in the `sync` flavor. */
interface SyncCoordinator {
    val state: StateFlow<SyncState>

    suspend fun awaitInitialized()
    suspend fun connect(serverUrl: String, email: String, password: String): Result<String>
    suspend fun disconnect(): String
    suspend fun syncNow(): Result<String>
    suspend fun download(identity: OrationIdentity): Result<Unit>
    suspend fun upload(orationId: String, expectedCreatedAt: Long): Result<String>
    suspend fun refreshAccount(force: Boolean = false): Result<ServerAccount>
    fun narrateOnServer(text: String, title: String, selection: ServerNarrationSelection): ServerNarrationAdmission
    fun acknowledgeServerNarration(requestId: String): Boolean
    fun shutdown(): Deferred<Unit>
}

internal fun OrationEntity.isEligibleForUpload(): Boolean =
    downloaded && serverName == null &&
        (status == OrationStatus.COMPLETE.name || status == OrationStatus.STOPPED.name)

/** Provides the process-wide [SyncCoordinator] (or `null` in `local`). */
internal object SyncCoordinatorProvider {
    @Volatile private var instance: SyncCoordinator? = null
    @Volatile private var initialized = false

    fun get(context: Context): SyncCoordinator? {
        if (initialized) return instance
        return synchronized(this) {
            if (!initialized) {
                instance = SyncFactory.create(context.applicationContext)
                initialized = true
            }
            instance
        }
    }

    internal fun setForTest(coordinator: SyncCoordinator?): Deferred<Unit>? = synchronized(this) {
        val previous = instance
        instance = coordinator
        initialized = true
        previous?.shutdown()
    }

    internal fun shutdownForTest(): Deferred<Unit>? = synchronized(this) {
        val previous = instance
        instance = null
        initialized = false
        previous?.shutdown()
    }
}
