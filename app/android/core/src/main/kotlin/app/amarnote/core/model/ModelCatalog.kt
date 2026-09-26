package app.amarnote.core.model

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
    ) {
        val sizeBytes: Long = files.sumOf { it.bytes }
    }

    private const val PARAKEET_REPO = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main"
    private const val NEMOTRON_REPO = "https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT/resolve/main"
    private const val VAD_REPO = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"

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

    val groups: List<Group> = listOf(PARAKEET, NEMOTRON, VAD)

    val files: List<FileSpec> = groups.flatMap { it.files }

    fun byId(id: String): Group? = groups.firstOrNull { it.id == id }
}
