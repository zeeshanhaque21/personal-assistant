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

        // Owns the bounded-backfill single-flight flags. Declared as one coordinator so the "a trigger while a
        // sweep is in flight still runs one more sweep" behaviour is a single, directly testable unit rather than
        // scattered flags (the reviewer asked for the ACTUAL coordinator to be tested, not a fake).
        var backfillCursor: String? = null
        val backfillCoordinator = BackfillCoordinator(
            scope = scope,
            maxPerSweep = BACKFILL_MAX_PER_SWEEP,
            sweep = { max ->
                backfillCursor = sweepPendingAddresses(
                    notes = notes,
                    maxPerSweep = max,
                    geocode = { frozen -> geocodeContext(contextProvider, frozen) },
                    afterUid = backfillCursor,
                )
            },
        )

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
                val outcome = geocodeContext(contextProvider, frozen)
                if (outcome is GeocodeOutcome.Filled) notes.applyNearbyAddress(note.uid, frozen, outcome.enriched)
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
            backfillCoordinator.trigger()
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
 * recording.
 *
 * The outcome distinguishes a DEFINITIVE empty answer (the provider ran and there is genuinely no address there)
 * from a transient UNAVAILABLE one (offline, timeout, IO failure): only the latter should end a backfill sweep,
 * because a permanently empty coordinate would otherwise starve every note behind it.
 */
internal suspend fun geocodeContext(
    provider: app.notebuddy.core.device.RecordingContextSource,
    ctx: app.notebuddy.domain.RecordingContext,
): GeocodeOutcome = try {
    val json = app.notebuddy.core.store.NoteCodec.recordingContextJson(ctx)
    when (val outcome = provider.withNearbyAddressOutcome(json)) {
        is app.notebuddy.core.device.NearbyAddressOutcome.Found ->
            GeocodeOutcome.Filled(app.notebuddy.core.store.NoteCodec.recordingContextObject(outcome.context))
        app.notebuddy.core.device.NearbyAddressOutcome.Empty -> GeocodeOutcome.Empty
        app.notebuddy.core.device.NearbyAddressOutcome.Unavailable -> GeocodeOutcome.Unavailable
    }
} catch (c: kotlinx.coroutines.CancellationException) {
    // Never swallow cancellation as a transient failure: the sweep must actually stop.
    throw c
} catch (t: Throwable) {
    GeocodeOutcome.Unavailable
}

/** A geocode lookup's outcome, so a caller can tell "no address here" from "could not look it up". */
internal sealed interface GeocodeOutcome {
    /** An address was produced. */
    data class Filled(val enriched: app.notebuddy.domain.RecordingContext) : GeocodeOutcome
    /** The provider ran and there is definitively no address for this fix; do not retry this note every sweep. */
    data object Empty : GeocodeOutcome
    /** The lookup could not run (offline, timeout, IO); retryable later. */
    data object Unavailable : GeocodeOutcome
}

/**
 * Single-flight driver for the bounded backfill sweep.
 *
 * At most one sweep runs at a time. A trigger that arrives WHILE a sweep is in flight is not dropped (the
 * previous "if running, return" lost the wakeup): it sets a pending flag, and when the in-flight sweep finishes
 * exactly ONE more sweep drains. Pending runs are therefore bounded to one, never a growing queue.
 *
 * This class is the production coordinator the engine uses, extracted so its concurrency contract can be tested
 * directly rather than through a fake.
 *
 * @param scope the engine scope the sweep runs on; the trigger itself never blocks the caller.
 * @param maxPerSweep the per-sweep cap passed through to [sweep].
 * @param sweep one bounded sweep; its completion is what drains a pending run.
 */
internal class BackfillCoordinator(
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val maxPerSweep: Int,
    private val sweep: suspend (Int) -> Unit,
) {
    private val lock = Any()
    private var running = false
    private var rerun = false

    /** Requests a sweep. Starts one if none is running, else records that one more must run when it finishes. */
    fun trigger() {
        synchronized(lock) {
            if (running) {
                rerun = true
                return
            }
            running = true
        }
        scope.launch {
            var finished = false
            try {
                do {
                    try { sweep(maxPerSweep) } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        android.util.Log.w("AddressBackfill", "Address sweep unavailable")
                    }
                } while (synchronized(lock) {
                        if (rerun) { rerun = false; true } else {
                            running = false
                            finished = true
                            false
                        }
                    })
            } finally {
                if (!finished) synchronized(lock) { running = false }
            }
        }
    }

    /** True while a sweep is in flight or a rerun is pending. Test/observability only. */
    val isRunning: Boolean get() = synchronized(lock) { running }
}

/**
 * One bounded geocode-backfill sweep, extracted so it is JVM-testable without an Android engine.
 *
 * Bounded: at most [maxPerSweep] notes are attempted. A lookup that succeeds fills the address.
 * A DEFINITIVE empty result ([GeocodeOutcome.Empty]) is skipped and the sweep CONTINUES, so one note with a
 * permanently address-less coordinate cannot starve the notes behind it. Only an actual UNAVAILABLE lookup
 * ([GeocodeOutcome.Unavailable], offline/timeout/IO) ends the sweep, since every remaining note likely shares
 * the same offline state.
 *
 * Cancellable: cancellation is rethrown explicitly and checked between notes, so a cancelled engine scope ends
 * the sweep promptly instead of being mistaken for a transient failure and continuing. Each lookup is wrapped so
 * one IO failure cannot crash the app; the merge itself ([NotesRepositoryImpl.applyNearbyAddress]) re-reads the
 * current note under the lock and refuses a deleted note or a changed fix, so a backfill never overwrites a newer
 * edit and never resurrects a deleted note.
 */
internal suspend fun sweepPendingAddresses(
    notes: NotesRepositoryImpl,
    maxPerSweep: Int,
    afterUid: String? = null,
    geocode: suspend (app.notebuddy.domain.RecordingContext) -> GeocodeOutcome,
): String? {
    val candidates = notes.current()
        .mapNotNull { n ->
            val frozen = n.recordingContext ?: return@mapNotNull null
            if (frozen.nearbyAddress != null || !frozen.hasLocation) return@mapNotNull null
            n.uid to frozen
        }
        .sortedBy { it.first }
        .let { all ->
            val offset = if (afterUid == null) 0 else all.indexOfFirst { it.first > afterUid }.coerceAtLeast(0)
            (all.drop(offset) + all.take(offset)).take(maxPerSweep)
        }
    var attempts = 0
    var cursor = afterUid
    for ((uid, frozen) in candidates) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (attempts >= maxPerSweep) break
        attempts++
        when (val outcome = geocode(frozen)) {
            is GeocodeOutcome.Filled -> notes.applyNearbyAddress(uid, frozen, outcome.enriched)
            // Definitive empty: this coordinate simply has no address. Skip and keep going.
            GeocodeOutcome.Empty -> Unit
            // Transient: the network is likely down for every remaining note too.
            GeocodeOutcome.Unavailable -> break
        }
        cursor = uid
    }
    return cursor
}
