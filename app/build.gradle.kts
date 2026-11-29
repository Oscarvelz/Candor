plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.oscarvelz.candor"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.oscarvelz.candor"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.2.0"
        // ONNX Runtime ships four ABIs; phones need only the two ARM ones.
        ndk { abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a")) }
    }
    // One fixed signing key for every build, kept in the repo (debug.p12).
    // Without this, each CI runner invents a new debug key and Android
    // refuses to install the new build as an update over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.p12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
