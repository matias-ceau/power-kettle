pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "power-kettle"

include(":analysis")
include(":cli")
include(":bench")
