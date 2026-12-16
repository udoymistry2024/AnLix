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
val appVersionCode = versionProps.getProperty("versionCode")?.toIntOrNull() ?: 1
val appVersionName = versionProps.getProperty("versionName") ?: "1.0.0"
val apkOutputDir = rootProject.file(
    providers.gradleProperty("anlix.apkOutputDir").orNull ?: ".."
)

android {
    namespace = "com.mobilelinux"
    compileSdk = 35  // Android 15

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
            val keystorePath = System.getenv("ML_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ML_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ML_KEY_ALIAS") ?: "mobilelinux"
                keyPassword = System.getenv("ML_KEY_PASSWORD")
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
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
    if (needsSigning && System.getenv("ML_KEYSTORE_PATH").isNullOrBlank()) {
        throw GradleException(
            "Release signing is not configured. Set ML_KEYSTORE_PATH, ML_KEYSTORE_PASSWORD, " +
                "ML_KEY_PASSWORD and optionally ML_KEY_ALIAS before building a release."
        )
    }
}

// Every successful signed release build leaves a copy of the APK at the
// workspace root (default: the folder that contains MobileLinux/) and bumps the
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
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.commons.compress)
    implementation(libs.tukaani.xz)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
