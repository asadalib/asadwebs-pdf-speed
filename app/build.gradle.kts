plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.asadwebs.pdfspeed"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.asadwebs.pdfspeed"
        minSdk = 24
        targetSdk = 35
        versionCode = 3
        versionName = "1.2"
        ndk { abiFilters.add("arm64-v8a") }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { compose = true }
    // The scanner AAR bundles libopencv_java3.so (18 MB) but its code only
    // ever loads opencv_java4 (from the quickbirdstudios dependency) —
    // the v3 library is dead weight, verified 2026-11-25.
    packaging {
        jniLibs {
            excludes += "lib/arm64-v8a/libopencv_java3.so"
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("io.github.mayuce:AndroidDocumentScanner:1.6.1")
    // Explicit: our own live detector (DocDetector) uses OpenCV directly.
    // This is the SAME OpenCV artifact already in the tree transitively
    // (4.5.2, quickbirdstudios) — declaring it changes nothing in the APK.
    // (org.opencv:opencv:4.12.0 was tried first and broke the build with
    // duplicate OpenCV classes/native libs — two OpenCVs cannot coexist.)
    implementation("com.quickbirdstudios:opencv:4.5.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
