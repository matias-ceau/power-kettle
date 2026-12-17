plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

repositories {
    mavenCentral()
}

dependencies {
    // api: the public API takes and returns its JSON types (JsonObject in RawLog, summary())
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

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
    useJUnitPlatform { excludeTags("slow") }
    dependsOn(generateOracle)
    systemProperty("oracle.dir", oracleDir.get().asFile.absolutePath)
}

// The 30-minute timing test (tagged `slow`, excluded from `test`): ./gradlew :analysis:slowTest
val slowTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs the tests tagged slow (30-minute JVM timings)."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("slow") }
    // Review Focus 5: a whole 30-minute session must fit the phone's standard app heap
    maxHeapSize = "256m"
    dependsOn(generateOracle)
    systemProperty("oracle.dir", oracleDir.get().asFile.absolutePath)
    testLogging { showStandardStreams = true }
}

// Memory guard: each 30-minute case of the speed check (batch, batch with unbridged gaps, live feed
// then finish()) on the oracle's mixed_demo clip, in its own JDK 17 JVM under a heap about 10 %
// above the smallest that passes (default G1, measured 2026-12-17 in 4 MB steps: batch 136 MB,
// gaps 144-152 MB, live 148-152 MB); an OutOfMemoryError fails the task.
// ./gradlew :analysis:heapCheck (the source: HeapCheck.kt, which also measures retained heap)
val heapCases = mapOf("batch" to "150m", "gaps" to "164m", "live" to "168m")
val heapChecks = heapCases.map { (case, heap) ->
    tasks.register<JavaExec>("heapCheck${case.replaceFirstChar { it.uppercase() }}") {
        group = "verification"
        description = "Runs the 30-minute $case case of the speed check in a $heap heap."
        dependsOn(generateOracle)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set("org.powerkettle.analysis.HeapCheckKt")
        args(oracleDir.get().file("mixed_demo/run.pkraw").asFile.absolutePath, case)
        javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) })
        maxHeapSize = heap
        jvmArgs("-XX:+ExitOnOutOfMemoryError")
    }
}
tasks.register("heapCheck") {
    group = "verification"
    description = "Runs every 30-minute case of the speed check under its heap limit."
    dependsOn(heapChecks)
}
