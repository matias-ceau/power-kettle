plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(17)
}

// The oracle: the Python analysis run on simulated sessions, written as inputs and expected
// outputs (tests/oracle/make_oracle.py). The tests read the fixtures from `oracle.dir`.
val repoRoot = rootProject.projectDir.parentFile
val oracleDir = layout.buildDirectory.dir("oracle")

val generateOracle by tasks.registering(Exec::class) {
    group = "verification"
    description = "Generates the oracle fixtures with the Python analysis."
    workingDir = repoRoot
    commandLine("python3", "tests/oracle/make_oracle.py", oracleDir.get().asFile.absolutePath)
    environment("PYTHONPATH", repoRoot.absolutePath)
    inputs.files(
        fileTree(repoRoot.resolve("powerkettle")) { include("**/*.py") },
        fileTree(repoRoot.resolve("tests/oracle")) { include("**/*.py") },
        repoRoot.resolve("tests/sim_pipeline.py"),
        repoRoot.resolve("tests/test_live.py"),
    )
    outputs.dir(oracleDir)
}

tasks.test {
    useJUnitPlatform()
    dependsOn(generateOracle)
    systemProperty("oracle.dir", oracleDir.get().asFile.absolutePath)
}
