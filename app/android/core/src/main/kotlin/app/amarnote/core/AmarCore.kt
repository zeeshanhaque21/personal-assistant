package app.amarnote.core

import android.content.Context
import app.amarnote.core.device.DeviceRepositoryImpl
import app.amarnote.core.model.ModelRepositoryImpl
import app.amarnote.core.notes.NotesRepositoryImpl
import app.amarnote.core.queue.ProcessingQueueImpl
import app.amarnote.core.secret.SecretStore
import app.amarnote.core.store.DeviceStore
import app.amarnote.core.store.NoteStore
import app.amarnote.core.store.SettingsStore
import app.amarnote.core.sync.SyncRepositoryImpl
import app.amarnote.core.transfer.PendingScanReceiver
import app.amarnote.domain.AmarServices
import app.amarnote.domain.DeviceRepository
import app.amarnote.domain.ModelRepository
import app.amarnote.domain.NotesRepository
import app.amarnote.domain.NoteStatus
import app.amarnote.domain.ProcessingQueue
import app.amarnote.domain.ProcessingSettings
import app.amarnote.domain.SettingsRepository
import app.amarnote.domain.SyncRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

/** Settings backed by [SettingsStore]; the sync half is owned by [SyncRepositoryImpl]. */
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
    val syncRepo: SyncRepositoryImpl,
    val queue: ProcessingQueueImpl,
    val settingsRepo: SettingsRepositoryImpl,
    private val autoSync: Boolean,
) : AmarServices {
    override val notes: NotesRepository = notesRepo
    override val device: DeviceRepository = deviceRepo
    override val models: ModelRepository = modelsRepo
    override val sync: SyncRepository = syncRepo
    override val processing: ProcessingQueue = queue
    override val settings: SettingsRepository = settingsRepo

    /** First-run work: load the index, start the worker, download models, queue what is pending. */
    fun bootstrap() {
        scope.launch {
            notesRepo.load()
            queue.start()
            queue.enqueuePending()
            runCatching { modelsRepo.downloadAll() }
            if (autoSync) runCatching { syncRepo.syncAll() }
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

    /** Non-creating accessor for services and receivers that only run after the app created the engine. */
    fun services(context: Context): AmarServices? = engine

    private fun build(app: Context): AmarEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val files = app.filesDir
        val modelsDir = File(files, "models").apply { mkdirs() }
        val notesDir = File(files, "notes").apply { mkdirs() }
        val devModels = app.getExternalFilesDir("models")

        val store = NoteStore(notesDir)
        val settingsStore = SettingsStore(File(files, "settings.json"))
        val secrets = SecretStore(File(files, "secrets"))
        val deviceStore = DeviceStore(File(files, "device.json"))

        // Read persisted settings synchronously so every repository starts with real values.
        val snapshot = runBlocking { settingsStore.load() }
        val settings = SettingsRepositoryImpl(settingsStore).apply { setInitial(snapshot.processing) }

        lateinit var queue: ProcessingQueueImpl
        lateinit var sync: SyncRepositoryImpl

        val notes = NotesRepositoryImpl(
            store = store,
            scope = scope,
            onDeleteOnDevice = { },
            onReprocess = { note -> queue.enqueue(note.uid) },
            onNoteChanged = { },
        )

        val models = ModelRepositoryImpl(modelsDir, devModels, scope)

        queue = ProcessingQueueImpl(
            context = app,
            models = models,
            notes = notes,
            scope = scope,
            onNoteReady = { note ->
                if (sync.settings.value.autoSync) runCatching { sync.syncNote(note.uid) }
            },
        )

        sync = SyncRepositoryImpl(
            settingsStore = settingsStore,
            secrets = secrets,
            noteProvider = { uid -> notes.find(uid) },
            markSynced = { note, _ -> notes.upsert(note) },
            readyUids = {
                notes.current()
                    .filter { it.status == NoteStatus.READY }
                    .sortedBy { it.createdAt }
                    .map { it.uid }
            },
            onSettingsChanged = { },
        )
        sync.setInitial(snapshot.sync)
        sync.refreshTokenFlag()

        val device = DeviceRepositoryImpl(
            context = app,
            scope = scope,
            secrets = secrets,
            store = deviceStore,
            notesDir = notesDir,
            onNoteTransferred = { note, _ ->
                notes.upsert(note)
                queue.enqueue(note.uid)
            },
            deleteAfterTransfer = { settings.processing.value.deleteFromDeviceAfterTransfer },
            onBacklogChanged = { },
        )
        runBlocking { device.restoreSaved() }

        return AmarEngine(
            context = app,
            scope = scope,
            notesRepo = notes,
            deviceRepo = device,
            modelsRepo = models,
            syncRepo = sync,
            queue = queue,
            settingsRepo = settings,
            autoSync = snapshot.sync.autoSync,
        )
    }
}
