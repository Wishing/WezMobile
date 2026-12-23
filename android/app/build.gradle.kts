import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val rustJniOutput = layout.buildDirectory.dir("generated/rustJniLibs/debug")
val rustJniOutputRelease = layout.buildDirectory.dir("generated/rustJniLibs/release")
val cargoExecutable = providers.environmentVariable("CARGO").orElse(
    providers.systemProperty("user.home").map { home ->
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val exe = if (isWindows) "cargo.exe" else "cargo"
        val candidate = File(home, ".cargo/bin/$exe")
        if (candidate.exists()) candidate.absolutePath else exe
    }
)
val localSdkProperties = Properties().apply {
    val localPropsFile = listOf(
        rootProject.file("local.properties"),
        rootProject.file("../local.properties"),
    ).firstOrNull { it.exists() }
    if (localPropsFile != null) {
        localPropsFile.inputStream().use { load(it) }
    }
}
val androidNdkHome = System.getenv("ANDROID_NDK_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
    ?: System.getenv("ANDROID_NDK_ROOT")?.takeIf { it.isNotBlank() }?.let(::File)
    ?: run {
        val sdkDir = localSdkProperties.getProperty("sdk.dir")
            ?: System.getenv("ANDROID_HOME")
            ?: System.getenv("ANDROID_SDK_ROOT")
            ?: error("Android SDK directory not found. Set ANDROID_HOME or local.properties sdk.dir.")
        File(sdkDir, "ndk/27.3.13750724")
    }
val releaseStoreFilePath = System.getenv("RELEASE_STORE_FILE")?.takeIf { it.isNotBlank() }
    ?: localSdkProperties.getProperty("release.storeFile")?.takeIf { it.isNotBlank() }
val releaseStorePassword = System.getenv("RELEASE_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: localSdkProperties.getProperty("release.storePassword")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = System.getenv("RELEASE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: localSdkProperties.getProperty("release.keyAlias")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = System.getenv("RELEASE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: localSdkProperties.getProperty("release.keyPassword")?.takeIf { it.isNotBlank() }
val releaseStoreFile = releaseStoreFilePath?.let(::File)?.takeIf { it.isFile }
val hasReleaseSigning = releaseStoreFile != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "com.wishing.wezmobile"
    compileSdk = 37
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.wishing.wezmobile"
        minSdk = 24
        targetSdk = 35
        versionCode = 411
        versionName = "0.4.11"

        ndk {
            abiFilters.add("arm64-v8a")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
            // Uses formal release keystore when RELEASE_* env vars or
            // local.properties release.* entries are configured; falls back
            // to debug signing for local developer builds.
            isDebuggable = !hasReleaseSigning
            signingConfig = signingConfigs.getByName(if (hasReleaseSigning) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    sourceSets {
        getByName("debug") {
            jniLibs.directories.add(rustJniOutput.get().asFile.absolutePath)
        }
        getByName("release") {
            jniLibs.directories.add(rustJniOutputRelease.get().asFile.absolutePath)
        }
    }
}

val buildRustAndroidRelease by tasks.registering(Exec::class) {
    group = "build"
    description = "Build the ARM64 Rust JNI library for the Android release APK"

    val rustRoot = rootProject.layout.projectDirectory.dir("../rust")
    workingDir(rustRoot.asFile)
    inputs.file(rustRoot.file("Cargo.toml"))
    inputs.file(rustRoot.file("Cargo.lock"))
    inputs.file(rustRoot.file("wezmobile-core/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-core/src"))
    inputs.file(rustRoot.file("wezmobile-font/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-font/src"))
    inputs.dir(rustRoot.dir("wezmobile-font/assets"))
    inputs.file(rustRoot.file("wezmobile-mux/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-mux/src"))
    inputs.file(rustRoot.file("wezmobile-render/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-render/src"))
    inputs.file(rustRoot.file("wezmobile-runtime/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-runtime/src"))
    inputs.file(rustRoot.file("wezmobile-ssh/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-ssh/src"))
    inputs.file(rustRoot.file("vendor/wezterm-client-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/wezterm-client-mobile/src"))
    inputs.file(rustRoot.file("vendor/wezterm-ssh-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/wezterm-ssh-mobile/src"))
    inputs.file(rustRoot.file("vendor/dirs-next-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/dirs-next-mobile/src"))
    inputs.file(rustRoot.file("vendor/termios-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/termios-mobile/src"))
    inputs.file(rustRoot.file("vendor/wezterm-config-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/wezterm-config-mobile/src"))
    inputs.file(rustRoot.file("wezmobile-android/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-android/src"))
    outputs.dir(rustJniOutputRelease)

    environment("ANDROID_NDK_HOME", androidNdkHome.absolutePath)
    System.getenv("CARGO_HOME")?.takeIf { it.isNotBlank() }?.let {
        environment("CARGO_HOME", it)
    }
    commandLine(
        cargoExecutable.get(),
        "ndk",
        "-t", "arm64-v8a",
        "-P", "24",
        "-o", rustJniOutputRelease.get().asFile.absolutePath,
        "build",
        "--manifest-path", rustRoot.file("Cargo.toml").asFile.absolutePath,
        "--package", "wezmobile-android",
        "--release",
    )
}

val buildRustAndroidDebug by tasks.registering(Exec::class) {
    group = "build"
    description = "Build the optimized ARM64 Rust JNI library for the Android debug APK"

    val rustRoot = rootProject.layout.projectDirectory.dir("../rust")
    workingDir(rustRoot.asFile)
    inputs.file(rustRoot.file("Cargo.toml"))
    inputs.file(rustRoot.file("Cargo.lock"))
    inputs.file(rustRoot.file("wezmobile-core/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-core/src"))
    inputs.file(rustRoot.file("wezmobile-font/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-font/src"))
    inputs.dir(rustRoot.dir("wezmobile-font/assets"))
    inputs.file(rustRoot.file("wezmobile-mux/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-mux/src"))
    inputs.file(rustRoot.file("wezmobile-render/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-render/src"))
    inputs.file(rustRoot.file("wezmobile-runtime/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-runtime/src"))
    inputs.file(rustRoot.file("wezmobile-ssh/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-ssh/src"))
    inputs.file(rustRoot.file("vendor/wezterm-client-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/wezterm-client-mobile/src"))
    inputs.file(rustRoot.file("vendor/wezterm-ssh-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/wezterm-ssh-mobile/src"))
    inputs.file(rustRoot.file("vendor/dirs-next-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/dirs-next-mobile/src"))
    inputs.file(rustRoot.file("vendor/termios-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/termios-mobile/src"))
    inputs.file(rustRoot.file("vendor/wezterm-config-mobile/Cargo.toml"))
    inputs.dir(rustRoot.dir("vendor/wezterm-config-mobile/src"))
    inputs.file(rustRoot.file("wezmobile-android/Cargo.toml"))
    inputs.dir(rustRoot.dir("wezmobile-android/src"))
    outputs.dir(rustJniOutput)

    environment("ANDROID_NDK_HOME", androidNdkHome.absolutePath)
    System.getenv("CARGO_HOME")?.takeIf { it.isNotBlank() }?.let {
        environment("CARGO_HOME", it)
    }
    commandLine(
        cargoExecutable.get(),
        "ndk",
        "-t", "arm64-v8a",
        "-P", "24",
        "-o", rustJniOutput.get().asFile.absolutePath,
        "build",
        "--manifest-path", rustRoot.file("Cargo.toml").asFile.absolutePath,
        "--package", "wezmobile-android",
        "--release",
    )
}

tasks.matching { it.name == "mergeDebugJniLibFolders" }.configureEach {
    dependsOn(buildRustAndroidDebug)
}

tasks.matching { it.name == "mergeReleaseJniLibFolders" }.configureEach {
    dependsOn(buildRustAndroidRelease)
}

dependencies {
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
