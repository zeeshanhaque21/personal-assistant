plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.plugin.compose")
}

android {
  namespace = "app.amarnote"
  compileSdk = 37

  defaultConfig {
    applicationId = "app.amarnote"
    minSdk = 31
    targetSdk = 37
    versionCode = 1
    versionName = "0.1.0"
    ndk { abiFilters += "arm64-v8a" }
  }

  // demo: UI on fake services (installs as app.amarnote.demo). live: UI on the real :core engine.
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

  buildFeatures { compose = true }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
  implementation(project(":domain"))
  implementation(project(":core"))

  implementation(platform("androidx.compose:compose-bom:2026.09.00"))
  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.ui:ui-tooling-preview")
  debugImplementation("androidx.compose.ui:ui-tooling")
  implementation("androidx.activity:activity-compose:1.13.0")
}
