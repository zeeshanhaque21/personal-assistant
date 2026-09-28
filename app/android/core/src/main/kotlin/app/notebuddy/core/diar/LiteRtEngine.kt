/*
 * Ported from the LiteRT community Nemotron-3-Diarization Android sample:
 *   https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT
 *   (android/app/src/main/java/com/nemotron3diar/LiteRtEngine.kt and Nemotron3Diarizer.kt)
 * Licence: OpenMDW-1.1 (see models/nemotron3-diar/LICENSE and the HF repo NOTICE).
 * Local benchmark copy: bench/nemotron3-diar/src/android/app/src/main/java/com/nemotron3diar/
 * Changes: package move; added GPU -> CPU fallback recording which accelerator was used; added explicit
 * [Config] selection (GPU FP16 / GPU FP32 / GPU FP16+FP32-accum / CPU) with compile-failure fallback.
 */
package app.notebuddy.core.diar

import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File

/** The two graphs of a Nemotron-3-Diarization build. */
interface Engine : AutoCloseable {
  /** graph A: mel [104 x 128] -> chunk_embeds [13 x 512] (8-frame stacking + projection). */
  fun frontend(mel: FloatArray): FloatArray

  /** graph B: packed_embeds [T x 512], attn_bias [T], rope_cos / rope_sin [T x 64] -> logits [8T x 8]. */
  fun encoder(packed: FloatArray, bias: FloatArray, cos: FloatArray, sin: FloatArray): FloatArray

  /** Compile-time facts about graph B, for diagnostics: the requested config and any fallback that happened. */
  val configLabel: String
  val fallbackLabel: String?
}

/**
 * The two Nemotron-3-Diarization graphs on LiteRT 2.2.0.
 *
 * graph A always runs FP32 (it is cheap and feeds the speaker cache). graph B runs at the [Config]'s precision.
 * If the requested GPU config fails to compile, the engine retries on the CPU and records
 * [acceleratorLabel] = "cpu" plus [fallbackReason].
 */
