plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.dkapp.asr"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":sherpa-onnx-aar"))
    api(project(":piper-phonemize-aar"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
