package app.amarnote.core

import android.content.Context
import app.amarnote.core.actions.ActionRunnerImpl
import app.amarnote.core.actions.SuggestionNotifier
import app.amarnote.core.device.DeviceRepositoryImpl
import app.amarnote.core.model.ModelRepositoryImpl
import app.amarnote.core.notes.NotesRepositoryImpl
import app.amarnote.core.queue.ProcessingQueueImpl
import app.amarnote.core.record.PhoneRecorder
import app.amarnote.core.secret.SecretStore
import app.amarnote.core.store.DeviceStore
import app.amarnote.core.store.NoteStore
import app.amarnote.core.store.ReceivedLedger
import app.amarnote.core.store.SettingsStore
import app.amarnote.core.transfer.PendingScanReceiver
import app.amarnote.domain.ActionRunner
import app.amarnote.domain.AmarServices
import app.amarnote.domain.DeviceRepository
import app.amarnote.domain.ModelRepository
import app.amarnote.domain.NotesRepository
import app.amarnote.domain.ProcessingQueue
import app.amarnote.domain.ProcessingSettings
import app.amarnote.domain.Recorder
import app.amarnote.domain.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

/** Settings backed by [SettingsStore]. */
internal class SettingsRepositoryImpl(private val store: SettingsStore) : SettingsRepository {
    private val _processing = MutableStateFlow(ProcessingSettings(false, false))
    override val processing: StateFlow<ProcessingSettings> = _processing.asStateFlow()

    fun setInitial(s: ProcessingSettings) {
        _processing.value = s
    }

    override suspend fun update(settings: ProcessingSettings): Result<Unit> = runCatching {
        store.saveProcessing(settings)
        _processing.value = settings
    }
}

/** The process singleton behind [AmarCore.create]. */
internal class AmarEngine(
    private val context: Context,
    val scope: CoroutineScope,
    val notesRepo: NotesRepositoryImpl,
    val deviceRepo: DeviceRepositoryImpl,
    val modelsRepo: ModelRepositoryImpl,
    val queue: ProcessingQueueImpl,
    val settingsRepo: SettingsRepositoryImpl,
    val actionsRunner: ActionRunner,
    val recorderImpl: PhoneRecorder,
) : AmarServices {
    override val notes: NotesRepository = notesRepo
    override val device: DeviceRepository = deviceRepo
    override val models: ModelRepository = modelsRepo
    override val processing: ProcessingQueue = queue
    override val settings: SettingsRepository = settingsRepo
    override val recorder: Recorder = recorderImpl
    override val actions: ActionRunner = actionsRunner

    /** Startup work: load the index, start the worker, queue what is pending, resume a started model download. */
    fun bootstrap() {
        scope.launch {
            notesRepo.load()
            queue.start()
            queue.enqueuePending()
            // The user starts the first download from onboarding or Settings; only resume one already begun.
            if (modelsRepo.downloadStarted()) runCatching { modelsRepo.downloadAll() }
        }
        runCatching { PendingScanReceiver.ensureArmed(context) }
    }
}

/**
 * Entry point the app's live flavor calls once per process. Returns the same services for every call so the
 * UI, the foreground service and the receivers share one engine.
 */
object AmarCore {

    @Volatile
    private var engine: AmarEngine? = null

    fun create(context: Context): AmarServices {
        engine?.let { return it }
        synchronized(this) {
            engine?.let { return it }
            val built = build(context.applicationContext)
            engine = built
            built.bootstrap()
            return built
        }
    }

    /**
     * Accessor for services and receivers. Creates the engine when the process was started by the system
     * (background scan, boot, a restarted service) rather than by the UI; returning null there dropped
     * background transfers and left queued notes unprocessed.
     */
    fun services(context: Context): AmarServices? = runCatching { create(context) }.getOrNull()

    private fun build(app: Context): AmarEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val files = app.filesDir
        val modelsDir = File(files, "models").apply { mkdirs() }
        val notesDir = File(files, "notes").apply { mkdirs() }
        val devModels = app.getExternalFilesDir("models")

        val store = NoteStore(notesDir)
        val settingsStore = SettingsStore(File(files, "settings.json"))
        val secrets = SecretStore(File(files, "secrets"))
        // Builds before 2026-09-26 stored a GitHub token for note sync; the feature is gone, so drop it.
        secrets.delete("github_token")
        val deviceStore = DeviceStore(File(files, "device.json"))

        // Read persisted settings synchronously so every repository starts with real values.
        val snapshot = runBlocking { settingsStore.load() }
        val settings = SettingsRepositoryImpl(settingsStore).apply { setInitial(snapshot.processing) }

        lateinit var queue: ProcessingQueueImpl

        val notes = NotesRepositoryImpl(
            store = store,
            scope = scope,
            onDeleteOnDevice = { },
            onReprocess = { note -> queue.enqueue(note.uid) },
            onNoteChanged = { },
            // "Re-suggest" on the note screen (plan Q2) goes through the same stage the pipeline runs.
            onResuggest = { uid, remote -> queue.resuggest(uid, remote) },
        )

        val models = ModelRepositoryImpl(modelsDir, devModels, scope)

        queue = ProcessingQueueImpl(
            context = app,
            models = models,
            notes = notes,
            scope = scope,
            settings = { settings.processing.value },
            secrets = secrets,
            onSuggestions = { note ->
                SuggestionNotifier.notify(app, note, "Suggestions ready: " + (note.title ?: note.summary?.take(40) ?: "note"))
            },
        )

        val device = DeviceRepositoryImpl(
            context = app,
            scope = scope,
            secrets = secrets,
            store = deviceStore,
            notesDir = notesDir,
            received = ReceivedLedger(File(files, "received"), notesDir),
            onNoteTransferred = { note, _ ->
                notes.upsert(note)
                queue.enqueue(note.uid)
            },
            deleteAfterTransfer = { settings.processing.value.deleteFromDeviceAfterTransfer },
            onBacklogChanged = { },
        )
        runBlocking { device.restoreSaved() }

        val recorder = PhoneRecorder(
            context = app,
            notes = notes,
            // App-private first (a download), then the sideloaded copy under getExternalFilesDir("models").
            modelDirs = listOfNotNull(modelsDir, devModels),
            onRecorded = { note -> queue.enqueue(note.uid) },
        )

        return AmarEngine(
            context = app,
            scope = scope,
            notesRepo = notes,
            deviceRepo = device,
            modelsRepo = models,
            queue = queue,
            settingsRepo = settings,
            actionsRunner = ActionRunnerImpl(app, notes),
            recorderImpl = recorder,
        )
    }
}