class LiteRtEngine private constructor(
  private val env: Environment,
  private val modelsDir: File,
  private val frontendFile: String,
  private val encoderFile: String,
  precision: Precision,
  accelerator: AcceleratorKind,
  private val cpuThreads: Int,
) : Engine {

  enum class AcceleratorKind(val label: String) { GPU("gpu"), CPU("cpu") }

  /** graph B GPU precision: FP32, the delegate default (FP16), or FP16 with FP32 accumulation. */
  enum class Precision(val label: String) { FP32("fp32"), DEFAULT("default"), ACCUM("accum") }

  /**
   * A full device configuration for graph B. [GPU_FP16] is the upstream default; [GPU_FP32] and [GPU_ACCUM]
   * trade speed for numerics on GPUs whose FP16 path misbehaves; [CPU] is the reference.
   */
  enum class Config(val label: String, val accelerator: AcceleratorKind, val precision: Precision) {
    GPU_FP16("gpu_fp16", AcceleratorKind.GPU, Precision.DEFAULT),
    GPU_FP32("gpu_fp32", AcceleratorKind.GPU, Precision.FP32),
    GPU_ACCUM("gpu_accum", AcceleratorKind.GPU, Precision.ACCUM),
    CPU("cpu", AcceleratorKind.CPU, Precision.FP32),
  }

  /** Which accelerator the graphs were actually compiled on ("gpu" or "cpu"). */
  var acceleratorLabel: String = accelerator.label
    private set

  /** GPU compile failure, when a CPU fallback happened; null otherwise. */
  var fallbackReason: String? = null
    private set

  /** The requested configuration, before any compile-failure fallback was applied. */
  val requestedConfig: Config = Config.entries.first {
    it.accelerator == accelerator && it.precision == precision
  }

  private class Graph(val model: CompiledModel, inputs: List<String>, outputs: List<String>) : AutoCloseable {
    val ins: Map<String, TensorBuffer> = inputs.associateWith { model.createInputBuffer(it) }
    val outs: Map<String, TensorBuffer> = outputs.associateWith { model.createOutputBuffer(it) }

    override fun close() {
      ins.values.forEach { it.close() }
      outs.values.forEach { it.close() }
      model.close()
    }
  }

  private var a: Graph
  private var b: Graph
  private var ropeWritten: FloatArray? = null

  var frontendCompileMs = 0.0
    private set

  var encoderCompileMs = 0.0
    private set

  init {
    // Graph A (frontend) must compile at FP32: at FP16 its input buffer cannot be allocated on the GPU
    // (LiteRT fails with litert_tensor_buffer.h:128). Only graph B takes the requested precision, matching
    // the upstream Nemotron-3-Diarization sample, which always compiles the frontend at FP32.
    val t0 = System.nanoTime()
    a = Graph(
      CompiledModel.create(
        File(modelsDir, frontendFile).absolutePath,
        if (accelerator == AcceleratorKind.GPU) optionsGPU(Precision.FP32) else optionsCPU(),
        env,
      ),
      listOf("mel"),
      listOf("chunk_embeds"),
    )
    frontendCompileMs = (System.nanoTime() - t0) / 1e6
    val t1 = System.nanoTime()
    b = Graph(
      CompiledModel.create(
        File(modelsDir, encoderFile).absolutePath,
        if (accelerator == AcceleratorKind.GPU) optionsGPU(precision) else optionsCPU(),
        env,
      ),
      listOf("packed_embeds", "attn_bias", "rope_cos", "rope_sin"),
      listOf("logits"),
    )
    encoderCompileMs = (System.nanoTime() - t1) / 1e6
    // Logs the requested accelerator and precision for graph B. This is the evidence that a run labelled e.g.
    // gpu_fp32 really compiled FP32: any mismatch between the label the caller records and what was compiled here
    // is the only way a "config=X with FP16-shaped logits" symptom can arise, and it must never be silent.
    Log.i(
      TAG,
      "graphB compiled: requested precision=$precision accelerator=${accelerator.label} " +
        "compileMs=${"%.0f".format(encoderCompileMs)}",
    )
  }

  private fun optionsGPU(p: Precision): CompiledModel.Options {
    val options = CompiledModel.Options(Accelerator.GPU)
    when (p) {
      Precision.FP32 -> {
        options.gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP32)
      }
      Precision.DEFAULT -> Unit
      Precision.ACCUM -> {
        options.gpuOptions = CompiledModel.GpuOptions(
          precision = CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM,
        )
      }
    }
    return options
  }

  private fun optionsCPU(): CompiledModel.Options {
    val options = CompiledModel.Options(Accelerator.CPU)
    options.cpuOptions = CompiledModel.CpuOptions(numThreads = cpuThreads)
    return options
  }

  override val configLabel: String
    get() = requestedConfig.label

  override val fallbackLabel: String?
    get() = fallbackReason

  override fun frontend(mel: FloatArray): FloatArray {
    a.ins.getValue("mel").writeFloat(mel)
    a.model.run(a.ins, a.outs)
    return a.outs.getValue("chunk_embeds").readFloat()
  }

  override fun encoder(packed: FloatArray, bias: FloatArray, cos: FloatArray, sin: FloatArray): FloatArray {
    b.ins.getValue("packed_embeds").writeFloat(packed)
    b.ins.getValue("attn_bias").writeFloat(bias)
    if (ropeWritten !== cos) {
      b.ins.getValue("rope_cos").writeFloat(cos)
      b.ins.getValue("rope_sin").writeFloat(sin)
      ropeWritten = cos
    }
    b.model.run(b.ins, b.outs)
    return b.outs.getValue("logits").readFloat()
  }

  override fun close() {
    runCatching { a.close() }
    runCatching { b.close() }
  }

  companion object {
    private const val TAG = "NoteBuddyDiar"
    const val FRONTEND = "nemotron3_diar_frontend.tflite"
    const val ENCODER_LOW_LATENCY = "nemotron3_diar_encoder_low_latency_fp16.tflite"
    const val ENCODER_OFFLINE = "nemotron3_diar_encoder_offline_fp16.tflite"

    /**
     * Builds the engine, preferring the GPU with [precision] and falling back to the CPU (4 threads) when the GPU
     * cannot initialize. Records the accelerator and the fallback reason on the returned engine.
     *
     * The GPU path needs the OpenCL ICD loader to reach the vendor OpenCL library; when that is unreachable LiteRT
     * degrades to its OpenGL accelerator, which cannot allocate this model's input buffers and fails in
     * `createInputBuffer`. That failure is captured here verbatim so the caller can see why the CPU was used.
     */
    fun create(
      modelsDir: File,
      env: Environment,
      config: Config = Config.GPU_FP16,
      cpuThreads: Int = 4,
    ): LiteRtEngine {
      return try {
        LiteRtEngine(
          env, modelsDir, FRONTEND, ENCODER_OFFLINE,
          config.precision, config.accelerator, cpuThreads,
        )
      } catch (t: Throwable) {
        Log.w(TAG, "${config.label} init failed, falling back to CPU: ${t.message}", t)
        val cpu = LiteRtEngine(env, modelsDir, FRONTEND, ENCODER_OFFLINE, Precision.FP32, AcceleratorKind.CPU, cpuThreads)
        cpu.fallbackReason = "gpu_init_failed(${config.label}): ${t.javaClass.simpleName}: ${t.message}"
        cpu.acceleratorLabel = AcceleratorKind.CPU.label
        cpu
      }
    }
  }
}
