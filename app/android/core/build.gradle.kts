plugins {
  id("com.android.library")
}

android {
  namespace = "app.notebuddy.core"
  compileSdk = 37

  defaultConfig {
    minSdk = 31
    ndk { abiFilters += "arm64-v8a" }
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  // The LiteRT model files must not be compressed in the apk's assets (we stream them from filesDir anyway,
  // but the sample convention is kept so an asset-backed path stays possible).
  androidResources { noCompress += "tflite" }

  // PipelineCheckpoint.read logs on its reject paths, and the JVM tests cover those paths. Without this AGP's
  // mockable android.jar throws on every android.util.Log call, so the checkpoint tests would only be able to
  // exercise the success path.
  testOptions { unitTests { isReturnDefaultValues = true } }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
  api(project(":domain"))
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
  implementation("androidx.core:core-ktx:1.15.0")

  // HTTP client for the device LAN API and model downloads.
  implementation("com.squareup.okhttp3:okhttp:4.12.0")

  // Diarization runtime (Nemotron-3-Diarization, ported from the LiteRT community sample).
  // litert-api carries the Kotlin API and liblitert_jni.so; the runtime libLiteRt*.so is fetched into
  // src/main/jniLibs by fetch-libs.sh (AGP 9 rejects the duplicate com.google.ai.edge.litert namespace
  // that shipping both AARs produces).
  implementation(files("libs/litert-api-classes.jar"))

  // LLM actions runtime (P0 spike). Unpacked by fetch-libs.sh like the two runtimes below: the Maven AAR
  // omits the GPU accelerators (release-only), so a fetch step is needed anyway and one mechanism wins.
  implementation(files("libs/litertlm-classes.jar"))
  // Runtime deps of the LiteRT-LM Kotlin bindings (its POM's compile scope). gson is used in the public
  // API signatures (JsonObject/JsonElement) and by the tool-call plumbing; kotlin-reflect backs the
  // `@Tool`-annotated ToolSet path. Versions follow the bindings' POM, except kotlin-reflect which tracks
  // this project's Kotlin (2.4.20).
  implementation("com.google.code.gson:gson:2.14.0")
  implementation("org.jetbrains.kotlin:kotlin-reflect:2.4.20")

  // Offline speech-to-text. Both runtimes are unpacked by fetch-libs.sh into gitignored classes jars
  // (see .gitignore); a local .aar dependency is rejected by AGP for a library module.
  implementation(files("libs/sherpa-onnx-classes.jar"))

  // Google's second on-device engine (STT seam, plan Q4): ML Kit GenAI speech recognition, Basic mode.
  // A Maven AAR is fine here — only a *local* .aar is rejected for a library module. The engine itself
  // lives behind SttTranscriber, so :core only needs the bindings to compile, not the runtime.
  implementation("com.google.mlkit:genai-speech-recognition:1.0.0-alpha1")

  // Instrumented test harness (validation A/C run the real pipeline on device).
  androidTestImplementation("androidx.test:runner:1.6.2")
  androidTestImplementation("androidx.test:rules:1.6.1")
  androidTestImplementation("androidx.test.ext:junit:1.2.1")

  // JVM unit tests for pure logic with no Android or model dependency (chunk tiling).
  testImplementation("junit:junit:4.13.2")
  // Real org.json for the unit tests: AGP's mockable android.jar only stubs it, and the note.json migration
  // (deviceMac -> origin) is exactly the logic worth pinning without a device.
  testImplementation("org.json:json:20250517")
}
