import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// ── BuildInfo: branch + timestamp written into the loading screen ─────────
// Single source for splash identity: BRANCH / VERSION / BUILD_TIME live only
// in BuildInfo.kt (generated here). UI must read BuildInfo.* — never inline.
// Always rewrite at execution time: a declared outputs.file alone left this
// UP-TO-DATE forever and the splash stuck on an old branch (user 2026-12-06).
val generateBuildInfo = tasks.register("generateBuildInfo") {
    val buildInfoFile = layout.projectDirectory
        .file("src/commonMain/kotlin/com/slotify/app/BuildInfo.kt").asFile
    outputs.file(buildInfoFile)
    outputs.upToDateWhen { false }
    doLast {
        val branch = providers.exec {
            commandLine("git", "rev-parse", "--abbrev-ref", "HEAD")
            workingDir = rootProject.projectDir
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim().ifBlank { "unknown" }
        val versionFile = rootProject.projectDir.resolve("VERSION")
        val version = if (versionFile.isFile) versionFile.readText().trim() else "0.0.0"
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        buildInfoFile.writeText(
            """
            |package com.slotify.app
            |
            |/**
            | * Public build identity for the loading screen — **generated** by
            | * `:composeApp:generateBuildInfo` (git branch + VERSION + timestamp).
            | * Do not hand-edit; do not duplicate these values in UI code.
            | * Every Kotlin compile depends on the generator.
            | */
            |object BuildInfo {
            |    /** Current git branch (e.g. `0.3.9`). */
            |    val BRANCH: String = "$branch"
            |    /** Release line from the root `VERSION` file. */
            |    val VERSION: String = "$version"
            |    /** Local clock when this build’s sources were compiled. */
            |    val BUILD_TIME: String = "$stamp"
            |}
            |
            """.trimMargin(),
        )
        println("BuildInfo: branch=$branch version=$version time=$stamp")
    }
}

// Every Kotlin compile that reads commonMain must wait for BuildInfo rewrite.
tasks.matching {
    it.name.startsWith("compile") && it.name.contains("Kotlin", ignoreCase = true)
}.configureEach {
    dependsOn(generateBuildInfo)
}
// Explicit Android hook (AGP/KMP task names vary across Gradle versions).
tasks.matching { it.name == "compileAndroidMain" || it.name == "compileKotlinDesktop" }
    .configureEach { dependsOn(generateBuildInfo) }

kotlin {
    // AGP 9 supported KMP Android target (not com.android.application/library).
    android {
        namespace = "com.slotify.app"
        compileSdk = 37
        minSdk = 26
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
        // commonTest sources exist — opt in so they actually run on Android host.
        withHostTest {}
    }
    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    sourceSets {
        commonMain.dependencies {
            // Direct coordinates — compose.runtime / foundation / … accessors are deprecated.
            // Versions match ComposePlugin.Dependencies for CMP 1.12.2 (material3 is 1.9.0).
            implementation("org.jetbrains.compose.runtime:runtime:1.12.2")
            implementation("org.jetbrains.compose.foundation:foundation:1.12.2")
            implementation("org.jetbrains.compose.material3:material3:1.9.0")
            implementation("org.jetbrains.compose.ui:ui:1.12.2")
            implementation("org.jetbrains.compose.components:components-resources:1.12.2")
            implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            // Shared writeAudioMetadata lives in commonMain (both targets JVM).
            implementation(libs.jaudiotagger)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        getByName("desktopMain") {
            dependencies {
                // OS-specific desktop runtime (was compose.desktop.currentOs).
                implementation("org.jetbrains.compose.desktop:desktop-jvm-linux-x64:1.12.2")
                implementation(libs.ktor.client.cio)
                implementation(libs.jaudiotagger)
                implementation(libs.vlcj)
                implementation(libs.jna)
                implementation(libs.jna.platform)
                // MPRIS session bus (Noctalia / playerctl) — desktop only.
                implementation(libs.dbus.java)
                // Read Floorp/Firefox cookies.sqlite for the sp_dc browser-session path.
                implementation(libs.sqlite.jdbc)
                // org.json — standard JSON parser used by our metadata providers
                // (present in android.jar; desktop needs this artifact).
                implementation(libs.org.json)
            }
        }
        getByName("desktopTest") {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        getByName("androidMain") {
            dependencies {
                implementation(libs.androidx.activity.compose)
                implementation(libs.ktor.client.okhttp)
                // Same tag reader as desktop — matching must see identical titles/artists.
                implementation(libs.jaudiotagger)
                // yt-dlp on Android via Chaquopy (search + download). Desktop keeps system yt-dlp.
                implementation(libs.yt.dlp.android)
                // Stream-copy remux into whitelist extensions (opus/mp4) — never re-encode.
                implementation(libs.ffmpeg.kit.audio)
            }
        }
    }
}

compose.desktop {
    application {
        mainClass = "com.slotify.app.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "Slotify"
            packageVersion = "0.1.0"
        }
    }
}

// Headless: import a public Spotify playlist URL and match the local library.
//   ./gradlew :composeApp:populatePlaylist --args="https://open.spotify.com/playlist/…"
tasks.register<JavaExec>("populatePlaylist") {
    group = "slotify"
    description = "Import a Spotify playlist URL and match against library roots"
    val compilation = kotlin.targets.getByName("desktop")
        .compilations.getByName("main")
    dependsOn(compilation.compileTaskProvider)
    classpath = compilation.output.allOutputs + configurations.getByName("desktopRuntimeClasspath")
    mainClass.set("com.slotify.app.tools.PopulateCliKt")
    standardInput = System.`in`
}

// One-off: operational JSON → schema/slotify-v1.sql database (prep for SQLite cutover).
//   ./gradlew :composeApp:migrateJsonToSqlite --args="--verify"
tasks.register<JavaExec>("migrateJsonToSqlite") {
    group = "slotify"
    description = "Migrate app-private JSON stores into slotify-migrated.db (schema v1)"
    val compilation = kotlin.targets.getByName("desktop")
        .compilations.getByName("main")
    dependsOn(compilation.compileTaskProvider)
    classpath = compilation.output.allOutputs + configurations.getByName("desktopRuntimeClasspath")
    mainClass.set("com.slotify.app.tools.MigrateJsonToSqliteKt")
    workingDir = rootProject.projectDir
}
