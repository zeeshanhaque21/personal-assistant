package app.notebuddy.core

import android.content.Context
import app.notebuddy.core.actions.ActionRunnerImpl
import app.notebuddy.core.actions.ReviewNotifier
import app.notebuddy.core.actions.SuggestionNotifier
import app.notebuddy.core.actions.SpeakerNotifier
import app.notebuddy.core.device.DeviceRepositoryImpl
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.device.NativeReverseGeocoder
import app.notebuddy.core.device.RecordingContextProvider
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
import kotlinx.coroutines.ensureActive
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
    /** Bounded offline geocode backfill, run once after the index loads so a failed lookup can still complete. */
    val backfillAddresses: () -> Unit = {},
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
            // Offline completion (Gate C8): retry any frozen fix whose geocode failed while offline. Runs after
            // the index is loaded, on the engine scope, and never blocks the queue or a transfer.
            backfillAddresses()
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
     * Notifies the current engine that the device is back online, so the bounded context-address backfill can
     * retry any fix whose geocode failed while offline. A no-op when no engine exists yet (a later bootstrap
     * sweeps anyway). Called from the app's connectivity callback; the core module itself registers nothing.
     */
    fun onNetworkAvailable() {
        engine?.backfillAddresses?.invoke()
    }

    /**
     * Accessor for services and receivers. Creates the engine when the process was started by the system
     * (background scan, boot, a restarted service) rather than by the UI; returning null there dropped
     * background transfers and left queued notes unprocessed.
     */
    fun services(context: Context): NoteBuddyServices? = runCatching { create(context) }.getOrNull()

    /**
     * Hard cap on notes attempted in one backfill sweep. A large library must not make one offline launch issue
     * a geocode for every note at once; the next trigger (a later launch or a connectivity callback) picks up
     * the remainder.
     */
    private const val BACKFILL_MAX_PER_SWEEP = 25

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

        // One bounded backfill sweep at a time; a second call while one is running is a no-op. Mutated only
        // inside a single-threaded confinement (the synchronized block below), never read/written unsynchronized
        // across launches, so two triggers cannot both start a sweep.
        val addressBackfillLock = Any()
        var addressBackfillRunning = false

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

        // One provider shared by the device link and the phone recorder, so the geocode cache and the cached fix
        // are common. Address enrichment for both note origins goes through the same seam below.
        val contextProvider = RecordingContextProvider(app, NativeReverseGeocoder(app))

        /**
         * Reverse-geocodes a note's own frozen fix into a nearby address and persists it, in the background.
         * Runs AFTER the note is durably stored and off the receipt/ACK path: a slow or offline geocoder never
         * delays a transfer, a recording, or transcription. The lookup runs outside the repository lock; the merge
         * re-reads the current note and refuses if it was deleted or its context changed, so a concurrent title,
         * tag, speaker or review edit is never overwritten and a deleted note is never resurrected. Best-effort.
         */
        fun enrichAddressInBackground(note: app.notebuddy.domain.Note) {
            val frozen = note.recordingContext ?: return
            if (frozen.nearbyAddress != null || !frozen.hasLocation) return
            scope.launch {
                val enriched = runCatching { geocodeContext(contextProvider, frozen) }.getOrNull() ?: return@launch
                notes.applyNearbyAddress(note.uid, frozen, enriched)
            }
        }

        /**
         * Bounded geocode backfill (Gate C8: offline completion). A note whose geocode failed while offline has a
         * frozen fix but no address and no other trigger, so the address would be lost forever. This sweeps the
         * notes that still need an address, one at a time, and retries the lookup opportunistically (app startup
         * and when connectivity returns).
         *
         * Bounded and cancellable: at most [BACKFILL_MAX_PER_SWEEP] notes are attempted per sweep, the sweep
         * stops early once the geocoder reports no network (so an offline launch does not spin on every note),
         * and each attempt is wrapped in `runCatching` so one IO failure cannot crash the app. The sweep
         * itself checks for cancellation cooperatively between notes.
         *
         * Single-flight: [addressBackfillLock] guards the running flag so two triggers (startup plus a
         * connectivity callback) can never launch two sweeps at once. Each entry runs on [scope] and never
         * blocks bootstrap or the pipeline. [applyNearbyAddress] re-reads the current note under the lock and
         * refuses when the note was deleted or its context changed, so a backfill never overwrites a newer edit
         * and never resurrects a deleted note.
         */
        fun backfillPendingAddresses() {
            synchronized(addressBackfillLock) {
                if (addressBackfillRunning) return
                addressBackfillRunning = true
            }
            scope.launch {
                try {
                    sweepPendingAddresses(
                        notes = notes,
                        maxPerSweep = BACKFILL_MAX_PER_SWEEP,
                        geocode = { frozen -> geocodeContext(contextProvider, frozen) },
                    )
                } finally {
                    synchronized(addressBackfillLock) { addressBackfillRunning = false }
                }
            }
        }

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
                // The metadata is durable now; geocode its frozen fix in the background, off this path.
                enrichAddressInBackground(note)
                queue.enqueue(note.uid)
            },
            deleteAfterTransfer = { settings.processing.value.deleteFromDeviceAfterTransfer },
            onBacklogChanged = { },
            contextProvider = contextProvider,
        )
        runBlocking { device.restoreSaved() }

        val recorder = PhoneRecorder(
            context = app,
            notes = notes,
            // App-private first (a download), then the sideloaded copy under getExternalFilesDir("models").
            modelDirs = listOfNotNull(modelsDir, devModels),
            onRecorded = { note ->
                enrichAddressInBackground(note)
                queue.enqueue(note.uid)
            },
            contextProvider = contextProvider,
            scope = scope,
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
            backfillAddresses = { backfillPendingAddresses() },
        )
    }
}

