plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.blueocean.ai"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.blueocean.ai"
        minSdk = 34
        targetSdk = 35
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull()
            ?: System.getenv("BLUEOCEAN_VERSION_CODE")?.toIntOrNull()
            ?: 25
        versionName = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() }
            ?: System.getenv("BLUEOCEAN_VERSION_NAME")?.takeIf { it.isNotBlank() }
            ?: "2.6.0-internal"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val updateRepo = (project.findProperty("githubUpdateRepo") as String?)?.takeIf { it.isNotBlank() }
            ?: System.getenv("GITHUB_UPDATE_REPO")?.takeIf { it.isNotBlank() }
            ?: "FroggerGR/BlueOcean"
        val updateToken = (project.findProperty("githubUpdateToken") as String?)
            ?: System.getenv("GITHUB_UPDATE_TOKEN")
            ?: ""
        buildConfigField("String", "GITHUB_UPDATE_REPO", "\"$updateRepo\"")
        buildConfigField("String", "GITHUB_UPDATE_TOKEN", "\"$updateToken\"")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
            ?: (project.findProperty("androidKeystorePath") as String?)
        if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                    ?: (project.findProperty("androidKeystorePassword") as String?)
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                    ?: (project.findProperty("androidKeyAlias") as String?)
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
                    ?: (project.findProperty("androidKeyPassword") as String?)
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
            val isCiReleaseTask = System.getenv("CI") == "true" &&
                gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
            signingConfig = signingConfigs.findByName("release")
                ?: if (isCiReleaseTask) {
                    throw org.gradle.api.GradleException(
                        "Persistent release keystore is required for CI release builds (ANDROID_KEYSTORE_PATH missing)."
                    )
                } else {
                    signingConfigs.getByName("debug")
                }
        }
        debug {
            isMinifyEnabled = false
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
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("gguf", "bin", "sha256", "onnx")
    }

    packaging {
        jniLibs {
            // Required so Hexagon FastRPC can fopen() libggml-htp-v*.so from nativeLibraryDir
            useLegacyPackaging = true
            // Preserve custom SWIV ELF sections inside Hexagon HTP skeleton libraries
            keepDebugSymbols += "**/libggml-htp-*.so"
        }
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Live CameraX preview (front/back flip, pinch + 1x/2x/3x zoom, torch, live frame capture) for Voice Call Vision
    val cameraxVersion = "1.4.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // On-device offline ML Kit OCR + Image Labeling & EXIF metadata for Apple-Intelligence-style photo tools
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("androidx.exifinterface:exifinterface:1.4.2")

    // On-device Kokoro-82M neural TTS runtime (arm64-v8a static-link ONNX Runtime)
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // Android provides org.json at runtime; include it only for JVM unit tests
    testImplementation("org.json:json:20240303")
}
