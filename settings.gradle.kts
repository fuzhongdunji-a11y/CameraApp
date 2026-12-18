pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}



dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // usb-serial-for-android（Pi との USB シリアル）
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "CameraApp"
include(":app")
