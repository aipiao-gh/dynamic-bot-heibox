pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "dynamic-bot-heibox"

val localCore = file("../dynamic-bot-core")
if (localCore.isDirectory && providers.gradleProperty("useLocalCore").orNull != "false") {
    includeBuild(localCore)
}
