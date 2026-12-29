plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("dev.detekt")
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
        // The release sets the number, see ci/release.py. Local builds have the lowest one.
        versionCode = providers.gradleProperty("versionCode").getOrElse("1").toInt()
        versionName = if (versionCode == 1) "dev" else "0.$versionCode"
        // Where the app looks for newer versions. Tests can point it at another address.
        val updates = providers.gradleProperty("updateSource").getOrElse("https://raw.githubusercontent.com/ThymoFieten/iptv-player/main/latest.json")
        buildConfigField("String", "UPDATE_SOURCE", "\"$updates\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Only the release has the key of the published app. Other builds get the key of the computer they are made on.
    val key = providers.environmentVariable("SIGNING_KEY_FILE").orNull
    if (key != null) {
        signingConfigs.getByName("debug") {
            storeFile = file(key)
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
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
    testOptions.unitTests {
        isIncludeAndroidResources = true
        // The log on GitHub has to tell what went wrong.
        all {
            it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2/")
        }
    }
    lint {
        warningsAsErrors = true
        abortOnError = true
        // Newer versions come out all the time. A check must not turn red without a change in the code.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
        // The handover provider checks its caller itself. Free space is only a guess for the user.
        // When someone moves to a new phone, Android may take the login and favourites along.
        disable += setOf("ExportedContentProvider", "UsableSpace", "DataExtractionRules")
    }
}

detekt {
    buildUponDefaultConfig = true
    baseline = rootProject.file("config/detekt-baseline.xml")
    parallel = true
    config.setFrom(rootProject.file("config/detekt.yml"))
}

kotlin.compilerOptions {
    allWarningsAsErrors = true
    freeCompilerArgs.add("-Xwarning-level=DEPRECATION:warning") // A newer library may deprecate things at any time.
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

    detektPlugins("dev.detekt:detekt-rules-ktlint-wrapper:2.0.0-alpha.8")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
}
