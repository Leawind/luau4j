pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "luau4j"

// `core` is the library any JVM program can depend on. `mod` wraps it into the loader-visible
// artifact, so the two share one build and one tag. `benchmarks` only measures the library.
include(":core")
include(":mod")
include(":benchmarks")
