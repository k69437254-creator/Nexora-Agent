plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.aram.nexora"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.aram.nexora"
        minSdk = 26
        targetSdk = 35
        versionCode = 21
        versionName = "2.4.0"
    }
    // Release signing credentials come only from environment variables
    // (GitHub Actions secrets), never from the repository.
    val ksPath = System.getenv("NEXORA_KEYSTORE_PATH")
    signingConfigs {
        create("release") {
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("NEXORA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("NEXORA_KEY_ALIAS") ?: "nexora"
                keyPassword = System.getenv("NEXORA_KEY_PASSWORD") ?: System.getenv("NEXORA_KEYSTORE_PASSWORD")
            }
        }
    }
    // Local debug builds use آرام's existing signing key when present
    // (signing/ is gitignored) so updates install over his current app;
    // CI without the file falls back to the default debug key.
    val localDebugKs = rootProject.file("signing/debug.keystore")
    if (localDebugKs.exists()) {
        signingConfigs.getByName("debug") {
            storeFile = localDebugKs
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes { getByName("release") {
        isMinifyEnabled = false
        if (!ksPath.isNullOrBlank()) signingConfig = signingConfigs.getByName("release")
    } }
    buildFeatures { compose = true }
    lint { checkReleaseBuilds = false }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1,DEPENDENCIES,LICENSE,LICENSE.txt,NOTICE,NOTICE.txt}" }
        // Embedded Tor runs libtor.so as a subprocess: native libs must
        // be extracted to disk, not loaded straight from the APK.
        jniLibs { useLegacyPackaging = true }
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Official TDLib (Telegram MTProto) with prebuilt Android binaries.
    implementation("dev.g000sha256:tdl-coroutines:5.0.0")
    // Embedded Tor client (Guardian Project, BSD-3): ships libtor.so,
    // run locally as a subprocess exposing SOCKS5 on 127.0.0.1 for the
    // Telegram bot. No external proxy, no step from آرام.
    implementation("info.guardianproject:tor-android:0.4.8.16")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
configurations.all {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-stdlib:2.2.20")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.2.20")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.2.20")
    }
}

// A hanging scenario test must fail fast, never stall CI for hours.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    timeout.set(java.time.Duration.ofMinutes(5))
}
