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
        // Espelho do Maven Central no Google Cloud ANTES do Central
        // principal: neste sandbox o repo.maven.apache.org sofre reset
        // de conexão pelo proxy de saída, e o espelho é o caminho
        // confiável (já usado para o ffmpeg-kit, removido do Central).
        // v1.0.3: o youtubedl-android 0.18.1 (Maven Central) só resolve
        // por aqui.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "universal-downloader"
include(":app")
