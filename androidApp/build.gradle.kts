plugins {
    alias(libs.plugins.android.application)
}

android {
    // Thin APK shell — shared code lives in :composeApp (KMP library).
    namespace = "com.slotify.app.shell"
    // 37 required by androidx.compose 1.12.x + okhttp 5.5 AAR metadata.
    compileSdk = 37

    defaultConfig {
        applicationId = "com.slotify.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        // yt-dlp-android + ffmpeg-kit ship arm64-v8a and x86_64 only (no 32-bit).
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Shared debug keystore (committed on purpose — repo is private) so every
    // workstation signs with the same key and APKs install over each other on a
    // device without uninstalling (which wipes app-private data). Valid 2026–2056.
    signingConfigs {
        create("sharedDebug") {
            storeFile = file("signing/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("sharedDebug")
        }
    }

    sourceSets["main"].manifest.srcFile("src/main/AndroidManifest.xml")

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // Chaquopy / ffmpeg-kit need .so extracted from the APK.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":composeApp"))
}

// ── T8: cross-compile slotify-ffi → jniLibs/{arm64-v8a,x86_64}/libslotify_engine.so ──
// Needs rustup targets aarch64-linux-android + x86_64-linux-android (engine/.cargo/config.toml
// points at the NDK). Output is gitignored; regenerate before packaging an APK.
val slotifyFfiBuildAndroid = tasks.register<Exec>("slotifyFfiBuildAndroid") {
    group = "rust"
    description = "cargo build -p slotify-ffi for Android ABIs (engine/target/*-android/)"
    val cargo = file("${System.getProperty("user.home")}/.cargo/bin/cargo")
    workingDir = rootProject.layout.projectDirectory.dir("engine").asFile
    commandLine(
        cargo.absolutePath, "build", "-p", "slotify-ffi",
        "--target", "aarch64-linux-android",
        "--target", "x86_64-linux-android",
    )
    inputs.files(
        fileTree("${rootProject.projectDir}/engine/slotify-ffi/src"),
        fileTree("${rootProject.projectDir}/engine/slotify-db/src"),
        file("${rootProject.projectDir}/engine/slotify-ffi/Cargo.toml"),
        file("${rootProject.projectDir}/engine/slotify-db/Cargo.toml"),
        file("${rootProject.projectDir}/engine/Cargo.toml"),
        file("${rootProject.projectDir}/engine/.cargo/config.toml"),
    )
    outputs.files(
        file("${rootProject.projectDir}/engine/target/aarch64-linux-android/debug/libslotify_engine.so"),
        file("${rootProject.projectDir}/engine/target/x86_64-linux-android/debug/libslotify_engine.so"),
    )
}

val slotifyFfiCopyAndroid = tasks.register<Copy>("slotifyFfiCopyAndroid") {
    group = "rust"
    description = "Copy Android libslotify_engine.so into androidApp jniLibs"
    dependsOn(slotifyFfiBuildAndroid)
    into(layout.projectDirectory.dir("src/main/jniLibs"))
    from("${rootProject.projectDir}/engine/target/aarch64-linux-android/debug") {
        include("libslotify_engine.so")
        into("arm64-v8a")
    }
    from("${rootProject.projectDir}/engine/target/x86_64-linux-android/debug") {
        include("libslotify_engine.so")
        into("x86_64")
    }
}

tasks.matching { it.name == "assembleDebug" || it.name == "slotifyApk" }.configureEach {
    dependsOn(slotifyFfiCopyAndroid)
}
// AGP reads jniLibs/ here — declare the dependency explicitly (Gradle 9 validation).
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(slotifyFfiCopyAndroid)
}

// Convenience: copy the debug APK to `slotify.apk` at the repo root so
// APK-sharing repos always publish the same filename.
tasks.register("slotifyApk") {
    dependsOn("assembleDebug")
    doLast {
        val apk = layout.buildDirectory.file("outputs/apk/debug/androidApp-debug.apk").get().asFile
        val out = rootProject.layout.projectDirectory.file("slotify.apk").asFile
        check(apk.isFile) { "missing ${apk.absolutePath}" }
        apk.copyTo(out, overwrite = true)
        println("slotify.apk → ${out.absolutePath} (${out.length()} bytes)")
    }
}
