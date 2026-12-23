import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing is optional. When the KEYSTORE_FILE environment variable points at a keystore
// (the GitHub Actions workflow decodes one from repository secrets) the release APK is signed
// with it; otherwise it falls back to the debug key so the APK is still installable.
val releaseKeystore: String? = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "app.videoslowmo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tithebarnsoftware.sjslomo"
        minSdk = 29
        targetSdk = 36
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "1.0.0"

        // The horse-detection library ships native code per CPU; modern phones are all arm64.
        ndk {
            abiFilters += listOf("arm64-v8a")
            // The CI emulator is x86_64: -PtestAbi=x86_64 adds it for the instrumented-test build only.
            (project.findProperty("testAbi") as String?)?.let { abiFilters += listOf(it) }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The TensorFlow Lite model must stay uncompressed so it can be memory-mapped.
    androidResources {
        noCompress += "tflite"
    }

    signingConfigs {
        if (releaseKeystore != null && file(releaseKeystore).exists()) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")

    // On-device object detection, used to find the horse for the jump suggestions.
    implementation("com.google.mediapipe:tasks-vision:0.10.26")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// The EfficientDet-Lite0 detector model (Apache-2.0, ~4.5 MB) is downloaded at build time rather than
// committed to the repository. It is only fetched when missing, so rebuilds work offline.
val detectorModel = layout.projectDirectory.file("src/main/assets/efficientdet_lite0.tflite").asFile
val downloadDetectorModel by tasks.registering {
    outputs.file(detectorModel)
    doLast {
        if (!detectorModel.exists() || detectorModel.length() < 1_000_000L) {
            detectorModel.parentFile.mkdirs()
            val url = URI(
                "https://storage.googleapis.com/mediapipe-models/object_detector/" +
                    "efficientdet_lite0/float32/1/efficientdet_lite0.tflite",
            ).toURL()
            val connection = url.openConnection()
            connection.connectTimeout = 30_000
            connection.readTimeout = 120_000
            connection.getInputStream().use { input ->
                detectorModel.outputStream().use { output -> input.copyTo(output) }
            }
            check(detectorModel.length() > 1_000_000L) { "Downloaded detector model looks truncated" }
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(downloadDetectorModel) }
