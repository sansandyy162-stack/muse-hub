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
        // v1.0.37: library resmi Psiphon (AAR) — repo Maven di GitHub
        // Psiphon-Labs. Dibatasi ke grup ca.psiphon saja.
        maven {
            url = uri("https://raw.github.com/Psiphon-Labs/psiphon-tunnel-core-Android-library/master")
            content { includeGroup("ca.psiphon") }
        }
    }
}
rootProject.name = "Muse Hub"
include(":app")
