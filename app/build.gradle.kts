plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.silver.shell"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "dev.silver.shell"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.2.0"
        buildConfigField(
            "String",
            "FIRMWARE_MANIFEST_URL",
            "\"http://127.0.0.1:8080/manifest.json\"",
        )
        buildConfigField(
            "String",
            "GPU_MANIFEST_URL",
            "\"https://github.com/vvirei333/SilverAPK/releases/latest/download/gpu.json\"",
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // libskernel.so is launched with ProcessBuilder, so it must exist as a
        // real executable file in nativeLibraryDir instead of living only in
        // the APK zip.
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
