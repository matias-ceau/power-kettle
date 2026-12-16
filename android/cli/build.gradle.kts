plugins {
    kotlin("jvm")
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":analysis")) // brings kotlinx-serialization-json (an api dependency of :analysis)

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("org.powerkettle.cli.MainKt")
    applicationName = "powerkettle"
}

// The tests read the oracle fixtures (run.pkraw, info.txt) that :analysis generates.
val oracleDir = project(":analysis").layout.buildDirectory.dir("oracle")

tasks.test {
    useJUnitPlatform()
    dependsOn(":analysis:generateOracle")
    systemProperty("oracle.dir", oracleDir.get().asFile.absolutePath)
}
