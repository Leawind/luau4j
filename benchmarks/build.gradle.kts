plugins {
    `java`
    id("com.diffplug.spotless")
    id("me.champeau.jmh") version "0.7.4"
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

spotless {
    java {
        target("src/**/*.java")
        googleJavaFormat("2.0.0")
    }
}

repositories {
    mavenCentral()
}

dependencies {
    jmhImplementation(project(":core"))
}

tasks.named("check") {
    dependsOn(tasks.named("jmhClasses"))
}

/**
 * The library loads its native half from the class path, so the staged directory joins the JMH class
 * path, the way the test suite of `:core` puts it on the test class path. The plugin packages that
 * class path into the jar JMH runs from, and the JMH forks inherit it, so they load the native half.
 */
tasks.withType<me.champeau.jmh.JMHTask>().configureEach {
    dependsOn(":core:stageNativeResources")
    jmhClasspath.from(project(":core").layout.buildDirectory.dir("generated/native-resources"))
}
