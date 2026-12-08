package page.stephens.sotto.shell.ui

// Phase 3 surface (docs/03-roadmap.md): Library with detail actions (rename,
// delete, source text, export via SAF), a Player screen over an OrationPlayer
// (speed, sleep timer, 15s skips, catching-up state), voice picker with bundled
// previews, calibrated narration estimate, and About (provenance + job log).
// Stock Material 3 throughout (41-design-system.md).

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.widget.Toast
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.stephens.sotto.engine.store.JobLog
import page.stephens.sotto.engine.store.CreationResult
import page.stephens.sotto.engine.store.JobLogEntity
import page.stephens.sotto.engine.store.OrationEntity
import page.stephens.sotto.engine.store.OrationIdentity
import page.stephens.sotto.engine.store.SottoDatabase
import page.stephens.sotto.engine.text.Intake
import page.stephens.sotto.engine.text.Titles
import page.stephens.sotto.shell.playback.OrationPlayer
import page.stephens.sotto.shell.playback.OrationPlayerState
import page.stephens.sotto.shell.playback.PlaybackTimeline
import page.stephens.sotto.shell.service.InAppNarrationService
import page.stephens.sotto.shell.service.NarrationCoordinatorProvider
import page.stephens.sotto.shell.sync.ServerNarrationAdmission
import page.stephens.sotto.shell.sync.ServerNarrationSelection
import page.stephens.sotto.shell.sync.ServerNarrationState
import page.stephens.sotto.shell.sync.SyncConnectionId
import page.stephens.sotto.shell.sync.SyncCoordinatorProvider
import page.stephens.sotto.shell.sync.SyncState
import page.stephens.sotto.shell.sync.isEligibleForUpload
import java.io.File

private val VOICES = listOf(
    "af_heart" to "Heart · US female",
    "af_bella" to "Bella · US female",
    "af_nicole" to "Nicole · US female",
    "am_adam" to "Adam · US male",
    "am_michael" to "Michael · US male",
    "bf_emma" to "Emma · UK female",
    "bm_george" to "George · UK male",
)

// Display labels for the server-side OpenAI voices (offered only to allowed
// accounts; the names come from /api/v1/me, these just prettify them).
private val OPENAI_VOICE_LABELS = mapOf(
    "onyx" to "Onyx · deep", "alloy" to "Alloy · neutral", "nova" to "Nova · warm",
    "shimmer" to "Shimmer · bright", "sage" to "Sage · calm", "fable" to "Fable · expressive",
    "echo" to "Echo · crisp",
)

private sealed class Screen {
    data object Library : Screen()
    data object Reading : Screen()
    data object Compose : Screen()
    data class Confirm(val text: String) : Screen()
    data class Play(val id: String) : Screen()
    data object About : Screen()
    data object Account : Screen()
}

private val ScreenSaver = listSaver<Screen, String>(
    save = { s ->
        when (s) {
            Screen.Library -> listOf("library")
            Screen.Reading -> listOf("reading")
            Screen.Compose -> listOf("compose")
            is Screen.Confirm -> listOf("confirm", s.text)
            is Screen.Play -> listOf("play", s.id)
            Screen.About -> listOf("about")
            Screen.Account -> listOf("account")
        }
    },
    restore = { list ->
        when (list.firstOrNull()) {
            "reading" -> Screen.Reading
            "compose" -> Screen.Compose
            "confirm" -> Screen.Confirm(list.getOrElse(1) { "" })
            "play" -> Screen.Play(list.getOrElse(1) { "" })
            "about" -> Screen.About
            "account" -> Screen.Account
            else -> Screen.Library
        }
    },
)

private val ServerNarrationSelectionSaver = listSaver<ServerNarrationSelection?, String>(
    save = { selection -> selection?.let { listOf(it.connectionId.value, it.voice, it.offerId) }.orEmpty() },
    restore = { (connectionId, voice, offerId) ->
        ServerNarrationSelection(SyncConnectionId(connectionId), voice, offerId)
    },
)

class SottoActivity : ComponentActivity() {

