plugins {
    id("com.android.application")
    kotlin("android")
}

repositories {
    google()
    mavenCentral()
}

android {
    namespace = "org.powerkettle.bench"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.powerkettle.bench"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }

    // Two builds of the same app: "large" asks Android for the large heap (it measures speed and
    // cannot run out early); "normal" runs in the standard app heap (memory class), so a run that
    // finishes there proves the analysis fits a normal app. Both install side by side.
    flavorDimensions += "heap"
    productFlavors {
        create("large") {
            dimension = "heap"
            manifestPlaceholders["largeHeap"] = "true"
            manifestPlaceholders["appLabel"] = "PowerKettle bench"
        }
        create("normal") {
            dimension = "heap"
            applicationIdSuffix = ".normal"
            manifestPlaceholders["largeHeap"] = "false"
            manifestPlaceholders["appLabel"] = "PowerKettle bench (normal memory)"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The clip is built from the oracle output, not committed (see copyClip).
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/clip"))
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":analysis"))
}

// assets/clip.pkraw: the oracle's mixed_demo run, tiled to 30 minutes on the phone.
val copyClip by tasks.registering(Copy::class) {
    dependsOn(":analysis:generateOracle")
    from(project(":analysis").layout.buildDirectory.file("oracle/mixed_demo/run.pkraw"))
    rename { "clip.pkraw" }
    into(layout.buildDirectory.dir("generated/clip"))
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(copyClip)
}
