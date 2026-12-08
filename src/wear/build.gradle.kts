import java.io.FileInputStream
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The standalone Wear OS app: its own Connect device that plays on the watch, signed in through the
// phone app over the Wear Data Layer. Shares the phone's applicationId so the Data Layer pairs them.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

android {
    namespace = "ch.snepilatch.wear"
    compileSdk = 37

    val keystorePropertiesFile = rootProject.file("key.properties")
    val keystoreProperties = Properties()
    if (keystorePropertiesFile.exists()) {
        keystoreProperties.load(FileInputStream(keystorePropertiesFile))
    }
    val localProperties = Properties()
    rootProject.file("local.properties").takeIf { it.exists() }?.let { file ->
        FileInputStream(file).use { localProperties.load(it) }
    }

    defaultConfig {
        applicationId = "ch.snepilatch.app"
        minSdk = 30
        targetSdk = 37
        versionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 118
        versionName = project.findProperty("appVersionName") as String? ?: "3.1.1"
        // The watch has no settings screen to enter a Loki endpoint in, so a local build takes the
        // developer's from local.properties. Empty (console logging only) everywhere else.
        val loki = localProperties.getProperty("loki.endpoint", "")
        buildConfigField("String", "LOKI_ENDPOINT", "\"$loki\"")
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
            }
        }
    }

    buildTypes {
        release {
            // The Data Layer only pairs apps signed with the same key as the phone's.
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = false
        }
    }

    // The phone's flavors exactly: the Data Layer pairs a watch build only with the phone build of
    // the same applicationId.
    flavorDimensions += "environment"
    productFlavors {
        create("prod") {
            dimension = "environment"
        }
        create("dev") {
            dimension = "environment"
            applicationIdSuffix = ".dev" + ((project.findProperty("appIdSuffix") as String?) ?: "")
            versionNameSuffix = "-dev"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // The phone's committed TLS and JNA natives, used in place rather than copied.
    sourceSets {
        getByName("main") {
            jniLibs.directories.add("../app/src/main/jniLibs")
        }
    }
    packaging {
        resources {
            excludes += "/DebugProbesKt.bin"
        }
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation(files("../app/libs/KotifyClient.jar"))
    implementation(project(":playback-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("androidx.media3:media3-exoplayer:1.10.1")
    implementation("androidx.media3:media3-session:1.10.1")
    // Kotify's Tidal tracks come as an HLS playlist.
    implementation("androidx.media3:media3-exoplayer-hls:1.10.1")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    // Ambient mode, and the watch face's tap-to-return indicator while playing.
    implementation("androidx.wear:wear:1.4.0")
    implementation("androidx.wear:wear-ongoing:1.1.1")
    // The system keyboard and voice input for search.
    implementation("androidx.wear:wear-input:1.2.0")
    implementation("androidx.palette:palette-ktx:1.0.0")
    // Downloads on the watch, run only on the network the user allows.
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // The now playing tile.
    implementation("androidx.wear.tiles:tiles:1.6.2")
    implementation("androidx.wear.protolayout:protolayout:1.4.2")
    implementation("androidx.wear.protolayout:protolayout-material:1.4.2")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.wear.compose:compose-foundation:1.7.2")
    testImplementation(libs.junit)
}
