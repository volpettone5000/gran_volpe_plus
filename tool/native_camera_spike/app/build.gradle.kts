plugins {
    id("com.android.application")
}

android {
    namespace = "it.granvolpe.nativecameraspike"
    compileSdk = 36
    androidResources { noCompress += "tflite" }
    defaultConfig {
        applicationId = "it.granvolpe.nativecameraspike"
        minSdk = 23
        targetSdk = 35
        versionCode = 14
        versionName = "2.1-spike"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        create("spikeRelease") {
            // Keep updates compatible with the 1.9.1 APK. The application-specific
            // Android debug key lives outside the repository and is never copied.
            storeFile = file("${System.getenv("USERPROFILE")}/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug {
            // Keep instrumentation installs compatible with the field APK on the Redmi.
            signingConfig = signingConfigs.getByName("spikeRelease")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("spikeRelease")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    val cameraX = "1.6.2"
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    // TensorFlow Lite Interpreter API (Apache-2.0), LiteRT-compatible CPU baseline.
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
