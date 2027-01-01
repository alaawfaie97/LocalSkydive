import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.localskydive.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.localskydive.agent"
        minSdk = 30
        targetSdk = 34
        versionCode = 10
        versionName = "2.3.0"
        val buildTime = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    // Optional Rootless ARM64 PRoot/Python Sandbox native layer (16KB ELF aligned).
    // Automatically enabled when Android NDK 27 + CMake 3.22 are installed (or via -PsandboxNativeBuild=true).
    val sdkDirPath = System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: File(System.getenv("LOCALAPPDATA") ?: "", "Android/Sdk").absolutePath
    val hasSandboxNdk = File(sdkDirPath, "ndk/27.0.12077973").isDirectory &&
        File(sdkDirPath, "cmake/3.22.1").isDirectory &&
        file("src/main/cpp/third_party/proot/src/cli/proot.c").isFile
    val enableSandboxNative = (project.findProperty("sandboxNativeBuild") as? String)?.equals("true", ignoreCase = true)
        ?: hasSandboxNdk
    if (enableSandboxNative) {
        ndkVersion = "27.0.12077973"
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        aidl = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Freedive Phase 6 — Gemini Nano (on-device system model via ML Kit · genai-prompt 1.0.0)
    implementation("com.google.mlkit:genai-prompt:1.0.0")
    // Freedive Phase 7 — WebRTC live call session (gpt-live-1.2 · io.github.webrtc-sdk:android 150.7871.10)
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Document & On-Device OCR Studio (PDFBox + 16KB-aligned ONNX Runtime for PP-OCRv5)
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
