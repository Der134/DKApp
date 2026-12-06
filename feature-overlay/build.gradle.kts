plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.dkapp.overlay"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // 严格遵守 P3 省内存红线：纯原生 Android View 悬浮窗，禁止在本模块引入 Compose 渲染树
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-data"))
    implementation(project(":core-mt"))
    implementation(project(":feature-session"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
