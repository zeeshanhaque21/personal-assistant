package app.notebuddy.demo

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import app.notebuddy.DebugControls
import app.notebuddy.domain.ActionRunner
import app.notebuddy.domain.NoteBuddyServices
import app.notebuddy.domain.DeviceRepository
import app.notebuddy.domain.DeviceState
import app.notebuddy.domain.DeviceMode
import app.notebuddy.domain.DiscoveredDevice
import app.notebuddy.domain.LinkState
import app.notebuddy.domain.ModelRepository
import app.notebuddy.domain.ModelState
import app.notebuddy.domain.ModelStatus
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.NotesRepository
import app.notebuddy.domain.PairingState
import app.notebuddy.domain.PairingStep
import app.notebuddy.domain.ProcessingProgress
import app.notebuddy.domain.ProcessingQueue
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.ProcessingStage
import app.notebuddy.domain.Recorder
import app.notebuddy.domain.RecordingState
import app.notebuddy.domain.SettingsRepository
import app.notebuddy.domain.WifiState
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Believable fakes for the whole NoteBuddyServices surface. State lives in memory; only "paired" and
 * "models ready" persist so onboarding and relaunches stay consistent.
 */
class DemoServices(private val context: Context) : NoteBuddyServices, DebugControls {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs = context.getSharedPreferences("note_buddy_demo", Context.MODE_PRIVATE)
    private val audioDir = File(context.filesDir, "demo-audio")
    private val zone = ZoneId.systemDefault()

    /** Timed transcripts per uid, revealed when processing finishes. */
    private val pendingTranscripts = mutableMapOf<String, Timed>()
    private var demoPeople = listOf(
        app.notebuddy.domain.SpeakerPerson("person-alex", "Alex Rivera", 2, 2),
    )
    private val startFractions = mutableMapOf<String, Float>()
    private val liveCounter = AtomicInteger(0)
    private val missingAudio = mutableListOf<Triple<String, File, Timed>>()

    private val processingSettingsFlow = MutableStateFlow(ProcessingSettings(chargingOnly = false, deleteFromDeviceAfterTransfer = true))
    private val notesFlow = MutableStateFlow(buildNotes())
    private val deviceFlow = MutableStateFlow(if (prefs.getBoolean("paired", false)) pairedDevice() else unpairedDevice())
    private val discoveredFlow = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    private val pairingFlow = MutableStateFlow(PairingState(PairingStep.IDLE, null, null))
    private val permissionsFlow = MutableStateFlow(computeMissing())
    private val modelsFlow = MutableStateFlow(initialModels(prefs.getBoolean("models", false)))
    private val allReadyFlow = MutableStateFlow(modelsFlow.value.all { it.state == ModelState.READY })
    private val activeFlow = MutableStateFlow<ProcessingProgress?>(null)
    private val backlogFlow = MutableStateFlow(0)

    private var downloadJob: Job? = null

    init {
        val toWrite = missingAudio.toList()
        missingAudio.clear()
        scope.launch(Dispatchers.IO) {
            for ((uid, file, timed) in toWrite) {
                DemoAudio.write(file, timed.transcript, timed.durationMs)
                edit(uid) { it.copy(audioPath = file.absolutePath) }
            }
        }
        scope.launch { runProcessing() }
        scope.launch { runDevice() }
        scope.launch {
            // The note that is mid-transfer at launch lands after a few seconds.
            delay(9_000)
            notesFlow.value.filter { it.status == NoteStatus.TRANSFERRING }.forEach { land(it.uid) }
        }
        scope.launch { notesFlow.collect { list -> backlogFlow.value = list.count { it.status in Busy } } }
    }

    /* ---------- NoteBuddyServices ---------- */

