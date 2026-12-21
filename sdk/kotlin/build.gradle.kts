import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jreleaser.model.Active
import org.jreleaser.model.Signing

plugins {
    kotlin("jvm") version "2.2.21"
    `java-library`
    `maven-publish`
    id("org.jetbrains.dokka") version "2.1.0"
    id("org.jreleaser") version "1.27.0"
}

description = "Idiomatic Kotlin API for polar-offline-licenses: offline keys (leases) for Polar.sh license keys."

dependencies {
    // The Java SDK's types (Verifier, Lease, Licensing, …) are part of this API. Both SDKs share one version.
    api("io.github.kurkik:polar-offline-licenses:$version")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    // Test only: reads ../testdata/vectors.json. Used without the serialization compiler plugin.
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        allWarningsAsErrors.set(true)
        freeCompilerArgs.addAll("-Xjdk-release=17", "-Xjsr305=strict")
    }
}

tasks.jar {
    manifest {
        attributes(
            "Automatic-Module-Name" to "io.github.kurkik.offlinelicenses.kotlin",
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version,
        )
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    // Reproducible jars.
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// ------------------------------------------------------------------------------------------------------------ tests

tasks.test {
    useJUnitPlatform { excludeTags("integration") }
    // ../testdata/vectors.json is read at test time.
    inputs.dir(layout.projectDirectory.dir("../testdata")).withPropertyName("testdata").withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Calls the deployed sandbox server (sdk/TESTING.md); skipped without POL_IT_KEY_* variables.
val integrationTest by tasks.registering(Test::class) {
    description = "Runs the integration tests against a deployed sandbox server."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    outputs.upToDateWhen { false }
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// ------------------------------------------------------------------------------------------------------ publishing

dokka {
    moduleName.set("polar-offline-licenses-kotlin")
    dokkaSourceSets.configureEach {
        includes.from("Module.md")
        jdkVersion.set(17)
        reportUndocumented.set(true)
        externalDocumentationLinks.register("java-sdk") {
            // Only resolvable once the Java SDK is on Maven Central; Dokka skips it when offline.
            url("https://javadoc.io/doc/io.github.kurkik/polar-offline-licenses/latest/")
            packageListUrl("https://javadoc.io/doc/io.github.kurkik/polar-offline-licenses/latest/element-list")
            enabled.set(!version.toString().endsWith("-SNAPSHOT"))
        }
        sourceLink {
            localDirectory.set(file("src/main/kotlin"))
            remoteUrl("https://github.com/kurkik/polar-offline-licenses/tree/master/sdk/kotlin/src/main/kotlin")
        }
    }
}

val javadocJar by tasks.registering(Jar::class) {
    description = "KDoc (Dokka HTML) as the -javadoc.jar Maven Central requires."
    archiveClassifier.set("javadoc")
    from(tasks.dokkaGeneratePublicationHtml)
}

val stagingDeploy = layout.buildDirectory.dir("staging-deploy")

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "polar-offline-licenses-kotlin"
            from(components["java"])
            artifact(javadocJar)
            pom {
                name.set("polar-offline-licenses-kotlin")
                description.set(project.description)
                url.set("https://github.com/kurkik/polar-offline-licenses/tree/master/sdk/kotlin")
                inceptionYear.set("2026")
                licenses {
                    license {
                        name.set("Apache-2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("pakisan")
                        name.set("Pavel Bodiachevskii")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/kurkik/polar-offline-licenses.git")
                    developerConnection.set("scm:git:ssh://git@github.com/kurkik/polar-offline-licenses.git")
                    url.set("https://github.com/kurkik/polar-offline-licenses")
                }
                issueManagement {
                    system.set("GitHub")
                    url.set("https://github.com/kurkik/polar-offline-licenses/issues")
                }
            }
        }
    }
    repositories {
        // `./gradlew publish` only writes here; JReleaser uploads this directory (sdk/RELEASING.md).
        maven {
            name = "staging"
            url = uri(stagingDeploy)
        }
    }
}

jreleaser {
    gitRootSearch.set(true)
    project {
        name.set("polar-offline-licenses-kotlin")
        description.set("Offline keys for Polar.sh license keys: Kotlin SDK")
        license.set("Apache-2.0")
        links { homepage.set("https://github.com/kurkik/polar-offline-licenses") }
        authors.set(listOf("Pavel Bodiachevskii"))
        inceptionYear.set("2026")
    }
    signing {
        pgp {
            // Your local gpg; gpg-agent asks for the passphrase (sdk/RELEASING.md).
            active.set(Active.ALWAYS)
            armored.set(true)
            mode.set(Signing.Mode.COMMAND)
        }
    }
    deploy {
        maven {
            mavenCentral {
                create("sonatype") {
                    active.set(Active.ALWAYS)
                    url.set("https://central.sonatype.com/api/v1/publisher")
                    stagingRepository(stagingDeploy.get().asFile.path)
                }
            }
        }
    }
    release {
        // The GitHub release is made by hand (sdk/RELEASING.md); JReleaser only deploys to Central.
        github {
            skipRelease.set(true)
            skipTag.set(true)
            token.set("unused")
        }
    }
}
