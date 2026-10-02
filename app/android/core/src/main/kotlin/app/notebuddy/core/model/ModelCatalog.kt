package app.notebuddy.core.model

/**
 * The models the engine needs, with pinned sha256 digests (LFS oid == sha256, cross-checked against the Mac
 * copies under models/). Files land directly in filesDir/models/<name>.
 *
 * Diarization assets are served from two equivalent HF paths per file; the catalog uses the first.
 */
object ModelCatalog {

    data class FileSpec(
        val name: String,
        val url: String,
        val sha256: String,
        val bytes: Long,
    )

    data class Group(
        val id: String,
        val displayName: String,
        val purpose: String,
        val files: List<FileSpec>,
        /** Optional groups are downloaded and listed but never gate [ModelRepository.allReady]. */
        val optional: Boolean = false,
    ) {
        val sizeBytes: Long = files.sumOf { it.bytes }
    }

    private const val PARAKEET_REPO = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main"
    private const val NEMOTRON_REPO = "https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT/resolve/main"
    private const val VAD_REPO = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
    private const val ZIPFORMER_REPO = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/main"

    /** Parakeet v3 int8 transducer (sherpa-onnx offline). */
    val PARAKEET = Group(
        id = "parakeet-tdt-0.6b-v3-int8",
        displayName = "Parakeet TDT 0.6B v3 int8",
        purpose = "Speech to text",
        files = listOf(
            FileSpec("encoder.int8.onnx", "$PARAKEET_REPO/encoder.int8.onnx", "acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247", 652184281),
            FileSpec("decoder.int8.onnx", "$PARAKEET_REPO/decoder.int8.onnx", "179e50c43d1a9de79c8a24149a2f9bac6eb5981823f2a2ed88d655b24248db4e", 11845275),
            FileSpec("joiner.int8.onnx", "$PARAKEET_REPO/joiner.int8.onnx", "3164c13fc2821009440d20fcb5fdc78bff28b4db2f8d0f0b329101719c0948b3", 6355277),
            FileSpec("tokens.txt", "$PARAKEET_REPO/tokens.txt", "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d", 93939),
        ),
    )

    /** Nemotron-3-Diarization LiteRT graphs and frontend assets. */
    val NEMOTRON = Group(
        id = "nemotron-3-diarization",
        displayName = "Nemotron 3 Diarization",
        purpose = "Speaker labels",
        files = listOf(
            FileSpec("nemotron3_diar_frontend.tflite", "$NEMOTRON_REPO/nemotron3_diar_frontend.tflite", "c01df58c31b425183c5a008552b517e53007fee39748baa2a4c49c1a55072810", 2098556),
            FileSpec("nemotron3_diar_encoder_offline_fp16.tflite", "$NEMOTRON_REPO/nemotron3_diar_encoder_offline_fp16.tflite", "b312fd74b1931af83185d84f017dd330d0478887db7ccf6ff0e4b65ff0dda28b", 198694768),
            FileSpec("frontend_mel128_257.bin", "$NEMOTRON_REPO/android/app/src/main/assets/frontend_mel128_257.bin", "bce5ec5f194a5913f6508cee5a85512e7bad2352db8fc28f5c6ff75af8b09137", 131584),
            FileSpec("hann400.bin", "$NEMOTRON_REPO/android/app/src/main/assets/hann400.bin", "c427e2029118cf789649e5a4d439b6115d0dd0cbf95dcd22f65e3c848add8c5b", 1600),
            FileSpec("silence_embeds.bin", "$NEMOTRON_REPO/android/app/src/main/assets/silence_embeds.bin", "d4417b3c0eabdf7c47032fac2b5b5a7ee83d819a6ddda8fd8eaf74e2b5cc4ac7", 2048),
        ),
    )

    /**
     * Silero VAD v4, used to split long notes into speech-bounded chunks for the Parakeet decoder.
     * The GitHub release publishes no per-file digest, so the value below is the locally computed sha256 of the
     * pinned 643854-byte asset (verified on download).
     */
    val VAD = Group(
        id = "silero-vad",
        displayName = "Silero VAD",
        purpose = "Speech segmentation for long notes",
        files = listOf(
            FileSpec("silero_vad.onnx", "$VAD_REPO/silero_vad.onnx", "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6", 643854),
        ),
    )

