// AGP 9 compiles Kotlin itself (built-in Kotlin), so Android modules do not apply org.jetbrains.kotlin.android.
plugins {
  id("com.android.application") version "9.4.1" apply false
  id("com.android.library") version "9.4.1" apply false
  id("org.jetbrains.kotlin.jvm") version "2.4.20" apply false
  id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
}
