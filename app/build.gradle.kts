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
        versionCode = 7
        versionName = "1.4.0"
        // ONNX Runtime ships four ABIs; phones need only the two ARM ones.
        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a"))
            // The CI emulator is x86_64; phones never get this one.
            if (project.hasProperty("emulatorAbi")) abiFilters.add("x86_64")
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
        // The build people install. Android runs a debuggable app without most
        // of its speed work, so image code came out several times slower.
        // Same key, so it still installs over the version before it.
        debug { isDebuggable = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // The RAW reader: LibRaw and Candor's own developer.
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
