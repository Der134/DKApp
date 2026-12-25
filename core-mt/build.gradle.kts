plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.dkapp.mt"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += "arm64-v8a"
        }
        val enableKleidiAi = providers.gradleProperty("dkappEnableKleidiAi")
            .orNull?.equals("true", ignoreCase = true) == true
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_PLATFORM=android-29",
                    "-DDKAPP_ENABLE_KLEIDIAI=${if (enableKleidiAi) "ON" else "OFF"}"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    arguments += "-DCMAKE_BUILD_TYPE=Release"
                }
            }
        }
        release {
            externalNativeBuild {
                cmake {
                    arguments += "-DCMAKE_BUILD_TYPE=Release"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            System.getProperty("dkapp.exportFeeResultsPath")?.let { path ->
                it.systemProperty("dkapp.exportFeeResultsPath", path)
            }
            System.getProperty("dkapp.exportFee215Results")?.let { path ->
                it.systemProperty("dkapp.exportFee215Results", path)
            }
        }
    }
}

dependencies {
    implementation(project(":core-danish-nlp"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
