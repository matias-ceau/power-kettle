plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
}

repositories {
    google()
    mavenCentral()
}

android {
    namespace = "org.powerkettle.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "org.powerkettle.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions.unitTests.all { it.useJUnitPlatform() }

    lint {
        warningsAsErrors = false
        abortOnError = true
        // Versions are pinned to what runs on this Kotlin and Gradle (see android/build.gradle.kts).
        disable += listOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable")
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":analysis"))
    implementation(project(":box"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2025.05.00"))
    implementation("androidx.compose.material3:material3")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    androidTestImplementation(platform("androidx.compose:compose-bom:2025.05.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// Debug builds only: the simulated box plays the oracle's mixed_demo run (as :bench does), so
// what it records can be analysed. Built from the oracle output, not committed.
abstract class CopyClip : DefaultTask() {
    @get:InputFile
    abstract val clip: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun copy() {
        clip.get().asFile.copyTo(assets.get().file("clip.pkraw").asFile, overwrite = true)
    }
}

val copyClip by tasks.registering(CopyClip::class) {
    dependsOn(":analysis:generateOracle")
    clip.set(project(":analysis").layout.buildDirectory.file("oracle/mixed_demo/run.pkraw"))
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyClip, CopyClip::assets)
    }
}
