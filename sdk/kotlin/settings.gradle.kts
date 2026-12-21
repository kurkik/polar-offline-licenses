rootProject.name = "polar-offline-licenses-kotlin"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // The Java SDK, while both are 1.0.0-SNAPSHOT: `cd ../java && ./mvnw -q install -DskipTests` (README.md).
        mavenLocal {
            content { includeGroup("io.github.kurkik") }
        }
        mavenCentral()
    }
}
