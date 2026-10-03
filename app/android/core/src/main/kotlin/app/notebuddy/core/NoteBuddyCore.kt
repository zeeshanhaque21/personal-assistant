package app.notebuddy.core

import android.content.Context
import app.notebuddy.core.actions.ActionRunnerImpl
import app.notebuddy.core.actions.ReviewNotifier
import app.notebuddy.core.actions.SuggestionNotifier
import app.notebuddy.core.actions.SpeakerNotifier
import app.notebuddy.core.device.DeviceRepositoryImpl
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.model.ModelRepositoryImpl
import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.core.queue.ProcessingQueueImpl
import app.notebuddy.core.llm.CorrectionMemory
import app.notebuddy.core.record.PhoneRecorder
import app.notebuddy.core.speaker.SpeakerLibrary
import app.notebuddy.core.secret.SecretStore
import app.notebuddy.core.store.DeviceStore
import app.notebuddy.core.store.NoteStore
import app.notebuddy.core.store.ReceivedLedger
import app.notebuddy.core.store.SettingsStore
import app.notebuddy.core.transfer.PendingScanReceiver
import app.notebuddy.domain.ActionRunner
import app.notebuddy.domain.NoteBuddyServices
import app.notebuddy.domain.DeviceRepository
import app.notebuddy.domain.ModelRepository
import app.notebuddy.domain.NotesRepository
import app.notebuddy.domain.ProcessingQueue
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.Recorder
import app.notebuddy.domain.SettingsRepository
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

/** The process singleton behind [NoteBuddyCore.create]. */
internal class NoteBuddyEngine(
    private val context: Context,
    val scope: CoroutineScope,
    val notesRepo: NotesRepositoryImpl,
    val deviceRepo: DeviceRepositoryImpl,
    val modelsRepo: ModelRepositoryImpl,
    val queue: ProcessingQueueImpl,
    val settingsRepo: SettingsRepositoryImpl,
    val actionsRunner: ActionRunner,
    val recorderImpl: PhoneRecorder,
) : NoteBuddyServices {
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
object NoteBuddyCore {

    @Volatile
    private var engine: NoteBuddyEngine? = null

    fun create(context: Context): NoteBuddyServices {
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
    fun services(context: Context): NoteBuddyServices? = runCatching { create(context) }.getOrNull()

    private fun build(app: Context): NoteBuddyEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val files = app.filesDir
        val modelsDir = File(files, "models").apply { mkdirs() }
        val notesDir = File(files, "notes").apply { mkdirs() }
        val devModels = app.getExternalFilesDir("models")

        val store = NoteStore(notesDir)
        val speakerLibrary = SpeakerLibrary(File(files, "speaker-library.json"))
        val correctionMemory = CorrectionMemory(File(files, "learned-corrections"))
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
            speakerLibrary = speakerLibrary,
            correctionMemory = correctionMemory,
            // Consent-time recompute uses the real on-device extractor and the pinned model file.
            voiceModelFile = { File(modelsDir, ModelCatalog.SPEAKER_VOICE.files.single().name) },
        )

        val models = ModelRepositoryImpl(modelsDir, devModels, scope)

        queue = ProcessingQueueImpl(
            context = app,
            models = models,
            notes = notes,
            scope = scope,
            settings = { settings.processing.value },
            secrets = secrets,
            speakerLibrary = speakerLibrary,
            correctionMemory = correctionMemory,
            onSuggestions = { note ->
                // One completion notification per note (plan step 11). When the transcript has reviewable
                // corrections that is the message; otherwise it points at the suggested actions. The speaker
                // notification is a separate channel for the identity prompt and never doubles the review one.
                if (!ReviewNotifier.notify(app, note)) {
                    SuggestionNotifier.notify(app, note, "Suggestions ready: " + (note.title ?: note.summary?.take(40) ?: "note"))
                }
                SpeakerNotifier.notify(app, note)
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

        return NoteBuddyEngine(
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
