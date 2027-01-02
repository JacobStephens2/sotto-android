package page.stephens.sotto.shell.ui

import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.stephens.sotto.engine.store.CreationResult
import page.stephens.sotto.engine.store.OrationPublication
import page.stephens.sotto.engine.text.Titles
import page.stephens.sotto.shell.sync.ServerNarrationAdmission
import page.stephens.sotto.shell.sync.ServerNarrationOffer
import page.stephens.sotto.shell.sync.ServerNarrationSelection
import page.stephens.sotto.shell.sync.ServerNarrationState
import page.stephens.sotto.shell.sync.SyncConnectionId
import page.stephens.sotto.shell.sync.SyncCoordinator
import page.stephens.sotto.shell.sync.SyncState
import page.stephens.sotto.shell.synth.FastKokoro
import page.stephens.sotto.shell.synth.PhononVoices

@MainThread
internal class OrationDraft private constructor(
    private val text: String,
    private val scope: CoroutineScope,
    private val sync: SyncCoordinator?,
    initialSync: SyncState?,
    private val publication: () -> OrationPublication,
    private val dispatchNarration: (String) -> Unit,
    private val isCurrentScreen: () -> Boolean,
    private val onExit: (String?) -> Unit,
    checkpoint: Checkpoint?,
) {
    data class State(
        val title: String,
        val words: Int,
        val onServer: Boolean,
        val setServerNarration: ((Boolean) -> Unit)?,
        val voices: List<Voice>,
        val busy: Boolean,
        val saving: Boolean,
        val error: String?,
        val serverProgress: Int?,
        val serverFailure: String?,
        val submit: () -> Unit,
    )

    data class Voice(val id: String, val label: String, val selected: Boolean, val choose: () -> Unit)

    private data class Checkpoint(
        val title: String,
        val localVoice: String = "af_heart",
        val serverSelection: ServerNarrationSelection? = null,
        val requestId: String? = null,
    )

    private val derivedTitle = Titles.derive(text)
    private val words = text.trim().split(Regex("\\s+")).size
    private var checkpoint by mutableStateOf(checkpoint ?: Checkpoint(derivedTitle))
    private var offer by mutableStateOf<ServerNarrationOffer?>(initialSync?.serverNarrationOffer)
    private var serverState by mutableStateOf(initialSync?.serverNarration?.takeIf {
        val requestId = this.checkpoint.requestId
        requestId != null && it.requestIdOrNull == requestId
    })
    private var saving by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var probedConnection: SyncConnectionId? = null
    private var probeJob: Job? = null
    private var saveJob: Job? = null
    private var closed = false

    private val busy: Boolean
        get() = saving || serverState is ServerNarrationState.Progress || serverState is ServerNarrationState.Completed

    private val selectedServer: ServerNarrationSelection?
        get() = checkpoint.serverSelection?.takeIf { offer?.accepts(it) == true }

    val state: State
        get() {
            val renderedOffer = offer
            val selection = selectedServer
            val first = renderedOffer?.voices?.firstOrNull()?.let(renderedOffer::selectionFor)
            val voices = if (selection == null) {
                localVoices.map { (id, label) -> Voice(id, label, id == checkpoint.localVoice) { chooseLocalVoice(id) } }
            } else {
                checkNotNull(renderedOffer).voices.map { id ->
                    val choice = checkNotNull(renderedOffer.selectionFor(id))
                    val label = serverVoiceLabels[id] ?: id.replaceFirstChar(Char::uppercase)
                    Voice(id, label, choice == selection) { chooseServerVoice(choice) }
                }
            }
            return State(
                title = checkpoint.title,
                words = words,
                onServer = selection != null,
                setServerNarration = first?.let { choice -> { enabled -> setServerNarration(enabled, choice) } },
                voices = voices,
                busy = busy,
                saving = saving,
                error = error,
                serverProgress = (serverState as? ServerNarrationState.Progress)?.pct,
                serverFailure = (serverState as? ServerNarrationState.Failed)?.message,
                submit = { submit(selection) },
            )
        }

    fun editTitle(title: String) {
        if (canEdit()) checkpoint = checkpoint.copy(title = title.take(120))
    }

    fun cancel() {
        if (!canEdit()) return
        checkpoint.requestId?.let { sync?.acknowledgeServerNarration(it) }
        exit()
    }

    private fun isCurrent() = !closed && isCurrentScreen()

    private fun canEdit() = isCurrent() && !busy

    private fun chooseLocalVoice(id: String) {
        if (!canEdit()) return
        reconcileOffer(sync?.state?.value)
        if (selectedServer == null) {
            checkpoint = checkpoint.copy(localVoice = id)
        }
    }

    private fun chooseServerVoice(selection: ServerNarrationSelection) {
        if (!canEdit()) return
        reconcileOffer(sync?.state?.value)
        if (selectedServer != null && offer?.accepts(selection) == true) {
            checkpoint = checkpoint.copy(serverSelection = selection)
        }
    }

    private fun setServerNarration(enabled: Boolean, first: ServerNarrationSelection) {
        if (!canEdit()) return
        reconcileOffer(sync?.state?.value)
        if (!enabled || offer?.accepts(first) == true) {
            checkpoint = checkpoint.copy(serverSelection = first.takeIf { enabled })
            error = null
        }
    }

    private fun submit(selection: ServerNarrationSelection?) {
        if (!canEdit()) return
        reconcileOffer(sync?.state?.value)
        val title = checkpoint.title.ifBlank { derivedTitle }
        if (selection == null) {
            if (selectedServer == null) {
                checkpoint = checkpoint.copy(serverSelection = null)
                saveLocally(title, checkpoint.localVoice)
            }
            return
        }
        if (sync == null || selection != selectedServer) {
            error = "This server voice is no longer available."
            return
        }
        when (val admission = sync.narrateOnServer(text, title, selection)) {
            is ServerNarrationAdmission.Accepted -> {
                checkpoint = checkpoint.copy(requestId = admission.requestId)
                serverState = ServerNarrationState.Progress(admission.requestId, 0)
                error = null
            }
            is ServerNarrationAdmission.Rejected -> {
                checkpoint = checkpoint.copy(serverSelection = null)
                error = admission.reason
            }
        }
    }

    private fun saveLocally(title: String, voice: String) {
        saving = true
        error = null
        saveJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    publication().create(text = text, title = title, voice = voice)
                }
                if (!isCurrent()) return@launch
                when (result) {
                    is CreationResult.Created -> {
                        dispatchNarration(result.id)
                        exit()
                    }
                    CreationResult.Empty -> error = "Nothing to narrate - add some text and try again."
                    is CreationResult.TooLarge ->
                        error = "Too long to narrate - the limit is 400 KB. Shorten the text and try again."
                    is CreationResult.StorageFailure ->
                        error = "Could not save the oration. Check available storage and try again."
                }
            } finally {
                saving = false
            }
        }
    }

    private fun updateSync(snapshot: SyncState?) {
        if (!isCurrent()) return
        reconcileOffer(snapshot)
        val connection = snapshot?.connectionId
        if (connection != probedConnection) {
            probedConnection = connection
            probeJob?.cancel()
            probeJob = connection?.let { scope.launch { sync?.refreshAccount(force = true) } }
        }

        val requestId = checkpoint.requestId ?: return
        val matching = snapshot?.serverNarration?.takeIf { it.requestIdOrNull == requestId }
        // Admission can precede delivery of the request's first collected update.
        if (matching == null && sync?.state?.value?.serverNarration?.requestIdOrNull == requestId) return
        serverState = matching ?: (serverState as? ServerNarrationState.Failed)
        if (matching is ServerNarrationState.Completed && sync?.acknowledgeServerNarration(requestId) == true) {
            exit(matching.syncError)
        }
    }

    private fun reconcileOffer(latest: SyncState?) {
        offer = latest?.serverNarrationOffer
        val selection = checkpoint.serverSelection ?: return
        if (latest?.initialized == true && offer?.accepts(selection) != true) {
            checkpoint = checkpoint.copy(serverSelection = null)
        }
    }

    private fun exit(syncWarning: String? = null) {
        closed = true
        onExit(syncWarning)
    }

    private fun dispose() {
        closed = true
        probeJob?.cancel()
        saveJob?.cancel()
    }

    companion object {
        @Composable
        fun remember(
            text: String,
            sync: SyncCoordinator?,
            syncState: SyncState?,
            publication: () -> OrationPublication,
            dispatchNarration: (String) -> Unit,
            isCurrentScreen: () -> Boolean,
            onExit: (String?) -> Unit,
        ): OrationDraft {
            val scope = rememberCoroutineScope()
            fun create(checkpoint: Checkpoint?) = OrationDraft(
                text, scope, sync, syncState, publication, dispatchNarration, isCurrentScreen, onExit, checkpoint,
            )
            val draft = rememberSaveable(text, saver = mapSaver(
                save = {
                    val saved = it.checkpoint
                    mapOf(
                        "title" to saved.title,
                        "localVoice" to saved.localVoice,
                        "connection" to saved.serverSelection?.connectionId?.value,
                        "serverVoice" to saved.serverSelection?.voice,
                        "offer" to saved.serverSelection?.offerId,
                        "request" to saved.requestId,
                    )
                },
                restore = { saved ->
                    val selection = (saved["connection"] as String?)?.let {
                        ServerNarrationSelection(
                            connectionId = SyncConnectionId(it),
                            voice = saved["serverVoice"] as String,
                            offerId = saved["offer"] as String,
                        )
                    }
                    create(Checkpoint(
                        title = saved["title"] as String,
                        localVoice = saved["localVoice"] as String,
                        serverSelection = selection,
                        requestId = saved["request"] as String?,
                    ))
                },
            )) { create(null) }
            LaunchedEffect(draft, syncState) { draft.updateSync(syncState) }
            DisposableEffect(draft) { onDispose { draft.dispose() } }
            return draft
        }

        private val kokoroVoices = listOf(
            "af_heart" to "Heart · US female",
            "af_bella" to "Bella · US female",
            "af_nicole" to "Nicole · US female",
            "am_adam" to "Adam · US male",
            "am_michael" to "Michael · US male",
            "bf_emma" to "Emma · UK female",
            "bm_george" to "George · UK male",
        )

        private val localVoices = kokoroVoices + FastKokoro.offered + PhononVoices.offered.map { it.id to it.label }

        private val serverVoiceLabels = mapOf(
            "onyx" to "Onyx · deep", "alloy" to "Alloy · neutral", "nova" to "Nova · warm",
            "shimmer" to "Shimmer · bright", "sage" to "Sage · calm", "fable" to "Fable · expressive",
            "echo" to "Echo · crisp",
        )
    }
}
