plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

// Compile the production service as-is with in-memory substitutes for Android and JNI.
// Only this standalone test project sees the substitutes.
val production = layout.projectDirectory.dir("../../composeApp/src")
val platform = "kotlin/dev/local/veil/platform"
val serviceSources = tasks.register<Sync>("copyServiceSources") {
    from(production) {
        include("androidMain/$platform/VeilVpnService.kt")
        include("androidMain/$platform/VpnSessionClock.kt")
        include("jvmShared/$platform/ReloadTickets.kt")
        include("jvmShared/$platform/StartTickets.kt")
        include("jvmShared/$platform/TunnelTransactions.kt")
        include("commonMain/kotlin/dev/local/veil/core/TunnelOptions.kt")
    }
    into(layout.buildDirectory.dir("service"))
}

// Extract just the declarations from the two files that also import Android APIs
// or reference unrelated application types. Fail visibly if a boundary changes.
val models = tasks.register("extractModels") {
    val api = production.file("commonMain/$platform/AppContainer.kt")
    val core = production.file("androidMain/$platform/VeilCore.kt")
    val output = layout.buildDirectory.file("models/Models.kt")
    inputs.files(api, core)
    outputs.dir(layout.buildDirectory.dir("models"))
    doLast {
        fun declaration(file: File, start: String, end: String): String {
            val text = file.readText()
            val first = text.indexOf(start)
            val limit = text.indexOf(end, first)
            check(first >= 0 && limit > first) { "Update declaration boundaries in ${file.name}" }
            return text.substring(first, limit)
        }
        val status = declaration(api.asFile, "enum class VpnPhase", "interface VpnController")
        val launch = declaration(core.asFile, "internal data class CoreLaunchOptions", "internal object VeilCore")
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText("package dev.local.veil.platform\n\n$status\n$launch")
        }
    }
}

kotlin {
    jvm()
    sourceSets {
        val jvmTest by getting {
            kotlin.srcDir(serviceSources)
            kotlin.srcDir(models)
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.json)
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("kotlinx.coroutines.fast.service.loader", "false")
    systemProperty("java.awt.headless", "true")
    testLogging { events("passed", "failed", "standardOut") }
}
