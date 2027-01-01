plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val patchedOpenhongguoAar = providers.gradleProperty("patchedOpenhongguoAar").orNull
val patchedOpenhongguoAarFile = patchedOpenhongguoAar?.let { rootProject.file(it) }
val packagingRequested = gradle.startParameter.taskNames.any { taskName ->
    val task = taskName.substringAfterLast(':')
    task.startsWith("assemble", ignoreCase = true) ||
        task.startsWith("package", ignoreCase = true) ||
        task.startsWith("bundle", ignoreCase = true)
}
if (packagingRequested && patchedOpenhongguoAarFile == null) {
    throw GradleException(
        "HongguoTV Lite APK builds must use the maintained OpenHongGuo AAR. " +
            "Build it using the repository workflow, then pass -PpatchedOpenhongguoAar=<path>."
    )
}
if (packagingRequested && patchedOpenhongguoAarFile?.isFile != true) {
    throw GradleException("Maintained OpenHongGuo AAR was not found: ${patchedOpenhongguoAarFile?.absolutePath}")
}

android {
    namespace = "com.xiaobei206.hongguotvlite"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.xiaobei206.hongguotvlite"
        minSdk = 21
        targetSdk = 28
        versionCode = 12
        versionName = "0.1.11"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // This app is distributed by direct APK sideloading, not through Google Play.
    // Keep targetSdk 28 for legacy-device behavior and suppress only Play-specific target-SDK lint.
    lint {
        disable += "ExpiredTargetSdkVersion"
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.jks")
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("RELEASE_KEY_ALIAS")
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
        }
    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = false
            if (file("release.jks").isFile &&
                !System.getenv("RELEASE_KEYSTORE_PASSWORD").isNullOrBlank() &&
                !System.getenv("RELEASE_KEY_ALIAS").isNullOrBlank() &&
                !System.getenv("RELEASE_KEY_PASSWORD").isNullOrBlank()
            ) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    if (patchedOpenhongguoAarFile != null) implementation(files(patchedOpenhongguoAarFile))
    implementation(libs.androidx.core)
    implementation(libs.compose.runtime)
    implementation(libs.coroutines.android)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.ui)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
