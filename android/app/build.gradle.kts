plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing comes ONLY from environment variables (GitHub Actions
// secrets in CI). The keystore and its passwords never live in this repo.
// Local builds without those variables fall back to the debug key so
// `assembleRelease` still produces an installable APK for testing; the
// release workflow sets MUSEDECK_REQUIRE_RELEASE_SIGNING=1 so a missing
// secret fails the build instead of silently shipping a debug-signed APK.
val releaseKeystorePath: String? = System.getenv("MUSEDECK_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val requireReleaseSigning = System.getenv("MUSEDECK_REQUIRE_RELEASE_SIGNING") == "1"
if (requireReleaseSigning && releaseKeystorePath == null) {
    throw GradleException(
        "MUSEDECK_REQUIRE_RELEASE_SIGNING=1 but MUSEDECK_KEYSTORE_PATH is not set. " +
            "Refusing to build a release APK without the release keystore secret."
    )
}

android {
    namespace = "com.musedeck.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.musedeck.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 38
        versionName = "0.5.0-drama17"
    }

    signingConfigs {
        if (releaseKeystorePath != null) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                // The current release keystore is PKCS12; a .jks path
                // still works for anyone building with an old JKS file.
                storeType = System.getenv("MUSEDECK_KEYSTORE_TYPE")
                    ?: if (releaseKeystorePath.endsWith(".jks")) "JKS" else "PKCS12"
                storePassword = System.getenv("MUSEDECK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MUSEDECK_KEY_ALIAS") ?: "musedeck"
                keyPassword = System.getenv("MUSEDECK_KEY_PASSWORD")
                // Play Protect / installer modern: skema tanda tangan
                // v2+v3 eksplisit (v1 lama tidak dipakai, minSdk 26).
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (releaseKeystorePath != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // The WireGuard tunnel library uses Java 8+ APIs; desugaring keeps
        // them working on minSdk 26 devices.
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    lint {
        // Gate kualitas: warning pun menggagalkan build. Tidak ada
        // suppress diam-diam; perbaiki akar masalahnya atau catat
        // pengecualian eksplisit di lint.xml dengan alasan.
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    // Cek pembaruan berkala + notifikasi sopan (opt-in pengguna).
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // Official WireGuard embeddable tunnel library (Apache-2.0).
    // Latest stable on Maven Central at time of writing; do not downgrade
    // to the 2021 builds.
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    testImplementation("junit:junit:4.13.2")
    // org.json asli untuk unit test parser rilis (stub Android melempar).
    testImplementation("org.json:json:20240303")
}
