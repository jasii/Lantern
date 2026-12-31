import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release key lives outside the repo. Updates only install if signed with the same key.
val signing = Properties().apply {
    val file = File(System.getProperty("user.home"), "keys/lantern-signing.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val appVersion = "1.29.1"

android {
    namespace = "app.lantern.player"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "app.lantern.player"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersion.split(".").fold(0) { acc, part -> acc * 100 + part.toInt() }
        versionName = appVersion
    }

    signingConfigs {
        if (signing.isNotEmpty()) {
            create("release") {
                storeFile = File(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("password")
                keyAlias = "lantern"
                keyPassword = signing.getProperty("password")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            // R8 drops unused code and resources; names are left alone, see proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.05.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.fragment:fragment-ktx:1.8.5")

    // Biometric Parent Lock
    implementation("androidx.biometric:biometric:1.1.0")

    // Media3 ExoPlayer + MediaSession
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-session:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("androidx.media3:media3-cast:1.11.2")

    // Periodic offline sync (listening done offline, fresh manifest)
    implementation("androidx.work:work-runtime-ktx:2.10.1")

    // Networking & Image loading
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Home screen widget (phones only)
    implementation("androidx.glance:glance-appwidget:1.2.0")

    // QR code for TV sign-in
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
}
