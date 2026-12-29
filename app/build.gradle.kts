plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.iptvcast"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // Up to 0.20 this was app.iptvcast. See Handover.kt.
        applicationId = providers.gradleProperty("appId").getOrElse("app.iptvplayer.cast")
        resValue("string", "app_name", if (applicationId == "app.iptvcast") "IPTV Cast (old)" else "IPTV Player")
        minSdk = 26
        targetSdk = 36
        versionCode = 23
        versionName = "0.23"
        // Where the app looks for newer versions. Tests can point it at another address.
        val updates = providers.gradleProperty("updateSource").getOrElse("https://raw.githubusercontent.com/ThymoFieten/iptv-player/main/latest.json")
        buildConfigField("String", "UPDATE_SOURCE", "\"$updates\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // A fixed test key, so that every new build installs over the previous one.
    signingConfigs.getByName("debug") {
        storeFile = rootProject.file("debug.keystore")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
    }
    // What the phones get. Android runs a debug build many times slower, because it can be stopped and inspected at any moment.
    // The code is not shrunk, so that crash reports stay readable and Google Cast finds its classes.
    buildTypes { release { signingConfig = signingConfigs.getByName("debug") } }
    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("androidx.mediarouter:mediarouter:1.9.1")
    implementation("com.google.android.gms:play-services-cast-framework:23.0.0")
    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
}
