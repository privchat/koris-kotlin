plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    `maven-publish`
    signing
}

group = "com.netonstream"
version = providers.gradleProperty("korisReleaseVersion").getOrElse("0.1.0")
repositories { mavenCentral() }

kotlin {
    macosArm64()
    linuxX64()
    linuxArm64()
    // C bindings exist only in platform klibs, not nativeMain metadata.
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/openssl/kotlin")
    }
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("com.netonstream:io:0.5.0")
            implementation("com.netonstream:tls:0.4.0")
            implementation("com.netonstream:openssl:4.1.0-1")
            implementation("com.netonstream:msgtrans:0.5.1")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}

// Inspect resolved variants too, including transitive dependencies of the transport.
tasks.register("checkSdkDependencies") {
    val graphs = kotlin.targets.mapNotNull { target ->
        if (target.name == "metadata") null
        else configurations.getByName(target.compilations.getByName("main").compileDependencyConfigurationName)
            .incoming.resolutionResult.rootComponent
    }
    doLast {
        graphs.forEach { graph ->
            val visited = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
            fun inspect(component: org.gradle.api.artifacts.result.ResolvedComponentResult) {
                if (!visited.add(component.id)) return
                component.moduleVersion?.let {
                    check(it.group != "com.netonstream" || (it.name != "neton" && !it.name.startsWith("neton-"))) {
                        "Framework dependency in SDK: $it"
                    }
                }
                component.dependencies.forEach {
                    if (it is org.gradle.api.artifacts.result.ResolvedDependencyResult) inspect(it.selected)
                    else error("Unresolved dependency: ${it.requested}")
                }
            }
            inspect(graph.get())
        }
    }
}

// Keep the KMP root and platform artifact IDs assigned by the Kotlin plugin.
publishing {
    repositories {
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging"))
        }
    }
    publications.withType<MavenPublication>().configureEach {
        // Each signing task owns its .asc output, including the documentation jar.
        val publicationName = name
        artifact(tasks.register<Jar>("${publicationName}ApiDocsJar") {
            archiveClassifier.set("javadoc")
            destinationDirectory.set(layout.buildDirectory.dir("api-docs/$publicationName"))
            from("README.md", "SPEC.md")
        })
        pom {
            name.set("Koris Kotlin")
            description.set("Kotlin/Native client for Koris configuration and service discovery.")
            url.set("https://github.com/privchat/koris-kotlin")
            licenses {
                license {
                    name.set("Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0")
                }
            }
            developers {
                developer {
                    id.set("privchat")
                    name.set("Koris contributors")
                }
            }
            scm {
                url.set("https://github.com/privchat/koris-kotlin")
                connection.set("scm:git:https://github.com/privchat/koris-kotlin.git")
                developerConnection.set("scm:git:ssh://git@github.com/privchat/koris-kotlin.git")
            }
        }
    }
}

// All stable artifacts must be signed, including local staging.
if (!version.toString().endsWith("-SNAPSHOT") || providers.gradleProperty("korisReleaseVersion").isPresent) {
    require(version.toString().matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.]+)?""")) &&
            !version.toString().endsWith("-SNAPSHOT")) { "Expected a release version" }
    signing {
        val key = providers.gradleProperty("signingInMemoryKey").orNull
        if (!key.isNullOrBlank()) {
            useInMemoryPgpKeys(key, providers.gradleProperty("signingInMemoryKeyPassword").orNull)
        }
        isRequired = true
        sign(publishing.publications)
    }
}
