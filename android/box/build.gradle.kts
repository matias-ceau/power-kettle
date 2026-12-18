plugins {
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":analysis"))

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(17)
}

// The firmware's trace of the store and the core: the parity test replays it.
val repoRoot = rootProject.projectDir.parentFile
val traceFile = repoRoot.resolve("firmware/test/test_core/box_trace.inc")

tasks.test {
    useJUnitPlatform()
    inputs.file(traceFile)
    systemProperty("repo.root", repoRoot.absolutePath)
}