    override val notes: NotesRepository = object : NotesRepository {
        override val notes: StateFlow<List<Note>> = notesFlow.asStateFlow()

        override fun note(uid: String): Flow<Note?> = notesFlow.map { list -> list.firstOrNull { it.uid == uid } }

        override fun search(query: String): Flow<List<Note>> = notesFlow.map { list ->
            val q = query.lowercase()
            list.filter { n ->
                n.title.orEmpty().lowercase().contains(q) ||
                    n.transcript?.text?.lowercase()?.contains(q) == true ||
                    n.tags.any { it.lowercase().contains(q) } ||
                    n.transcript?.speakers?.any { it.label.lowercase().contains(q) } == true
            }
        }

        override suspend fun setTitle(uid: String, title: String?): Result<Unit> = edit(uid) { it.copy(title = title?.takeIf(String::isNotBlank)) }

        override suspend fun setTags(uid: String, tags: List<String>): Result<Unit> = edit(uid) { it.copy(tags = tags.distinct()) }

        override suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit> = edit(uid) { n ->
            val t = n.transcript ?: return@edit n
            n.copy(transcript = t.copy(speakers = t.speakers.map { if (it.id == speakerId) it.copy(label = label) else it }))
        }

        override suspend fun knownSpeakers(): List<app.notebuddy.domain.SpeakerPerson> = demoPeople.toList()

        override suspend fun identifySpeaker(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> {
            val clean = name.trim()
            if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Enter a name"))
            // Label-only: links to an existing person without enrolling a voice example.
            return edit(uid) { n ->
                val t = n.transcript ?: return@edit n
                n.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.id == speakerId) it.copy(label = clean, personId = personId ?: it.personId,
                        identity = app.notebuddy.domain.SpeakerIdentity.LABELED) else it
                }))
            }
        }

        override suspend fun rememberSpeakerVoice(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> {
            val clean = name.trim()
            if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Enter a name"))
            val existing = personId?.let { id -> demoPeople.firstOrNull { it.id == id } }
            val person = existing ?: app.notebuddy.domain.SpeakerPerson("person-${demoPeople.size + 1}", clean, 1, 1)
            if (existing == null) demoPeople = demoPeople + person
            return edit(uid) { n ->
                val t = n.transcript ?: return@edit n
                n.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.id == speakerId) it.copy(label = person.name, personId = person.id, identity = app.notebuddy.domain.SpeakerIdentity.CONFIRMED) else it
                }))
            }
        }

        override suspend fun forgetPerson(id: String): Result<Unit> {
            demoPeople = demoPeople.filterNot { it.id == id }
            notesFlow.value.forEach { n ->
                n.transcript?.takeIf { t -> t.speakers.any { it.personId == id } }?.let { t ->
                    edit(n.uid) { note ->
                        note.copy(transcript = t.copy(speakers = t.speakers.map {
                            if (it.personId == id) it.copy(personId = null, identity = app.notebuddy.domain.SpeakerIdentity.UNKNOWN) else it
                        }))
                    }
                }
            }
            return Result.success(Unit)
        }

        override suspend fun forgetPersonVoices(id: String): Result<Unit> {
            demoPeople = demoPeople.map { if (it.id == id) it.copy(exampleCount = 0, sourceCount = 0) else it }
            // Revoke the remembered-voice claim on notes while keeping the name as a per-note label.
            notesFlow.value.forEach { n ->
                n.transcript?.takeIf { t -> t.speakers.any { it.personId == id && it.identity == app.notebuddy.domain.SpeakerIdentity.CONFIRMED } }?.let { t ->
                    edit(n.uid) { note ->
                        note.copy(transcript = t.copy(speakers = t.speakers.map {
                            if (it.personId == id) it.copy(identity = app.notebuddy.domain.SpeakerIdentity.LABELED) else it
                        }))
                    }
                }
            }
            return Result.success(Unit)
        }

        override suspend fun clearSpeakerLibrary(): Result<Unit> {
            demoPeople = emptyList()
            return Result.success(Unit)
        }

        override suspend fun reprocess(uid: String): Result<Unit> {
            val n = notesFlow.value.firstOrNull { it.uid == uid } ?: return Result.failure(IllegalStateException("Note not found"))
            if (n.audioPath == null) return Result.failure(IllegalStateException("This note has not been transferred yet"))
            n.transcript?.let { t -> pendingTranscripts[uid] = Timed(t, n.durationMs) }
            return edit(uid) { it.copy(status = NoteStatus.QUEUED, transcript = null, error = null) }
        }

        override suspend fun resuggest(uid: String, remote: Boolean): Result<Unit> {
            val n = notesFlow.value.firstOrNull { it.uid == uid } ?: return Result.failure(IllegalStateException("Note not found"))
            if (n.transcript == null) return Result.failure(IllegalStateException("This note has no transcript yet"))
            return edit(uid) { it.copy(status = NoteStatus.SUGGESTING, suggestions = emptyList(), summary = null) }
        }

        override suspend fun delete(uid: String, alsoOnDevice: Boolean): Result<Unit> {
            delay(250)
            notesFlow.update { list -> list.filterNot { it.uid == uid } }
            return Result.success(Unit)
        }

        override suspend fun exportMarkdown(uid: String): Result<String> {
            val n = notesFlow.value.firstOrNull { it.uid == uid } ?: return Result.failure(IllegalStateException("Note not found"))
            val t = n.transcript ?: return Result.failure(IllegalStateException("This note has no transcript yet"))
            return Result.success(markdown(n, t))
        }
    }

    override val device: DeviceRepository = object : DeviceRepository {
        override val state: StateFlow<DeviceState> = deviceFlow.asStateFlow()
        override val discovered: StateFlow<List<DiscoveredDevice>> = discoveredFlow.asStateFlow()
        override val pairing: StateFlow<PairingState> = pairingFlow.asStateFlow()
        override val missingPermissions: StateFlow<List<String>> = permissionsFlow.asStateFlow()

        private var scanJob: Job? = null

        override fun onPermissionsChanged() {
            permissionsFlow.value = computeMissing()
        }

        override suspend fun startScan(): Result<Unit> {
            if (pairingFlow.value.step == PairingStep.DONE) return Result.success(Unit)
            pairingFlow.value = PairingState(PairingStep.IDLE, null, null)
            discoveredFlow.value = emptyList()
            scanJob?.cancel()
            scanJob = scope.launch {
                delay(1_200)
                discoveredFlow.value = listOf(DiscoveredDevice("NoteBuddy-7F2A", "D4:F9:8D:7F:2A:10", -52, pairingMode = true))
                delay(1_600)
                discoveredFlow.update { it + DiscoveredDevice("NoteBuddy-31C0", "D4:F9:8D:31:C0:44", -79, pairingMode = false) }
            }
            return Result.success(Unit)
        }

        override suspend fun stopScan() {
            scanJob?.cancel()
        }

        override suspend fun pair(address: String): Result<Unit> {
            val name = discoveredFlow.value.firstOrNull { it.address == address }?.name ?: "Note Buddy"
            val target = discoveredFlow.value.firstOrNull { it.address == address }
            scanJob?.cancel()
            scope.launch {
                pairingFlow.value = PairingState(PairingStep.CONNECTING, name, null)
                delay(1_400)
                if (target?.pairingMode == false) {
                    pairingFlow.value = PairingState(PairingStep.FAILED, name, "$name is not in pairing mode. On the device, open Settings > Phone > Pair, then try again.")
                    return@launch
                }
                pairingFlow.value = PairingState(PairingStep.AWAITING_PASSKEY, name, null)
                delay(5_000)
                pairingFlow.value = PairingState(PairingStep.BONDED, name, null)
                delay(900)
                pairingFlow.value = PairingState(PairingStep.FETCHING_TOKEN, name, null)
                delay(900)
                prefs.edit().putBoolean("paired", true).apply()
                deviceFlow.value = pairedDevice().copy(name = name, mac = address, wifi = WifiState.UNCONFIGURED, wifiSsid = null, ip = null)
                pairingFlow.value = PairingState(PairingStep.DONE, name, null)
            }
            return Result.success(Unit)
        }

        override suspend fun provisionWifi(ssid: String, password: String): Result<Unit> {
            if (deviceFlow.value.link == LinkState.UNPAIRED) return Result.failure(IllegalStateException("Pair your Note Buddy first"))
            deviceFlow.update { it.copy(wifi = WifiState.CONNECTING, wifiSsid = ssid) }
            delay(2_200)
            if (password.isNotEmpty() && password.length < 8) {
                deviceFlow.update { it.copy(wifi = WifiState.DOWN) }
                return Result.failure(IllegalArgumentException("The device could not join \"$ssid\". Check the password; Wi-Fi passwords are at least 8 characters."))
            }
            deviceFlow.update { it.copy(wifi = WifiState.UP, wifiSsid = ssid, ip = "192.168.68.142") }
            return Result.success(Unit)
        }

        override suspend fun syncNow(): Result<Int> {
            val d = deviceFlow.value
            if (d.link == LinkState.UNPAIRED) return Result.failure(IllegalStateException("No Note Buddy paired"))
            if (d.link == LinkState.OFFLINE) return Result.failure(IllegalStateException("Your Note Buddy is out of range"))
            delay(1_200)
            val waiting = notesFlow.value.filter { it.status == NoteStatus.ON_DEVICE }
            if (waiting.isEmpty()) return Result.success(0)
            waiting.forEach { n -> edit(n.uid) { it.copy(status = NoteStatus.TRANSFERRING) } }
            deviceFlow.update { it.copy(link = LinkState.TRANSFERRING) }
            scope.launch {
                waiting.forEach { n ->
                    delay(2_500)
                    land(n.uid)
                }
                deviceFlow.update { it.copy(link = LinkState.BLE_CONNECTED, lastSeen = Instant.now()) }
            }
            return Result.success(waiting.size)
        }

        override suspend fun setMode(mode: DeviceMode): Result<Unit> {
            if (deviceFlow.value.link == LinkState.UNPAIRED || deviceFlow.value.link == LinkState.OFFLINE)
                return Result.failure(IllegalStateException("Wake your Note Buddy first"))
            delay(500)
            deviceFlow.update { it.copy(mode = mode, captureActive = mode == DeviceMode.ALWAYS_ON, recording = mode == DeviceMode.ALWAYS_ON) }
            return Result.success(Unit)
        }

        override suspend fun provisionHotspotFallback(): Result<Unit> {
            delay(500)
            deviceFlow.update { it.copy(network = "fallback", wifi = WifiState.UP) }
            return Result.success(Unit)
        }

        override suspend fun clearHotspotFallback(): Result<Unit> {
            delay(500)
            deviceFlow.update { it.copy(network = null, wifi = WifiState.DOWN, ip = null) }
            return Result.success(Unit)
        }

        override suspend fun adoptBondedDevice(): Result<String?> = Result.success(null)

        override suspend fun forget(): Result<Unit> {
            delay(500)
            prefs.edit().putBoolean("paired", false).apply()
            deviceFlow.value = unpairedDevice()
            pairingFlow.value = PairingState(PairingStep.IDLE, null, null)
            return Result.success(Unit)
        }
    }

    override val models: ModelRepository = object : ModelRepository {
        override val models: StateFlow<List<ModelStatus>> = modelsFlow.asStateFlow()
        override val allReady: StateFlow<Boolean> = allReadyFlow.asStateFlow()

        override suspend fun downloadAll(): Result<Unit> {
            if (downloadJob?.isActive == true) return Result.success(Unit)
            downloadJob = scope.launch {
                for (m in modelsFlow.value) {
                    val step = 0.012f * (600_000_000f / m.sizeBytes).coerceIn(0.5f, 12f)
                    var p = 0f
                    while (p < 1f) {
                        setModel(m.id) { it.copy(state = ModelState.DOWNLOADING, progress = p, error = null) }
                        delay(120)
                        p += step
                    }
                    setModel(m.id) { it.copy(state = ModelState.VERIFYING, progress = null) }
                    delay(1_200)
                    setModel(m.id) { it.copy(state = ModelState.READY, progress = null) }
                }
                prefs.edit().putBoolean("models", true).apply()
            }
            return Result.success(Unit)
        }

        override suspend fun cancel() {
            downloadJob?.cancel()
            modelsFlow.update { list ->
                list.map { if (it.state == ModelState.DOWNLOADING || it.state == ModelState.VERIFYING) it.copy(state = ModelState.MISSING, progress = null) else it }
            }
            refreshAllReady()
        }

        override suspend fun delete(id: String): Result<Unit> {
            setModel(id) { it.copy(state = ModelState.MISSING, progress = null) }
            prefs.edit().putBoolean("models", false).apply()
            return Result.success(Unit)
        }
    }

    override val processing: ProcessingQueue = object : ProcessingQueue {
        override val active: StateFlow<ProcessingProgress?> = activeFlow.asStateFlow()
        override val backlog: StateFlow<Int> = backlogFlow.asStateFlow()
    }

    override val settings: SettingsRepository = object : SettingsRepository {
        override val processing: StateFlow<ProcessingSettings> = processingSettingsFlow.asStateFlow()
        override suspend fun update(settings: ProcessingSettings): Result<Unit> {
            processingSettingsFlow.value = settings
            return Result.success(Unit)
        }
    }

    /* ---------- Phone recording (P2 fake) ---------- */

    private val recorderStateFlow = MutableStateFlow(RecordingState(false, false, 0L, null, "", 0f))
    private var recordJob: Job? = null

    override val recorder: Recorder = object : Recorder {
        override val state: StateFlow<RecordingState> = recorderStateFlow.asStateFlow()

        override suspend fun start(): Result<String> {
            if (recorderStateFlow.value.active) return Result.failure(IllegalStateException("Already recording"))
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return Result.failure(SecurityException("Microphone permission is needed to record"))
            }
            val uid = "phone-${System.currentTimeMillis()}"
            recorderStateFlow.value = RecordingState(true, false, 0L, uid, "", 0f)
            recordJob = scope.launch {
                val started = System.currentTimeMillis()
                var nextLine = 0
                while (true) {
                    delay(200)
                    val s = recorderStateFlow.value
                    if (!s.active) break
                    val elapsed = if (s.paused) s.elapsedMs else System.currentTimeMillis() - started
                    val partial = LiveScripts[0].take(nextLine + 1).joinToString(" ")
                    if (!s.paused && elapsed / 2500 > nextLine) nextLine = (elapsed / 2500).toInt().coerceAtMost(LiveScripts[0].size - 1)
                    recorderStateFlow.value = s.copy(
                        elapsedMs = elapsed,
                        partialText = if (s.paused) s.partialText else partial,
                        level = if (s.paused) 0f else (0.25f + 0.6f * kotlin.math.abs(kotlin.math.sin(elapsed / 700.0)).toFloat()),
                    )
                }
            }
            return Result.success(uid)
        }

        override suspend fun pause(): Result<Unit> {
            val s = recorderStateFlow.value
            if (!s.active || s.paused) return Result.failure(IllegalStateException("Not recording"))
            recorderStateFlow.value = s.copy(paused = true, level = 0f)
            return Result.success(Unit)
        }

        override suspend fun resume(): Result<Unit> {
            val s = recorderStateFlow.value
            if (!s.active || !s.paused) return Result.failure(IllegalStateException("Not paused"))
            recorderStateFlow.value = s.copy(paused = false)
            return Result.success(Unit)
        }

        override suspend fun stop(): Result<Unit> {
            val s = recorderStateFlow.value
            if (!s.active) return Result.failure(IllegalStateException("Not recording"))
            recordJob?.cancel()
            recordJob = null
            recorderStateFlow.value = RecordingState(false, false, 0L, null, "", 0f)
            val uid = s.noteUid ?: return Result.success(Unit)
            val duration = s.elapsedMs.coerceAtLeast(1_000)
            val base = timeScript(LiveScripts[0], null)
            pendingTranscripts[uid] = Timed(base.transcript, duration)
            notesFlow.update { list ->
                listOf(Note(uid, NoteOrigin.Phone, Instant.now(), duration, null, emptyList(), NoteStatus.QUEUED, null, null, null)) + list
            }
            return Result.success(Unit)
        }
    }

    override val actions: ActionRunner = object : ActionRunner {
        override suspend fun run(noteUid: String, actionId: String): Result<Unit> =
            Result.failure(UnsupportedOperationException("Suggested actions are not available yet"))

        override suspend fun dismiss(noteUid: String, actionId: String): Result<Unit> =
            Result.failure(UnsupportedOperationException("Suggested actions are not available yet"))
    }

    override fun stage(scenario: String) {
        when (scenario) {
            "empty" -> {
                notesFlow.value = emptyList()
                activeFlow.value = null
            }
            "full" -> notesFlow.value = buildNotes()
            "unpaired" -> {
                prefs.edit().putBoolean("paired", false).apply()
                deviceFlow.value = unpairedDevice()
            }
            "paired" -> {
                prefs.edit().putBoolean("paired", true).apply()
                deviceFlow.value = pairedDevice()
            }
            "ready" -> {
                prefs.edit().putBoolean("paired", true).putBoolean("models", true).apply()
                deviceFlow.value = pairedDevice()
                modelsFlow.value = initialModels(true)
                refreshAllReady()
            }
            "models-missing" -> {
                prefs.edit().putBoolean("models", false).apply()
                modelsFlow.value = initialModels(false)
                refreshAllReady()
            }
        }
    }

    /* ---------- Simulation ---------- */

    private suspend fun runProcessing() {
        while (true) {
            val list = notesFlow.value
            val next = list.firstOrNull { it.status == NoteStatus.TRANSCRIBING || it.status == NoteStatus.DIARIZING }
                ?: list.filter { it.status == NoteStatus.QUEUED }.minByOrNull { it.createdAt }
            if (next == null || !allReadyFlow.value) {
                activeFlow.value = null
                delay(500)
                continue
            }
            process(next)
        }
    }

    private suspend fun process(note: Note) {
        val uid = note.uid
        val timed = pendingTranscripts[uid]
        if (timed == null) {
            edit(uid) { it.copy(status = NoteStatus.FAILED, error = "No audio found for this note") }
            return
        }
        val transcribeMs = (note.durationMs * 1.1).toLong().coerceIn(12_000, 60_000)
        var f = startFractions.remove(uid) ?: 0f
        edit(uid) { it.copy(status = NoteStatus.TRANSCRIBING, error = null) }
        while (f < 1f) {
            if (notesFlow.value.none { it.uid == uid }) return
            activeFlow.value = ProcessingProgress(uid, ProcessingStage.TRANSCRIBE, f)
            delay(200)
            f += 200f / transcribeMs
        }
        edit(uid) { it.copy(status = NoteStatus.DIARIZING) }
        var d = 0f
        while (d < 1f) {
            if (notesFlow.value.none { it.uid == uid }) return
            activeFlow.value = ProcessingProgress(uid, ProcessingStage.DIARIZE, d)
            delay(200)
            d += 200f / 7_000
        }
        activeFlow.value = ProcessingProgress(uid, ProcessingStage.ALIGN, null)
        delay(1_200)
        pendingTranscripts.remove(uid)
        edit(uid) { it.copy(status = NoteStatus.READY, transcript = timed.transcript) }
        activeFlow.value = null
    }

    private suspend fun runDevice() {
        var tick = 0
        while (true) {
            delay(1_000)
            tick++
            val d = deviceFlow.value
            if (d.link == LinkState.UNPAIRED) continue
            if (tick % 120 == 0) deviceFlow.update { it.copy(batteryPct = ((it.batteryPct ?: 80) - 1).coerceAtLeast(5)) }
            deviceFlow.update { it.copy(lastSeen = Instant.now()) }
            // Every four minutes the device records a short note.
            val cycle = tick % 240
            if (cycle == 200) deviceFlow.update { it.copy(recording = true) }
            if (cycle == 225) {
                deviceFlow.update { it.copy(recording = false) }
                addLiveNote()
            }
        }
    }

    private fun addLiveNote() {
        val i = liveCounter.getAndIncrement()
        val turns = LiveScripts[i % LiveScripts.size]
        val uid = "live-${System.currentTimeMillis()}"
        val timed = timeScript(turns, null)
        pendingTranscripts[uid] = timed
        val note = Note(uid, NoteOrigin.Device(MAC), Instant.now(), timed.durationMs, null, emptyList(), NoteStatus.ON_DEVICE, null, null, null)
        notesFlow.update { listOf(note) + it }
        deviceFlow.update { d -> d.copy(pendingNotes = notesFlow.value.count { it.status == NoteStatus.ON_DEVICE }) }
    }

    /** Finish a transfer: write the audio and queue the note for processing. */
    private suspend fun land(uid: String) {
        val timed = pendingTranscripts[uid] ?: return
        val file = File(audioDir, "$uid-v3.wav")
        withContext(Dispatchers.IO) { if (!file.exists()) DemoAudio.write(file, timed.transcript, timed.durationMs) }
        edit(uid) { it.copy(status = NoteStatus.QUEUED, audioPath = file.absolutePath) }
        deviceFlow.update { d -> d.copy(pendingNotes = notesFlow.value.count { it.status == NoteStatus.ON_DEVICE }) }
    }

    private suspend fun edit(uid: String, change: (Note) -> Note): Result<Unit> {
        var found = false
        notesFlow.update { list ->
            list.map { n ->
                if (n.uid == uid) {
                    found = true
                    change(n)
                } else {
                    n
                }
            }
        }
        return if (found) Result.success(Unit) else Result.failure(IllegalStateException("Note not found"))
    }

    private fun setModel(id: String, change: (ModelStatus) -> ModelStatus) {
        modelsFlow.update { list -> list.map { if (it.id == id) change(it) else it } }
        refreshAllReady()
    }

    private fun refreshAllReady() {
        allReadyFlow.value = modelsFlow.value.all { it.state == ModelState.READY }
    }

    /* ---------- Seed data ---------- */

    private fun buildNotes(): List<Note> {
        val today = LocalDate.now(zone)
        return DemoScripts.map { s ->
            val timed = timeScript(s.turns, s.speakerNames)
            val created = today.minusDays(s.daysAgo.toLong()).atTime(s.hour, s.minute).atZone(zone).toInstant()
            val hasAudio = s.status !in setOf(NoteStatus.ON_DEVICE, NoteStatus.TRANSFERRING)
            val file = File(audioDir, "${s.uid}-v3.wav")
            // First launch: synthesize in the background and attach the path when the file is complete.
            val audio = if (hasAudio && file.exists()) file.absolutePath else null
            if (hasAudio && !file.exists()) missingAudio += Triple(s.uid, file, timed)
            if (s.status != NoteStatus.READY) pendingTranscripts[s.uid] = timed
            if (s.startFraction > 0f) startFractions[s.uid] = s.startFraction
            Note(
                uid = s.uid,
                origin = NoteOrigin.Device(MAC),
                createdAt = created,
                durationMs = timed.durationMs,
                title = s.title,
                tags = s.tags,
                status = s.status,
                audioPath = audio,
                transcript = if (s.status == NoteStatus.READY) timed.transcript else null,
                error = s.error,
            )
        }.sortedByDescending { it.createdAt }
    }

    private fun markdown(n: Note, t: app.notebuddy.domain.Transcript): String {
        val time = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm").format(n.createdAt.atZone(zone))
        val title = n.title ?: t.text.split(" ").take(7).joinToString(" ")
        val names = t.speakers.associate { it.id to it.label }
        return buildString {
            appendLine("---")
            appendLine("title: \"$title\"")
            appendLine("date: $time")
            appendLine("duration_s: ${n.durationMs / 1000}")
            appendLine("speakers: [${t.speakers.joinToString { it.label }}]")
            appendLine("tags: [${n.tags.joinToString()}]")
            appendLine("source: note-buddy")
            appendLine("---")
            appendLine()
            appendLine("# $title")
            appendLine()
            for (seg in t.segments) {
                val s = seg.startMs / 1000
                appendLine("**${names[seg.speakerId] ?: "Speaker ${seg.speakerId + 1}"}** (${s / 60}:${"%02d".format(s % 60)}): ${seg.text}")
                appendLine()
            }
        }
    }

    private fun pairedDevice() = DeviceState(
        link = LinkState.BLE_CONNECTED,
        name = "NoteBuddy-7F2A",
        mac = MAC,
        firmware = "0.9.3 (2026-09-18)",
        mode = DeviceMode.STANDBY,
        batteryPct = 78,
        charging = false,
        recording = false,
        pendingNotes = DemoScripts.count { it.status == NoteStatus.ON_DEVICE },
        wifi = WifiState.UP,
        wifiSsid = "Haque Home",
        ip = "192.168.68.142",
        sdUsedMb = 1_840,
        sdTotalMb = 30_500,
        lastSeen = Instant.now(),
    )

    private fun unpairedDevice() = DeviceState(
        link = LinkState.UNPAIRED, name = null, mac = null, firmware = null, batteryPct = null, charging = null,
        recording = false, pendingNotes = 0, wifi = null, wifiSsid = null, ip = null, sdUsedMb = null, sdTotalMb = null, lastSeen = null,
    )

    private fun initialModels(ready: Boolean): List<ModelStatus> {
        val state = if (ready) ModelState.READY else ModelState.MISSING
        return listOf(
            ModelStatus("parakeet-tdt-0.6b-v3-int8", "Parakeet TDT 0.6B v3", "Speech to text", 663_000_000, state, null, null),
            ModelStatus("nemotron-3-diarization-fp16", "Nemotron-3 Diarization", "Who said what", 157_000_000, state, null, null),
        )
    }

    private fun computeMissing(): List<String> = listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    ).filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

    private companion object {
        const val MAC = "D4:F9:8D:7F:2A:10"
        val Busy = setOf(NoteStatus.TRANSFERRING, NoteStatus.QUEUED, NoteStatus.TRANSCRIBING, NoteStatus.DIARIZING)
    }
}