/**
 * Reverse-geocodes a note's own frozen context into a context carrying a nearby, approximate address. Uses only
 * the coordinates already in [ctx], never a live fix, so a later position can never be attached to an older
 * recording. Returns null when the lookup produced nothing; the caller then leaves the note unchanged.
 */
private suspend fun geocodeContext(
    provider: app.notebuddy.core.device.RecordingContextSource,
    ctx: app.notebuddy.domain.RecordingContext,
): app.notebuddy.domain.RecordingContext? {
    val json = app.notebuddy.core.store.NoteCodec.recordingContextJson(ctx)
    val enriched = provider.withNearbyAddress(json)
    if (enriched.isNull("nearbyAddress")) return null
    return app.notebuddy.core.store.NoteCodec.recordingContextObject(enriched)
}

/**
 * One bounded geocode-backfill sweep, extracted so it is JVM-testable without an Android engine.
 *
 * Bounded: at most [maxPerSweep] notes are attempted. Stop-on-offline: the first [geocode] that returns null
 * (offline, or no address) ends the sweep, so an offline launch does not issue one doomed lookup per note.
 * Cancellable: [kotlinx.coroutines.currentCoroutineContext].ensureActive() is checked between notes, so a
 * cancelled engine scope ends the sweep promptly rather than mid-lookup for every remaining note.
 *
 * Each lookup is wrapped in `runCatching`, so one IO failure cannot crash the app or abort the whole sweep; the
 * merge itself ([NotesRepositoryImpl.applyNearbyAddress]) re-reads the current note under the lock and refuses a
 * deleted note or a changed fix, so a backfill never overwrites a newer edit and never resurrects a deleted note.
 */
internal suspend fun sweepPendingAddresses(
    notes: NotesRepositoryImpl,
    maxPerSweep: Int,
    geocode: suspend (app.notebuddy.domain.RecordingContext) -> app.notebuddy.domain.RecordingContext?,
) {
    val candidates = notes.current()
        .mapNotNull { n ->
            val frozen = n.recordingContext ?: return@mapNotNull null
            if (frozen.nearbyAddress != null || !frozen.hasLocation) return@mapNotNull null
            n.uid to frozen
        }
        .take(maxPerSweep)
    var networkFailed = false
    for ((uid, frozen) in candidates) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (networkFailed) break
        val enriched = runCatching { geocode(frozen) }.getOrNull()
        if (enriched == null) {
            networkFailed = true
            continue
        }
        notes.applyNearbyAddress(uid, frozen, enriched)
    }
}
