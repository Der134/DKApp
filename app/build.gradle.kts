import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) {
        f.inputStream().use { load(it) }
    }
}
val releaseStorePath = localProps.getProperty("DKAPP_STORE_FILE")?.trim().orEmpty()
val releaseStoreFile = if (releaseStorePath.isNotEmpty()) rootProject.file(releaseStorePath) else null
val releaseStorePassword = localProps.getProperty("DKAPP_STORE_PASSWORD").orEmpty()
val releaseKeyAlias = localProps.getProperty("DKAPP_KEY_ALIAS").orEmpty()
val releaseKeyPassword = localProps.getProperty("DKAPP_KEY_PASSWORD").orEmpty()
val hasReleaseSigning = releaseStoreFile?.exists() == true &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

val researchAppId = providers.gradleProperty("dkappResearchAppId").orNull?.trim().orEmpty()
val disableMicCapture = providers.gradleProperty("dkappDisableMicCapture").orNull?.toBooleanStrictOrNull()
    ?: researchAppId.isNotEmpty()
val effectiveApplicationId = researchAppId.ifEmpty { "com.dkapp" }
val effectiveAppLabel = if (researchAppId.isNotEmpty()) {
    "DKApp ISO ${researchAppId.substringAfterLast('.').uppercase()}"
} else {
    "DKApp"
}

android {
    namespace = "com.dkapp"
    compileSdk = 36

    defaultConfig {
        applicationId = effectiveApplicationId
        minSdk = 29
        targetSdk = 36
        versionCode = 4
        versionName = "0.3.0-p8.1"
        manifestPlaceholders["dkappLabel"] = effectiveAppLabel
        buildConfigField("boolean", "OFFLINE_NO_MIC_BUILD", disableMicCapture.toString())

        ndk {
            abiFilters += "arm64-v8a"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    androidResources {
        localeFilters += listOf("zh", "en", "da")
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            ndk {
                debugSymbolLevel = "NONE"
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                debugSymbolLevel = "NONE"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    if (disableMicCapture) {
        sourceSets.getByName("debug").manifest.srcFile("src/nomic/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/nomic/AndroidManifest.xml")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "**/libc++_shared.so"
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/*.version"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-audio"))
    implementation(project(":core-asr"))
    implementation(project(":core-mt"))
    implementation(project(":core-danish-nlp"))
    implementation(project(":core-data"))
    implementation(project(":core-dictionary"))
    implementation(project(":core-ui"))
    implementation(project(":feature-benchmark"))
    implementation(project(":feature-session"))
    implementation(project(":feature-review"))
    implementation(project(":feature-dictionary"))
    implementation(project(":feature-overlay"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.junit)
}
