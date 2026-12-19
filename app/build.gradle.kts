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

// Supply -PgsiRoot=/path/to/gsi-root for a standalone service payload.
val guestRoot = rootProject.file(providers.gradleProperty("gsiRoot").orElse("../../gsi-root").get())
val guestAssets = layout.buildDirectory.dir("generated/guestAssets")
val packageGuestFramework by tasks.registering(Sync::class) {
    val framework = guestRoot.resolve("system/framework")
    val services = framework.resolve("services.jar")
    val platform = framework.resolve("org.lineageos.platform.jar")
    val guestApps = listOf(
        "SystemUI" to guestRoot.resolve("system/system_ext/priv-app/SystemUI/SystemUI.apk"),
        "Launcher3QuickStep" to guestRoot.resolve("system/system_ext/priv-app/Launcher3QuickStep/Launcher3QuickStep.apk"),
        "Settings" to guestRoot.resolve("system/system_ext/priv-app/Settings/Settings.apk"),
        "Jelly" to guestRoot.resolve("system/product/app/Jelly/Jelly.apk"),
        "LatinIME" to guestRoot.resolve("system/product/app/LatinIME/LatinIME.apk"),
        "PackageInstaller" to guestRoot.resolve("system/priv-app/PackageInstaller/PackageInstaller.apk"),
        "DocumentsUI" to guestRoot.resolve("system/priv-app/DocumentsUI/DocumentsUI.apk"),
        "SettingsProvider" to guestRoot.resolve("system/priv-app/SettingsProvider/SettingsProvider.apk"),
        "NetworkStack" to guestRoot.resolve("system/priv-app/NetworkStack/NetworkStack.apk"),
        "InputDevices" to guestRoot.resolve("system/priv-app/InputDevices/InputDevices.apk"),
        "SettingsIntelligence" to guestRoot.resolve("system/product/priv-app/SettingsIntelligence/SettingsIntelligence.apk"),
        "Dialer" to guestRoot.resolve("system/product/priv-app/Dialer/Dialer.apk"),
        "Contacts" to guestRoot.resolve("system/product/priv-app/Contacts/Contacts.apk"),
        "ContactsProvider" to guestRoot.resolve("system/priv-app/ContactsProvider/ContactsProvider.apk"),
        "TeleService" to guestRoot.resolve("system/priv-app/TeleService/TeleService.apk"),
        "Telecom" to guestRoot.resolve("system/priv-app/Telecom/Telecom.apk"),
        "DownloadProvider" to guestRoot.resolve("system/priv-app/DownloadProvider/DownloadProvider.apk"),
        "DownloadProviderUi" to guestRoot.resolve("system/priv-app/DownloadProviderUi/DownloadProviderUi.apk"),
        "ExternalStorageProvider" to guestRoot.resolve("system/priv-app/ExternalStorageProvider/ExternalStorageProvider.apk"),
        "MediaProviderLegacy" to guestRoot.resolve("system/priv-app/MediaProviderLegacy/MediaProviderLegacy.apk"),
        "NetworkStack" to guestRoot.resolve("system/priv-app/NetworkStack/NetworkStack.apk"),
        "webview" to guestRoot.resolve("system/product/app/webview/webview.apk")
    )
    into(guestAssets)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    into("silver/guest-apps") { guestApps.forEach { (name, file) -> from(file) { rename { "$name.apk" } } } }
    doFirst { guestApps.forEach { (_, file) -> require(file.isFile) { "Missing GSI application $file" } } }
    into("silver/framework") {
        from(services, platform)
        from(zipTree(services)) { include("classes2.dex", "classes3.dex") }
    }
    doFirst { require(platform.isFile) { "Missing $platform. Set -PgsiRoot to the extracted crDroid root." } }
}
android.sourceSets.getByName("main").assets.srcDir(guestAssets.get().asFile)
tasks.named("preBuild").configure { dependsOn(packageGuestFramework) }
