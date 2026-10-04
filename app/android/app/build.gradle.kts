plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.plugin.compose")
}

android {
  namespace = "app.notebuddy"
  compileSdk = 37

  defaultConfig {
    applicationId = "app.notebuddy"
    minSdk = 31
    targetSdk = 37
    versionCode = 1
    versionName = "0.1.0"
    ndk { abiFilters += "arm64-v8a" }
  }

  // demo: UI on fake services (installs as app.notebuddy.demo). live: UI on the real :core engine.
  flavorDimensions += "backend"
  productFlavors {
    create("demo") {
      dimension = "backend"
      applicationIdSuffix = ".demo"
      versionNameSuffix = "-demo"
    }
    create("live") { dimension = "backend" }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      signingConfig = signingConfigs.getByName("debug")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// Kotlin bindings alone compile successfully but cannot run the on-device pipeline.
// Fail before packaging a live APK rather than shipping missing JNI dependencies.
val verifyLiveNativeRuntime by tasks.registering {
  val core = project(":core").projectDir
  val nativeNames = listOf(
    "libsherpa-onnx-jni.so", "libsherpa-onnx-c-api.so", "libsherpa-onnx-cxx-api.so",
    "libonnxruntime.so", "liblitert_jni.so", "libLiteRt.so", "libLiteRtClGlAccelerator.so",
    "liblitertlm_jni.so", "libLiteRtOpenClAccelerator.so", "libLiteRtTopKOpenClSampler.so",
  )
  val files = nativeNames.map { core.resolve("src/main/jniLibs/arm64-v8a/$it") } +
    listOf("sherpa-onnx", "litert-api", "litertlm").map { core.resolve("libs/$it-classes.jar") }
  inputs.files(files)
  doLast {
    val missing = files.filter { !it.isFile || it.length() == 0L }
    check(missing.isEmpty()) {
      "Live native runtime is incomplete: ${missing.joinToString { it.name }}. " +
        "Run bash core/fetch-libs.sh from app/android before building a live APK."
    }
  }
}

tasks.matching { it.name.startsWith("mergeLive") && it.name.endsWith("NativeLibs") }.configureEach {
  dependsOn(verifyLiveNativeRuntime)
}

dependencies {
  implementation(project(":domain"))
  implementation(project(":core"))

  implementation(platform("androidx.compose:compose-bom:2026.09.00"))
  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.ui:ui-tooling-preview")
  debugImplementation("androidx.compose.ui:ui-tooling")
  implementation("androidx.activity:activity-compose:1.13.0")
  implementation("androidx.compose.animation:animation")
  implementation("androidx.compose.material:material-icons-extended")
  implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
  implementation("androidx.core:core-ktx:1.15.0")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

  // Backdrop blur for the glass surfaces (Haze 2.0: core + typed blur effect).
  implementation("dev.chrisbanes.haze:haze:2.0.0")
  implementation("dev.chrisbanes.haze:haze-blur:2.0.0")

  testImplementation("junit:junit:4.13.2")
}
