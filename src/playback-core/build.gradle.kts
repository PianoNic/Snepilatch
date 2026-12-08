import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The Spfy stream pieces the phone and the watch app both play through: CDN resolve, Widevine
// licensing through Kotify, the PSSH injection and ExoPlayer's clock for Kotify.
plugins {
    alias(libs.plugins.android.library)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

android {
    namespace = "ch.snepilatch.playback.core"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    // Each app ships the jar itself; compiling against it here keeps a second copy out of the APK.
    compileOnly(files("../app/libs/KotifyClient.jar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.media3:media3-exoplayer:1.10.1")
    implementation("androidx.palette:palette-ktx:1.0.0")
    testImplementation(libs.junit)
}
