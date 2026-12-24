// Plugin versions are declared once here; modules apply them without a version.
plugins {
    kotlin("jvm") version "2.0.21" apply false
    kotlin("plugin.serialization") version "2.0.21" apply false
    // :bench and :app. 8.13 is the newest AGP line that runs on Gradle 8.14 (AGP 9 needs Gradle 9); it
    // supports compileSdk 36.
    id("com.android.application") version "8.13.0" apply false
    kotlin("android") version "2.0.21" apply false
    kotlin("plugin.compose") version "2.0.21" apply false
}
