import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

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
            // Desktop/other-OS JNA natives from the commonMain JAR — not used on Android.
            // Keep JNA *classes*; only drop foreign .so/.dll/.jnilib payloads.
            excludes += listOf(
                "com/sun/jna/aix-*/**",
                "com/sun/jna/darwin-*/**",
                "com/sun/jna/win32-*/**",
                "com/sun/jna/linux-*/**",
                "com/sun/jna/freebsd-*/**",
                "com/sun/jna/openbsd-*/**",
                "com/sun/jna/sunos-*/**",
                "com/sun/jna/dragonflybsd-*/**",
            )
        }
        jniLibs {
            // Chaquopy / ffmpeg-kit need .so extracted from the APK.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":composeApp"))
    // Classes come from composeApp’s jna JAR (commonMain). Natives are taken
    // from the official AAR *file only* (not on the runtime classpath) to avoid
    // duplicate com.sun.jna.* classes (JAR vs AAR classes.jar).
}

// ── Official JNA AAR → jniLibs (Gradle-resolved, ABI folders, no manual .so) ──
val jnaAndroidNatives = configurations.create("jnaAndroidNatives") {
    isTransitive = false
}
dependencies {
    jnaAndroidNatives("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
}

val syncJnaAndroidNatives = tasks.register("syncJnaAndroidNatives") {
    group = "build"
    description = "Extract official jna AAR jni/<abi>/libjnidispatch.so into jniLibs"
    val aarFiles = jnaAndroidNatives.incoming.files
    // Stage under build/ so we do not collide with slotifyFfiCopyAndroid’s
    // outputs on src/main/jniLibs (Gradle overlapping-output errors).
    val staging = layout.buildDirectory.dir("jna-android-natives")
    val destDir = layout.projectDirectory.dir("src/main/jniLibs")
    inputs.files(aarFiles)
    outputs.dir(staging)
    doLast {
        val aar = aarFiles.singleFile
        val stage = staging.get().asFile
        stage.deleteRecursively()
        project.copy {
            from(project.zipTree(aar))
            // Only ABIs we ship (matches abiFilters). AAR also has armeabi/mips/…
            include("jni/arm64-v8a/**/*.so")
            include("jni/x86_64/**/*.so")
            into(stage)
            includeEmptyDirs = false
            eachFile {
                // jni/arm64-v8a/libjnidispatch.so → arm64-v8a/libjnidispatch.so
                val segs = relativePath.segments.drop(1)
                relativePath = org.gradle.api.file.RelativePath(true, *segs.toTypedArray())
            }
        }
        project.copy {
            from(stage)
            into(destDir)
            include("**/*.so")
        }
        val so = destDir.asFile.walkTopDown().filter { it.name == "libjnidispatch.so" }.toList()
        require(so.size >= 2) {
            "jna AAR sync failed — expected 2 libjnidispatch.so under jniLibs, got ${so.size}: $so"
        }
        println("syncJnaAndroidNatives: ${so.joinToString { it.relativeTo(destDir.asFile).path }}")
    }
}

tasks.matching { it.name == "assembleDebug" || it.name == "slotifyApk" }.configureEach {
    dependsOn(slotifyFfiCopyAndroid)
    dependsOn(syncJnaAndroidNatives)
}
// AGP reads jniLibs/ here — declare the dependency explicitly (Gradle 9 validation).
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(slotifyFfiCopyAndroid)
    dependsOn(syncJnaAndroidNatives)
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

// ── Rust dynamics: cross-compile slotify-dynamic-processor → jniLibs ──
// Same crate as the desktop VLC filter; Android packages only the cdylib.
// Release for RT audio. Outputs gitignored under engine/target/*-android/.
val slotifyDynBuildAndroid = tasks.register<Exec>("slotifyDynBuildAndroid") {
    group = "rust"
    description = "cargo build -p slotify-dynamic-processor for Android ABIs"
    val cargo = file("${System.getProperty("user.home")}/.cargo/bin/cargo")
    workingDir = rootProject.layout.projectDirectory.dir("engine").asFile
    commandLine(
        cargo.absolutePath, "build", "-p", "slotify-dynamic-processor",
        "--release",
        "--target", "aarch64-linux-android",
        "--target", "x86_64-linux-android",
    )
    inputs.files(
        fileTree("${rootProject.projectDir}/engine/slotify-dynamic-processor/src"),
        file("${rootProject.projectDir}/engine/slotify-dynamic-processor/Cargo.toml"),
        file("${rootProject.projectDir}/engine/Cargo.toml"),
        file("${rootProject.projectDir}/engine/Cargo.lock"),
        file("${rootProject.projectDir}/engine/.cargo/config.toml"),
    )
    outputs.files(
        file("${rootProject.projectDir}/engine/target/aarch64-linux-android/release/libslotify_dynamic_processor.so"),
        file("${rootProject.projectDir}/engine/target/x86_64-linux-android/release/libslotify_dynamic_processor.so"),
    )
}

val slotifyDynCopyAndroid = tasks.register<Copy>("slotifyDynCopyAndroid") {
    group = "rust"
    description = "Copy Android libslotify_dynamic_processor.so into androidApp jniLibs"
    dependsOn(slotifyDynBuildAndroid)
    into(layout.projectDirectory.dir("src/main/jniLibs"))
    from("${rootProject.projectDir}/engine/target/aarch64-linux-android/release") {
        include("libslotify_dynamic_processor.so")
        into("arm64-v8a")
    }
    from("${rootProject.projectDir}/engine/target/x86_64-linux-android/release") {
        include("libslotify_dynamic_processor.so")
        into("x86_64")
    }
}

// ── slotify-waveform (seek-bar FFT) → jniLibs ──
val slotifyWaveBuildAndroid = tasks.register<Exec>("slotifyWaveBuildAndroid") {
    group = "rust"
    description = "cargo build -p slotify-waveform for Android ABIs"
    workingDir = rootProject.layout.projectDirectory.dir("engine").asFile
    // Build both ABIs via a shell one-liner (Gradle Exec is one command).
    commandLine(
        "sh", "-c",
        "cargo build -p slotify-waveform --release --target aarch64-linux-android && " +
            "cargo build -p slotify-waveform --release --target x86_64-linux-android",
    )
    inputs.files(
        fileTree("${rootProject.projectDir}/engine/slotify-waveform/src"),
        file("${rootProject.projectDir}/engine/slotify-waveform/Cargo.toml"),
        file("${rootProject.projectDir}/engine/Cargo.toml"),
        file("${rootProject.projectDir}/engine/Cargo.lock"),
    )
    outputs.files(
        file("${rootProject.projectDir}/engine/target/aarch64-linux-android/release/libslotify_waveform.so"),
        file("${rootProject.projectDir}/engine/target/x86_64-linux-android/release/libslotify_waveform.so"),
    )
}

val slotifyWaveCopyAndroid = tasks.register<Copy>("slotifyWaveCopyAndroid") {
    group = "rust"
    description = "Copy libslotify_waveform.so into androidApp jniLibs"
    dependsOn(slotifyWaveBuildAndroid)
    into(layout.projectDirectory.dir("src/main/jniLibs"))
    from("${rootProject.projectDir}/engine/target/aarch64-linux-android/release") {
        include("libslotify_waveform.so")
        into("arm64-v8a")
    }
    from("${rootProject.projectDir}/engine/target/x86_64-linux-android/release") {
        include("libslotify_waveform.so")
        into("x86_64")
    }
}

tasks.matching { it.name == "assembleDebug" || it.name == "slotifyApk" }.configureEach {
    dependsOn(slotifyFfiCopyAndroid)
    dependsOn(slotifyDynCopyAndroid)
    dependsOn(slotifyWaveCopyAndroid)
}
// AGP reads jniLibs/ here — declare the dependency explicitly (Gradle 9 validation).
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(slotifyFfiCopyAndroid)
    dependsOn(slotifyDynCopyAndroid)
    dependsOn(slotifyWaveCopyAndroid)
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

// ── Build-time check: JNA + engine + dynamics natives, correct ELF arch, 16 KB ──
// Fails packageDebug if a required .so is missing, wrong machine, or not 16 KB-aligned.
val verifyAndroidNatives = tasks.register("verifyAndroidNatives") {
    group = "verification"
    description = "Assert jnidispatch + slotify_engine + dynamic_processor + waveform per ABI (ELF + 16KB)"
    val apkProvider = layout.buildDirectory.file("outputs/apk/debug/androidApp-debug.apk")
    inputs.file(apkProvider)
    doLast {
        val apk = apkProvider.get().asFile
        require(apk.isFile) { "APK missing: ${apk.absolutePath}" }
        val required = mapOf(
            "lib/arm64-v8a/libjnidispatch.so" to 0xb7,      // EM_AARCH64
            "lib/arm64-v8a/libslotify_engine.so" to 0xb7,
            "lib/arm64-v8a/libslotify_dynamic_processor.so" to 0xb7,
            "lib/arm64-v8a/libslotify_waveform.so" to 0xb7,
            "lib/x86_64/libjnidispatch.so" to 0x3e,         // EM_X86_64
            "lib/x86_64/libslotify_engine.so" to 0x3e,
            "lib/x86_64/libslotify_dynamic_processor.so" to 0x3e,
            "lib/x86_64/libslotify_waveform.so" to 0x3e,
        )
        ZipFile(apk).use { zip ->
            val entries = zip.entries().asSequence().map { it.name }.toSet()
            for ((path, expectMachine) in required) {
                check(path in entries) { "APK missing native: $path" }
                val data = zip.getInputStream(zip.getEntry(path)).readBytes()
                check(data.size > 64 && data[0] == 0x7f.toByte() && data[1] == 'E'.code.toByte()) {
                    "$path is not ELF"
                }
                val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                val machine = buf.getShort(18).toInt() and 0xffff
                check(machine == expectMachine) {
                    "$path ELF e_machine=0x${machine.toString(16)} expected 0x${expectMachine.toString(16)}"
                }
                val phoff = buf.getLong(32).toInt()
                val phentsize = buf.getShort(54).toInt() and 0xffff
                val phnum = buf.getShort(56).toInt() and 0xffff
                var maxAlign = 0L
                for (i in 0 until phnum) {
                    val off = phoff + i * phentsize
                    if (off + 56 > data.size) break
                    val pType = buf.getInt(off)
                    if (pType == 1) { // PT_LOAD
                        val pAlign = buf.getLong(off + 48)
                        if (pAlign > maxAlign) maxAlign = pAlign
                    }
                }
                check(maxAlign >= 16384L) {
                    "$path PT_LOAD align=$maxAlign (< 16KB) — Android 16KB page-size incompatible"
                }
            }
            val flat = entries.filter {
                it == "lib/libjnidispatch.so" || it.startsWith("lib/jnidispatch")
            }
            check(flat.isEmpty()) { "conflicting flat jnidispatch entries: $flat" }
        }
        println("verifyAndroidNatives: OK (${required.size} natives, ELF + 16KB)")
    }
}

tasks.matching { it.name == "packageDebug" || it.name == "assembleDebug" }.configureEach {
    finalizedBy(verifyAndroidNatives)
}
