plugins {
    id("com.android.application")
}

android {
    namespace = "it.granvolpe.nativecameraspike"
    compileSdk = 36
    androidResources { noCompress += "tflite" }
    defaultConfig {
        applicationId = "it.granvolpe.nativecameraspike"
        minSdk = 28
        targetSdk = 35
        versionCode = 30
        versionName = "2.7.1-spike"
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
            // Separate package for archive replay diagnostics; never replace the field release.
            applicationIdSuffix = ".diagnostic"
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
    implementation(project(":gran-volpe-camera-core"))
    val cameraX = "1.6.2"
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    // TensorFlow Lite Interpreter API (Apache-2.0), LiteRT-compatible CPU baseline.
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    // MediaPipe Tasks ObjectDetector decodes EfficientDet-Lite0's raw anchor tensors locally.
    implementation("com.google.mediapipe:tasks-vision:1.5.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

tasks.register<JavaExec>("replayLab") {
    group = "verification"
    description = "Run offline replay variants and generate Markdown/JSON/CSV/PPM diagnostics."
    dependsOn("testDebugUnitTest")
    mainClass.set("it.granvolpe.nativecameraspike.ReplayLabCli")
    classpath = files(
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes"),
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
        layout.buildDirectory.dir("intermediates/javac/debugUnitTest/compileDebugUnitTestJavaWithJavac/classes"),
        layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes"),
        configurations.getByName("debugUnitTestRuntimeClasspath")
    )
    doFirst {
        val archive = project.findProperty("replayArchive")?.toString()
            ?: error("Pass -PreplayArchive=C:/path/to/GranVolpePlus_..._REPLAY.zip")
        args("--archive", archive, "--out", project.findProperty("replayOut")?.toString()
            ?: file("build/replay-report").absolutePath,
            "--from", project.findProperty("replayFromSeconds")?.toString() ?: "0",
            "--to", project.findProperty("replayToSeconds")?.toString() ?: "1.0e9")
        project.findProperty("replayLineSweep")?.toString()?.let { args("--line-sweep", it) }
        project.findProperty("replayMatrixFile")?.toString()?.let { args("--matrix-file", it) }
        listOf("replayBase" to "base", "replayGlobal" to "global", "replayVisual" to "visual",
            "replayTight" to "tight", "replayHistory" to "history", "replayGroundTruth" to "groundTruth")
            .forEach { (property, argument) -> project.findProperty(property)?.toString()?.let { args("--$argument", it) } }
    }
}
