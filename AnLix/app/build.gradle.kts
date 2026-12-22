import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    id("kotlin-parcelize")
}

val versionFile = rootProject.file("version.properties")
val versionProps = Properties().apply {
    if (versionFile.isFile) versionFile.inputStream().use { load(it) }
}
val releaseVersionCode = versionProps.getProperty("versionCode")?.toIntOrNull() ?: 1
// Debug deliveries pass -Panlix.debugVersionCode=N (incremented every build
// handed to the tester) so each new debug APK updates the previous one in
// place. Release builds never pass it and keep version.properties untouched.
val appVersionCode = providers.gradleProperty("anlix.debugVersionCode")
    .orNull?.toIntOrNull() ?: releaseVersionCode
val appVersionName = versionProps.getProperty("versionName") ?: "1.0.0"

// Permanent debug signing key, kept OUTSIDE the repo in the workspace so a
// fresh VM/HOME cannot silently mint a new debug key and break updates on
// the tester's phone (signature conflict). Falls back to the platform
// debug key only when the file is absent (e.g. a plain repo clone).
val anlixDebugKeystore = listOfNotNull(
    System.getenv("ANLIX_DEBUG_KEYSTORE_PATH")?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { file(it) },
    rootProject.file("../../anlix-signing/anlix-debug.keystore")
).firstOrNull { it.isFile }
val apkOutputDir = rootProject.file(
    providers.gradleProperty("anlix.apkOutputDir").orNull ?: ".."
)

android {
    namespace = "com.anlix.shell"
    compileSdk = 35  // Android 15
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.anlix.shell"
        minSdk = 26          // Android 8.0 minimum
        targetSdk = 35       // Target Android 15
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // ARM64 only — the bundled Ubuntu rootfs and proot binary are arm64
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("ANLIX_KEYSTORE_PATH")?.trim()
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                // Blank env vars must not silently become empty passwords.
                storePassword = System.getenv("ANLIX_KEYSTORE_PASSWORD")
                    ?.trim()?.takeIf { it.isNotEmpty() }
                keyAlias = System.getenv("ANLIX_KEY_ALIAS")
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: "anlix"
                keyPassword = System.getenv("ANLIX_KEY_PASSWORD")
                    ?.trim()?.takeIf { it.isNotEmpty() }
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
        if (anlixDebugKeystore != null) {
            create("anlixDebug") {
                storeFile = anlixDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            isDebuggable = true
            if (anlixDebugKeystore != null) {
                signingConfig = signingConfigs.getByName("anlixDebug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "nonJvmMain/**"
            excludes += "commonMain/**"
            excludes += "META-INF/kotlin-project-structure-metadata.json"
            pickFirsts += "META-INF/*.kotlin_module"
        }
        jniLibs {
            // proot binary packaged as .so — preserve exact bytes
            useLegacyPackaging = true
            // Don't compress .so files — proot must be directly executable
            keepDebugSymbols += "**/*.so"
        }
    }

    // Single ARM64 APK — the bundled Ubuntu rootfs and proot binaries are arm64
    splits {
        abi {
            isEnable = false
        }
    }

    // Don't compress specific asset types
    androidResources {
        noCompress += listOf("tar", "xz", "gz", "sh")
    }
}

// Refuse to produce a release artifact without signing credentials. This makes
// accidental unsigned releases impossible; debug builds, unit tests and
// lintRelease (which only pulls in resource packaging) are unaffected.
gradle.taskGraph.whenReady {
    val needsSigning = allTasks.any { it.name == "packageRelease" || it.name == "packageReleaseBundle" }
    val signingEnvBlank = listOf(
        "ANLIX_KEYSTORE_PATH", "ANLIX_KEYSTORE_PASSWORD", "ANLIX_KEY_PASSWORD"
    ).any { System.getenv(it).isNullOrBlank() }
    if (needsSigning && signingEnvBlank) {
        throw GradleException(
            "Release signing is not configured. Set ANLIX_KEYSTORE_PATH, ANLIX_KEYSTORE_PASSWORD, " +
                "ANLIX_KEY_PASSWORD and optionally ANLIX_KEY_ALIAS before building a release."
        )
    }
}

// Every successful signed release build leaves a copy of the APK at the
// workspace root (default: the folder that contains AnLix/) and bumps the
// patch version so the next build gets a fresh file name.
tasks.matching { it.name == "assembleRelease" }.configureEach {
    doLast {
        val apk = layout.buildDirectory
            .file("outputs/apk/release/app-release.apk")
            .get()
            .asFile
        if (!apk.isFile) {
            throw GradleException("Expected signed release APK at ${apk.absolutePath}, but it was not produced.")
        }
        if (!apkOutputDir.isDirectory && !apkOutputDir.mkdirs()) {
            throw GradleException("Could not create APK output directory: ${apkOutputDir.absolutePath}")
        }
        val versionedApk = File(apkOutputDir, "AnLix_v$appVersionName.apk")
        apk.copyTo(versionedApk, overwrite = true)
        logger.lifecycle("Copied release APK to ${versionedApk.absolutePath}")

        // Version bump is opt-in (ANLIX_BUMP_VERSION=1): a build must not
        // silently mutate version.properties as a side effect.
        if (System.getenv("ANLIX_BUMP_VERSION") != "1") {
            logger.lifecycle(
                "Version unchanged ($appVersionName). " +
                    "Set ANLIX_BUMP_VERSION=1 to bump for the next release."
            )
        } else {
        val parts = appVersionName.split(".").toMutableList()
        while (parts.size < 3) parts.add("0")
        val nextVersionName = "${parts[0]}.${parts[1]}.${(parts[2].toIntOrNull() ?: 0) + 1}"
        versionFile.writeText(
            "# AnLix release version. Auto-incremented after every signed release build.\n" +
                "versionCode=${appVersionCode + 1}\n" +
                "versionName=$nextVersionName\n"
        )
        logger.lifecycle("Next release version: $nextVersionName (versionCode ${appVersionCode + 1})")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.commons.compress)
    implementation(libs.tukaani.xz)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
