plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    `maven-publish`
}

group = "org.privchat"
version = "0.1.0-SNAPSHOT"
repositories { mavenCentral() }

kotlin {
    macosArm64()
    linuxX64()
    linuxArm64()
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
