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
    useJUnitPlatform { excludeTags("slow", "slow-parity") }
    dependsOn(generateOracle)
    systemProperty("oracle.dir", oracleDir.get().asFile.absolutePath)
}

// The 30-minute lean batch chain against the public motionStages chain, bit for bit (tagged
// `slow-parity`; run by slowTest): the reference chain holds a whole Motion, so its own heap.
val slowParityTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs the 30-minute chain parity tests (tagged slow-parity)."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("slow-parity") }
    maxHeapSize = "512m"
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
    dependsOn(generateOracle, slowParityTest)
    systemProperty("oracle.dir", oracleDir.get().asFile.absolutePath)
    testLogging { showStandardStreams = true }
}

// Memory guard: each 30-minute case of the speed check (batch, batch with unbridged gaps, live feed
// then finish()) on the oracle's mixed_demo clip, in its own JDK 17 JVM, failing on an
// OutOfMemoryError. Limits about 10 % or more above the smallest heap where three runs in a row
// passed (default G1, 4-core machine, 2026-12-17: batch 144 MB (140 passes 2 of 3), gaps 140 MB
// or less, live 160 MB (156 fails)); G1 varies by a 4 MB step or two between runs.
// ./gradlew :analysis:heapCheck (the source: HeapCheck.kt, which also measures retained heap)
val heapCases = mapOf("batch" to "156m", "gaps" to "164m", "live" to "180m")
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

// Result-identity dump for speed work: every result of every oracle scenario and of the 30-minute
// tiles at full precision in one file (IdentityDump.kt), to be compared byte for byte before and
// after a change. ./gradlew :analysis:identityDump -PdumpOut=/path/file [-PdumpNoTiles]
tasks.register<JavaExec>("identityDump") {
    group = "verification"
    description = "Writes every analysis result (oracle scenarios, 30-minute tiles) to one file."
    dependsOn(generateOracle)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("org.powerkettle.analysis.IdentityDumpKt")
    val out = providers.gradleProperty("dumpOut").orElse(layout.buildDirectory.file("identity.txt").get().asFile.absolutePath)
    args(listOfNotNull(oracleDir.get().asFile.absolutePath, out.get(), if (project.hasProperty("dumpNoTiles")) "--no-tiles" else null))
    maxHeapSize = "1g"
}

// Speed check of the 30-minute cases (SpeedCheck.kt): medians of 3 warm runs per stage, in the
// slow tests' 256 MB heap. ./gradlew :analysis:speedCheck [-PspeedRuns=3] [-PspeedCases=batch,gaps,live,hang]
tasks.register<JavaExec>("speedCheck") {
    group = "verification"
    description = "Times the 30-minute batch, gapped batch and live cases and the long hang (medians of warm runs)."
    dependsOn(generateOracle)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("org.powerkettle.analysis.SpeedCheckKt")
    args(
        oracleDir.get().file("mixed_demo/run.pkraw").asFile.absolutePath,
        providers.gradleProperty("speedRuns").getOrElse("3"),
        providers.gradleProperty("speedCases").getOrElse("batch,gaps,live,hang"),
    )
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) })
    maxHeapSize = "256m"
    providers.gradleProperty("speedJvmArgs").orNull?.let { jvmArgs(it.split(' ')) } // e.g. a profiler
}