    /**
     * Streaming Zipformer (English, 20M int8) for the live transcript preview while recording (Q31/Q37).
     * Optional: it is downloaded with the rest but never gates onboarding, because recording works without it.
     * File names are prefixed so they cannot collide with Parakeet's own `tokens.txt` in the shared models dir.
     */
    val ZIPFORMER = Group(
        id = "streaming-zipformer-en-20m",
        displayName = "Streaming Zipformer (live preview)",
        purpose = "Live transcript while recording",
        optional = true,
        files = listOf(
            FileSpec("streaming-zipformer-encoder.int8.onnx", "$ZIPFORMER_REPO/encoder-epoch-99-avg-1.int8.onnx", "3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3", 42845182),
            FileSpec("streaming-zipformer-decoder.int8.onnx", "$ZIPFORMER_REPO/decoder-epoch-99-avg-1.int8.onnx", "21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c", 539499),
            FileSpec("streaming-zipformer-joiner.int8.onnx", "$ZIPFORMER_REPO/joiner-epoch-99-avg-1.int8.onnx", "e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e", 259572),
            FileSpec("streaming-zipformer-tokens.txt", "$ZIPFORMER_REPO/tokens.txt", "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb", 5048),
        ),
    )

    /** Upstream release has no digest; pinned SHA256 was computed from the downloaded 29,596,978-byte asset. */
    val SPEAKER_VOICE = Group(
        id = "campplus-en-voxceleb-16k", displayName = "Global speaker voices",
        purpose = "Recognize user-confirmed speakers across recordings", optional = true,
        files = listOf(FileSpec("speaker-campplus-en.onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx",
            "357a834f702b80161e5b981182c038e18553c1f2ca752ed6cec2052365d4129b", 29596978)),
    )

    val groups: List<Group> = listOf(PARAKEET, NEMOTRON, VAD, ZIPFORMER, SPEAKER_VOICE)

    val files: List<FileSpec> = groups.flatMap { it.files }

    fun byId(id: String): Group? = groups.firstOrNull { it.id == id }

    /**
     * On-device LLM weights. Deliberately outside [groups]: these are multi-GB optional downloads, so they
     * must not gate onboarding's `allReady`, and the default one ships by sideload (`adb push` to
     * `files/models/llm/`). [LlmBackend.modelFile] resolves whichever of them is on disk.
     *
     * Gemma 4 E2B is the pinned default: it loads in 1.1 s against MiniCPM5's 15.6 s on the Note 10+
     * (bench/llm/RESULTS.md), and its template needs neither repair nor the model-type patch.
     */
    data class LlmSpec(val fileName: String, val displayName: String, val url: String, val sha256: String, val bytes: Long)

    private const val GEMMA_REPO = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main"
    private const val MINICPM_REPO = "https://huggingface.co/litert-community/MiniCPM5-2B/resolve/main"

    val LLM_DEFAULT = LlmSpec(
        fileName = "gemma-4-E2B-it.litertlm",
        displayName = "Gemma 4 E2B",
        url = "$GEMMA_REPO/gemma-4-E2B-it.litertlm",
        sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        bytes = 2588147712L,
    )

    val LLM_CHOICES: List<LlmSpec> = listOf(
        LlmSpec(
            fileName = "MiniCPM5-2B_int4.litertlm",
            displayName = "MiniCPM5 2B int4",
            url = "$MINICPM_REPO/MiniCPM5-2B_int4.litertlm",
            sha256 = "9858563beafbc6d5e0d25fcee3827541515296a9302ed3d088b16a58d4fbe7b8",
            bytes = 1553670064L,
        ),
    )

    /** Every selectable on-device LLM, default first. */
    val llmModels: List<LlmSpec> = listOf(LLM_DEFAULT) + LLM_CHOICES
}