    private lateinit var db: SottoDatabase
    private val sync by lazy { SyncCoordinatorProvider.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = SottoDatabase.open(this)
        setContent {
            SottoTheme {
                val syncState = sync?.state?.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)?.value
                var screen by rememberSaveable(stateSaver = ScreenSaver) {
                    mutableStateOf<Screen>(if (intent?.action in listOf(Intent.ACTION_SEND, Intent.ACTION_VIEW))
                        Screen.Reading else Screen.Library)
                }
                BackHandler(enabled = screen != Screen.Library) { screen = Screen.Library }
                when (val s = screen) {
                    Screen.Reading -> {
                        Column(Modifier.padding(16.dp)) {
                            Text("Reading document...")
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            TextButton(onClick = { screen = Screen.Library }) { Text("Back") }
                        }
                        LaunchedEffect(s) {
                            withContext(Dispatchers.Main.immediate) {
                                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                                    val result = Intake.accept(launchSource(intent))
                                    if (screen == s && !isDestroyed) {
                                        screen = presentIntake(result)?.let(Screen::Confirm) ?: Screen.Library
                                    }
                                }
                            }
                        }
                    }
                    is Screen.Library -> LibraryScreen(
                        syncState = syncState,
                        onOpen = { o ->
                            if (!o.downloaded) downloadFromServer(OrationIdentity(o.id, o.createdAt))
                            else { openOration(o); screen = Screen.Play(o.id) }
                        },
                        onAbout = { screen = Screen.About },
                        onCompose = { screen = Screen.Compose },
                        onAccount = if (sync != null) ({ screen = Screen.Account }) else null,
                        onLibrary = if (sync != null) ({ refreshLibrary() }) else null)
                    is Screen.Compose -> ComposeScreen(
                        onContinue = { text ->
                            val result = Intake.accept(Intake.Source.Text(text))
                            if (screen == s && !isDestroyed) {
                                presentIntake(result)?.let { screen = Screen.Confirm(it) }
                            }
                        },
                        onBack = { screen = Screen.Library })
                    is Screen.Confirm -> ConfirmScreen(s.text, syncState = syncState,
                        onDone = { screen = Screen.Library })
                    is Screen.Play -> PlayerScreen(s.id, onBack = { screen = Screen.Library })
                    is Screen.About -> AboutScreen(onBack = { screen = Screen.Library })
                    is Screen.Account -> AccountScreen(syncState = syncState, onBack = { screen = Screen.Library })
                }
            }
        }
    }

    private fun launchSource(i: Intent?): Intake.Source {
        val uri = when (i?.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)?.let { return Intake.Source.Text(it) }
                ?: IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> i.data
            else -> null
        } ?: return Intake.Source.Text("")
        val resolver = applicationContext.contentResolver
        return Intake.Source.Stream { resolver.openInputStream(uri) }
    }

    private fun presentIntake(result: Intake.Result): String? = when (result) {
        is Intake.Result.Accepted -> result.text
        Intake.Result.Empty -> null.also {
            Toast.makeText(this, "Nothing to narrate - the text was empty", Toast.LENGTH_LONG).show()
        }
        Intake.Result.TooLarge -> null.also {
            Toast.makeText(this, "Too long to narrate - the limit is 400 KB",
                Toast.LENGTH_LONG).show()
        }
        Intake.Result.Unreadable -> null.also {
            Toast.makeText(this, "Couldn't read that file", Toast.LENGTH_LONG).show()
        }
    }

    private fun svc(action: String, id: String? = null, minutes: Int? = null) =
        InAppNarrationService.dispatch(this, action, id, minutes)

    private fun openOration(o: OrationEntity) = when (o.status) {
        "QUEUED", "STOPPED", "ERROR" -> svc(InAppNarrationService.ACTION_NARRATE, o.id)
        else -> svc(InAppNarrationService.ACTION_PLAY, o.id)
    }

    // ---------------------------------------------------------------- Confirm

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ConfirmScreen(text: String, syncState: SyncState?, onDone: () -> Unit) {
        var title by rememberSaveable(text) { mutableStateOf(Titles.derive(text)) }
        var localVoice by rememberSaveable(text) { mutableStateOf("af_heart") }
        val words = remember(text) { text.trim().split(Regex("\\s+")).size }
        // Calibrated rate: median of this device's completed orations, else the
        // SPIKE-002 constant (the server's calibrated_rates logic, local).
        val rate by produceState(0.30) {
            value = withContext(Dispatchers.IO) {
                val r = db.orations().completedRates().sorted()
                if (r.isEmpty()) 0.30 else r[r.size / 2]
            }
        }
        val estMin = (words * rate / 60).coerceAtLeast(1.0)
        val connectionId = syncState?.connectionId
        LaunchedEffect(sync, connectionId) {
            if (connectionId != null) {
                sync?.refreshAccount(force = true)
            }
        }
        val offer = syncState?.serverNarrationOffer
        var serverSelection by rememberSaveable(text, stateSaver = ServerNarrationSelectionSaver) {
            mutableStateOf<ServerNarrationSelection?>(null)
        }
        val selectedServer = serverSelection?.takeIf { offer?.accepts(it) == true }
        SideEffect {
            if (syncState?.initialized == true && selectedServer == null && serverSelection != null) {
                serverSelection = null
            }
        }
        val onServer = selectedServer != null
        var activeServerRequestId by rememberSaveable(text) { mutableStateOf<String?>(null) }
        val activeServerState = syncState?.serverNarration?.takeIf { state ->
            activeServerRequestId != null && state.requestIdOrNull == activeServerRequestId
        }
        LaunchedEffect(activeServerState) {
            if (activeServerState is ServerNarrationState.Completed &&
                sync?.acknowledgeServerNarration(activeServerState.requestId) == true
            ) {
                activeServerState.syncError?.let {
                    Toast.makeText(
                        this@SottoActivity,
                        "Server narration finished, but sync failed: $it",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                onDone()
            }
        }
        val serverPct = (activeServerState as? ServerNarrationState.Progress)?.pct
        val serverErr: String? = (activeServerState as? ServerNarrationState.Failed)?.message
        var saving by remember { mutableStateOf(false) }
        var saveError by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        val busy = saving || serverPct != null

        Scaffold(topBar = { TopAppBar(title = { Text("New oration") }) }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = title, onValueChange = { title = it.take(120) },
                    label = { Text("Name") }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("$words words · " +
                        if (onServer) "narrated on the server" else "about ${"%.0f".format(estMin)} min to narrate",
                    style = MaterialTheme.typography.bodyMedium)

                if (offer != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = onServer,
                                enabled = !busy,
                                role = Role.Switch,
                                onValueChange = {
                                    serverSelection = if (it) {
                                        offer.selectionFor(offer.voices.first())
                                    } else {
                                        null
                                    }
                                    saveError = null
                                },
                            ),
                    ) {
                        Switch(checked = onServer, enabled = !busy, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Narrate on the server (OpenAI)", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (onServer) Text(
                        "Uses your account's OpenAI credits; it appears in your library when ready.",
                        style = MaterialTheme.typography.bodySmall)
                }

                Spacer(Modifier.height(12.dp))
                RubricHeader("Voice")
                val choices = if (selectedServer != null && offer != null) {
                    offer.voices.map { it to (OPENAI_VOICE_LABELS[it] ?: it.replaceFirstChar(Char::uppercase)) }
                } else {
                    VOICES
                }
                val voice = selectedServer?.voice ?: localVoice
                choices.forEach { (id, label) ->
                    ListItem(
                        headlineContent = { Text(label) },
                        leadingContent = {
                            FilterChip(selected = voice == id, enabled = !busy, onClick = {
                                if (selectedServer != null) {
                                    serverSelection = offer?.selectionFor(id)
                                } else {
                                    localVoice = id
                                }
                            },
                                label = { Text(if (voice == id) "chosen" else "choose") })
                        },
                        trailingContent = (@Composable {
                            TextButton(onClick = { playPreview(id) }) { Text("Hear") }
                        }).takeIf { !onServer },
                    )
                }

                Spacer(Modifier.height(12.dp))
                if (saving) Text("Saving oration...", style = MaterialTheme.typography.bodyMedium)
                saveError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                }
                if (serverPct != null) {
                    Text("Narrating on server · ${serverPct}%", style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(progress = { serverPct / 100f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                    Spacer(Modifier.height(12.dp))
                }
                serverErr?.let {
                    Text("Server narration failed: $it", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                }

                Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                    if (saving || serverPct != null) return@Button
                    val finalTitle = title.ifBlank { Titles.derive(text) }
                    if (selectedServer == null) {
                        saving = true
                        saveError = null
                        scope.launch {
                            try {
                                when (val result = withContext(Dispatchers.IO) {
                                    NarrationCoordinatorProvider.publication(applicationContext).create(text, finalTitle, localVoice)
                                }) {
                                    is CreationResult.Created -> {
                                        svc(InAppNarrationService.ACTION_NARRATE, result.id)
                                        onDone()
                                    }
                                    CreationResult.Empty -> saveError = "Nothing to narrate - add some text and try again."
                                    is CreationResult.TooLarge -> saveError = "Too long to narrate - the limit is 400 KB. Shorten the text and try again."
                                    is CreationResult.StorageFailure -> saveError = "Could not save the oration. Check available storage and try again."
                                }
                            } finally {
                                saving = false
                            }
                        }
                        return@Button
                    }
                    val s = sync ?: return@Button
                    when (val admission = s.narrateOnServer(text, finalTitle, selectedServer)) {
                        is ServerNarrationAdmission.Accepted -> {
                            activeServerRequestId = admission.requestId
                            saveError = null
                        }
                        is ServerNarrationAdmission.Rejected -> {
                            serverSelection = null
                            saveError = admission.reason
                        }
                    }
                }) { Text(if (onServer) "Narrate on server" else "Narrate") }
                TextButton(
                    onClick = {
                        activeServerRequestId?.let { sync?.acknowledgeServerNarration(it) }
                        onDone()
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Cancel") }
                Spacer(Modifier.height(16.dp))
                RubricHeader("Text")
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    private var preview: MediaPlayer? = null
    private fun playPreview(voiceId: String) {
        preview?.release()
        preview = MediaPlayer().apply {
            assets.openFd("previews/$voiceId.mp3").use { fd ->
                setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
            }
            prepare(); start()
        }
    }

    // ---------------------------------------------------------------- Library

    // ---------------------------------------------------------------- Compose

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ComposeScreen(onContinue: suspend (String) -> Unit, onBack: () -> Unit) {
        var text by rememberSaveable { mutableStateOf("") }
        var pending by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        val words = remember(text) {
            text.trim().let { if (it.isEmpty()) 0 else it.split(Regex("\\s+")).size }
        }
        Scaffold(topBar = {
            TopAppBar(title = { Text("New oration") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } })
        }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, enabled = !pending,
                    label = { Text("Paste or type what Sotto should read") },
                    placeholder = { Text("# Markdown welcome\n\nHeadings get pauses; links and tables are read for the ear.") },
                    modifier = Modifier.fillMaxWidth().weight(1f))
                Spacer(Modifier.height(8.dp))
                Text(if (words == 0) "Nothing yet" else "$words words",
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                Button(onClick = {
                    if (pending) return@Button
                    pending = true
                    val submitted = text
                    scope.launch(Dispatchers.Main.immediate) {
                        try {
                            onContinue(submitted)
                        } finally {
                            pending = false
                        }
                    }
                }, enabled = words > 0 && !pending,
                    modifier = Modifier.fillMaxWidth()) { Text("Continue") }
            }
        }
    }

    // ---------------------------------------------------------------- Library

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
    @Composable
    private fun LibraryScreen(syncState: SyncState?, onOpen: (OrationEntity) -> Unit, onAbout: () -> Unit,
                              onCompose: () -> Unit, onAccount: (() -> Unit)?,
                              onLibrary: (() -> Unit)?) {
        val items by db.orations().allFlow().collectAsStateWithLifecycle(initialValue = emptyList(), context = Dispatchers.Main.immediate)
        val downloads = syncState?.activeDownloads ?: emptyMap()
        var sheetSelection by remember { mutableStateOf<OrationIdentity?>(null) }
        Scaffold(topBar = {
            TopAppBar(title = { SottoWordmark() }, actions = {
                if (onLibrary != null) TextButton(onClick = onLibrary) { Text("Library") }
                if (onAccount != null) TextButton(onClick = onAccount) { Text("Account") }
                TextButton(onClick = onAbout) { Text("About") }
                TextButton(onClick = {
                    startActivity(Intent(this@SottoActivity, page.stephens.sotto.spike.MainActivity::class.java))
                }) { Text("Lab") }
            })
        }, floatingActionButton = {
            androidx.compose.material3.ExtendedFloatingActionButton(onClick = onCompose) { Text("+  Write") }
        }) { pad ->
            if (items.isEmpty()) Column(Modifier.padding(pad).padding(24.dp)) {
                Spacer(Modifier.height(24.dp))
                Versal('S', Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(16.dp))
                Text("Share text to Sotto from any app, or tap Write to paste it here.",
                    style = MaterialTheme.typography.bodyLarge)
                FoliateRule()
            } else LazyColumn(Modifier.padding(pad).fillMaxSize()) {
                items(items, key = { it.id }) { o ->
                    val identity = OrationIdentity(o.id, o.createdAt)
                    ListItem(
                        headlineContent = { Text(o.title) },
                        supportingContent = {
                            val dlPct = downloads[identity]
                            Column {
                                Text(if (dlPct != null) "Downloading · $dlPct%" else subtitleOf(o))
                                if (dlPct != null)
                                    LinearProgressIndicator(
                                        progress = { dlPct / 100f },
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                                else if (o.status == "NARRATING" && (o.chunksTotal ?: 0) > 0)
                                    LinearProgressIndicator(
                                        progress = { o.chunksDone.toFloat() / o.chunksTotal!! },
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            }
                        },
                        modifier = Modifier.combinedClickable(
                            onClick = { onOpen(o) },
                            onLongClick = { sheetSelection = identity }),
                    )
                    HorizontalDivider()
                }
            }
        }
        val selection = sheetSelection
        if (selection != null) {
            val selected = items.firstOrNull(selection::matches)
            if (selected == null) {
                LaunchedEffect(selection) {
                    if (sheetSelection == selection) sheetSelection = null
                }
            } else {
                key(selection) {
                    OrationSheet(selected, syncState = syncState, onDismiss = { sheetSelection = null })
                }
            }
        }
    }

    private fun subtitleOf(o: OrationEntity) = if (!o.downloaded)
        "On your server · ${fmtSecs(o.audioDurationMs / 1000)} · tap to download"
    else when (o.status) {
        "NARRATING" -> "Narrating · ${o.chunksDone} / ${o.chunksTotal ?: "?"}"
        "QUEUED" -> "Queued" + if (o.chunksDone > 0) " · resumes from chunk ${o.chunksDone}" else ""
        "STOPPED" -> o.errorMessage?.let { "Stopped at ${o.chunksDone} / ${o.chunksTotal ?: "?"} · $it" }
            ?: "Stopped at ${o.chunksDone} / ${o.chunksTotal ?: "?"} · tap to resume"
        "ERROR" -> "Failed: ${o.errorMessage ?: "unknown"} · tap to retry"
        else -> "${fmtSecs(if (o.audioDurationMs > 0) o.audioDurationMs / 1000 else o.audioBytes * 8 / 64_000)} · ${o.words} words" +
            (if (o.serverName != null) " · synced" else "")
    }

    private fun downloadFromServer(identity: OrationIdentity) {
        val s = sync ?: return
        if (identity in s.state.value.activeDownloads) return
        lifecycleScope.launch {
            s.download(identity).onFailure { t ->
                if (t !is CancellationException) {
                    Toast.makeText(this@SottoActivity, "Download failed: ${t.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // The Library tab pulls the server library so the account's files show up as
    // (not-yet-downloaded) rows here, then tap to download. No-op without a
    // connected account.
    private fun refreshLibrary() {
        val s = sync ?: return
        if (s.state.value.accountEmail == null) {
            Toast.makeText(this, "Connect your account first (Account)", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            s.syncNow()
                .onSuccess { Toast.makeText(this@SottoActivity, it, Toast.LENGTH_SHORT).show() }
                .onFailure { t ->
                    if (t !is CancellationException) {
                        Toast.makeText(this@SottoActivity, "Sync failed: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun OrationSheet(o: OrationEntity, syncState: SyncState?, onDismiss: () -> Unit) {
        var renaming by remember { mutableStateOf(false) }
        var viewingSource by remember { mutableStateOf(false) }
        val export = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("audio/aac")) { uri ->
            if (uri != null) lifecycleScope.launch(Dispatchers.IO) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    File(filesDir, "orations/${o.id}/audio.aac").inputStream().use { it.copyTo(out) }
                }
                JobLog(db.joblog()).log("exported", o.title, o.id)
            }
            onDismiss()
        }
        ModalBottomSheet(onDismissRequest = onDismiss) {
            ListItem(headlineContent = { Text("Rename") },
                modifier = Modifier.clickable { renaming = true })
            ListItem(headlineContent = { Text("View source text") },
                modifier = Modifier.clickable { viewingSource = true })
            if (syncState?.accountEmail != null && o.isEligibleForUpload()) {
                val activeUpload = syncState.activeUploads.firstOrNull { it.id == o.id }
                val uploading = activeUpload?.matches(o) == true
                ListItem(
                    headlineContent = { Text(if (uploading) "Uploading..." else "Upload to account") },
                    modifier = Modifier.clickable(enabled = activeUpload == null) {
                        val s = sync ?: return@clickable
                        lifecycleScope.launch {
                            s.upload(o.id, o.createdAt)
                                .onSuccess { msg -> Toast.makeText(this@SottoActivity, msg, Toast.LENGTH_SHORT).show() }
                                .onFailure { t ->
                                    if (t !is CancellationException) {
                                        Toast.makeText(this@SottoActivity, "Upload failed: ${t.message}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                        }
                        onDismiss()
                    },
                )
            }
            ListItem(headlineContent = { Text("Export audio") },
                modifier = Modifier.clickable {
                    export.launch(o.title.replace(Regex("[^A-Za-z0-9 _-]"), "").take(60) + ".aac")
                })
            ListItem(headlineContent = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                modifier = Modifier.clickable {
                    svc(InAppNarrationService.ACTION_DELETE, o.id); onDismiss()
                })
            Spacer(Modifier.height(24.dp))
        }
        if (renaming) {
            var name by remember { mutableStateOf(o.title) }
            AlertDialog(onDismissRequest = { renaming = false; onDismiss() },
                title = { Text("Rename") },
                text = { OutlinedTextField(value = name, onValueChange = { name = it.take(120) }, singleLine = true) },
                confirmButton = {
                    TextButton(onClick = {
                        lifecycleScope.launch(Dispatchers.IO) {
                            db.orations().rename(o.id, name.trim().ifBlank { o.title }, System.currentTimeMillis())
                            JobLog(db.joblog()).log("renamed", name, o.id)
                        }
                        renaming = false; onDismiss()
                    }) { Text("Save") }
                },
                dismissButton = { TextButton(onClick = { renaming = false; onDismiss() }) { Text("Cancel") } })
        }
        if (viewingSource) {
            val src by produceState("Loading...") {
                value = withContext(Dispatchers.IO) {
                    runCatching { File(filesDir, "orations/${o.id}/source.md").readText() }
                        .getOrDefault("(source text unavailable)")
                }
            }
            AlertDialog(onDismissRequest = { viewingSource = false; onDismiss() },
                title = { Text(o.title) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(src, style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = { TextButton(onClick = { viewingSource = false; onDismiss() }) { Text("Close") } })
        }
    }

    // ----------------------------------------------------------------- Player

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun PlayerScaffold(
        title: String,
        onBack: () -> Unit,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1) },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        }) { pad ->
            Column(
                Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                content = content,
            )
        }
    }

    @Composable
    private fun PlayerScreen(id: String, onBack: () -> Unit) {
        val context = LocalContext.current
        val player = remember(id) { OrationPlayer.create(context, id) }
        DisposableEffect(player) {
            onDispose { player.close() }
        }
        val playerState by player.state.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
        when (val s = playerState) {
            OrationPlayerState.Loading -> PlayerScaffold("Oration", onBack) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                }
            }
            OrationPlayerState.Missing -> PlayerScaffold("Oration", onBack) {
                Text("Oration no longer exists", style = MaterialTheme.typography.bodyMedium)
            }
            is OrationPlayerState.Ready -> PlayerScaffold(s.title, onBack) {
                Text(when {
                    s.catchingUp -> "Catching up - the narrator is just behind you..."
                    s.status == "NARRATING" -> "Narrating · chunk ${s.chunksDone} / ${s.chunksTotal ?: "?"}"
                    s.status == "STOPPED" -> "Stopped at chunk ${s.chunksDone} / ${s.chunksTotal ?: "?"}" +
                        (s.errorMessage?.let { " · $it" } ?: "")
                    else -> "${s.words} words"
                }, style = MaterialTheme.typography.bodyMedium)
                if (s.status == "NARRATING" && (s.chunksTotal ?: 0) > 0) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { s.chunksDone.toFloat() / s.chunksTotal!! },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(20.dp))
                PlayerTimeline(
                    isLoaded = s.isLoaded,
                    timelineFlow = player.timeline,
                    onSeekTo = player::seekTo,
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Button(onClick = player::skipBack, enabled = s.isLoaded) { Text("« 15s") }
                    Button(
                        onClick = player::togglePlayPause,
                        enabled = s.isLoaded || s.canPlay,
                    ) { Text(if (s.isPlaying) "Pause" else "Play") }
                    Button(onClick = player::skipForward, enabled = s.isLoaded) { Text("15s »") }
                }
                Spacer(Modifier.height(20.dp))
                RubricHeader("Speed")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0.8f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speedOption ->
                        FilterChip(
                            selected = s.speed == speedOption,
                            enabled = s.isLoaded,
                            onClick = { player.setSpeed(speedOption) },
                            label = { Text("${speedOption}x") },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                RubricHeader("Sleep timer")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(15, 30, 60).forEach { minutes ->
                        FilterChip(
                            selected = s.sleepMinutes == minutes,
                            onClick = { player.toggleSleepTimer(minutes) },
                            label = { Text("$minutes min") },
                        )
                    }
                }
                if (s.status == "NARRATING") {
                    Spacer(Modifier.height(20.dp))
                    TextButton(onClick = player::stopNarration) {
                        Text("Stop narrating (keeps what's done)")
                    }
                }
                if (s.sourceText.isNotBlank()) {
                    Spacer(Modifier.height(16.dp))
                    FleuronRule()
                    RubricHeader("Text", Modifier.padding(top = 12.dp, bottom = 6.dp))
                    // A true sunk drop-cap opens the reading: the first letter as
                    // a gilded rubric initial the next lines wrap around (the
                    // manuscript's most iconic element), then full-width text.
                    DropCapText(
                        text = s.sourceText,
                        capColor = MaterialTheme.colorScheme.tertiary,
                        bodyColor = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    @Composable
    private fun PlayerTimeline(
        isLoaded: Boolean,
        timelineFlow: StateFlow<PlaybackTimeline>,
        onSeekTo: (Long) -> Unit,
    ) {
        val timeline by timelineFlow.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
        val durationMs = timeline.durationMs
        val canScrub = isLoaded && durationMs > 0L
        var dragFraction by remember(canScrub) { mutableStateOf<Float?>(null) }
        val sliderValue = dragFraction ?: if (durationMs > 0L) {
            (timeline.positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val displayPositionMs = dragFraction?.let { fraction ->
            (fraction.coerceIn(0f, 1f) * durationMs).toLong()
        } ?: timeline.positionMs
        Slider(
            value = sliderValue,
            onValueChange = { fraction ->
                if (canScrub) {
                    dragFraction = fraction.coerceIn(0f, 1f)
                }
            },
            onValueChangeFinished = {
                val fraction = dragFraction ?: return@Slider
                dragFraction = null
                if (canScrub) {
                    onSeekTo((fraction * durationMs).toLong().coerceIn(0L, durationMs))
                }
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(fmtSecs(displayPositionMs / 1000)); Text(fmtSecs(durationMs / 1000))
        }
    }

    // ---------------------------------------------------------------- Account

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AccountScreen(syncState: SyncState?, onBack: () -> Unit) {
        val provider = sync ?: return
        val email = syncState?.accountEmail
        var server by rememberSaveable { mutableStateOf("sotto.stephens.page") }
        var formEmail by rememberSaveable { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        val authBusy = syncState?.authBusy == true
        val syncing = syncState?.syncingLibrary == true
        val status = syncState?.accountSyncStatus
            ?: syncState?.authStatus?.takeUnless { email != null && it == "Connected as $email" }
        Scaffold(topBar = {
            TopAppBar(title = { Text("Account") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } })
        }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState())) {
                if (email == null) {
                    Text("Connect your Sotto server account to keep one library on " +
                        "this phone and your desktop browser. Narration always stays " +
                        "on this device - only finished orations sync.",
                        style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(value = server, onValueChange = { server = it },
                        label = { Text("Server") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = formEmail, onValueChange = { formEmail = it },
                        label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = password, onValueChange = { password = it },
                        label = { Text("Password") }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(12.dp))
                    Button(enabled = !authBusy && formEmail.isNotBlank() && password.isNotBlank(),
                        onClick = {
                            lifecycleScope.launch {
                                provider.connect(server, formEmail, password)
                                    .onSuccess { password = "" }
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (authBusy) "Connecting..." else "Connect") }
                } else {
                    Text("Connected as $email", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(12.dp))
                    Button(enabled = !syncing && !authBusy, onClick = {
                        lifecycleScope.launch { provider.syncNow() }
                    }, modifier = Modifier.fillMaxWidth()) { Text(if (syncing) "Syncing..." else "Sync now") }
                    TextButton(
                        enabled = !authBusy,
                        onClick = { lifecycleScope.launch { provider.disconnect() } },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Disconnect") }
                }
                status?.let { Spacer(Modifier.height(12.dp)); Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }

    // ------------------------------------------------------------------ About

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AboutScreen(onBack: () -> Unit) {
        val log by produceState(emptyList<JobLogEntity>()) {
            value = withContext(Dispatchers.IO) { db.joblog().recent(200) }
        }
        Scaffold(topBar = {
            TopAppBar(title = { Text("About Sotto") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } })
        }) { pad ->
            LazyColumn(Modifier.padding(pad).padding(16.dp)) {
                item {
                    // PRD S5: the claim must match the build it appears in.
                    Text(
                        "Sotto narrates documents on this device. The voice is " +
                        "synthetic, produced by Kokoro-82M - an openly licensed (Apache-2.0) " +
                        "model trained on documented public-domain and permissively licensed " +
                        "audio. " + if (sync == null)
                            "Nothing you share with Sotto leaves the phone: this build " +
                            "holds no INTERNET permission, which anyone can verify with " +
                            "`aapt dump permissions` on the APK.\n"
                        else
                            "This build can reach the network, only for an account you " +
                            "connect: it syncs your library with the Sotto server you name, " +
                            "and if you switch on server narration for an oration, it sends " +
                            "that text to your server, which narrates it with OpenAI voices. " +
                            "Nothing else leaves the phone.\n",
                        style = MaterialTheme.typography.bodyMedium)
                    Text("Activity log (stays on this device)",
                        style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                }
                items(log) { e ->
                    Text("${java.text.SimpleDateFormat("MM-dd HH:mm").format(java.util.Date(e.at))}  " +
                        "${e.event}  ${e.title}${if (e.detail.isNotEmpty()) " · ${e.detail}" else ""}",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    private fun fmtSecs(secs: Long): String =
        if (secs >= 3600) "%d h %d min".format(secs / 3600, (secs % 3600) / 60)
        else if (secs >= 60) "%d:%02d".format(secs / 60, secs % 60) else "0:%02d".format(secs)
}
