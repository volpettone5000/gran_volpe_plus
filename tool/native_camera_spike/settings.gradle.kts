pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "GranVolpeNativeCameraSpike"
include(":app")
include(":gran-volpe-camera-core")
project(":gran-volpe-camera-core").projectDir = file("../../packages/gran_volpe_camera/android/core")
