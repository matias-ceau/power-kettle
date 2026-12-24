pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "power-kettle"

include(":analysis")
include(":box")
include(":cli")
include(":bench")
include(":app")
