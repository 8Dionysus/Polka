import java.util.Properties

buildscript { dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0") } }
plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0"
}

// Signing credentials stay outside the repository.
val signingProperties = providers.environmentVariable("POLKA_SIGNING_PROPERTIES").orNull?.let { file(it) }
val key = Properties().apply { signingProperties?.reader()?.use(::load) }

android {
    namespace = "work.maister.polka"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "work.maister.polka"
        minSdk = 34
        targetSdk = 36
        versionCode = 12
        versionName = "2.10"
        ndk { abiFilters += providers.gradleProperty("abi").getOrElse("arm64-v8a") }
    }
    signingConfigs.create("own") {
        storeFile = signingProperties?.parentFile?.resolve("polka.p12")
        storePassword = key.getProperty("password")
        keyAlias = "polka"
        keyPassword = key.getProperty("password")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (signingProperties != null) signingConfig = signingConfigs["own"]
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    lint { checkReleaseBuilds = false }
}
kotlin { compilerOptions { optIn.addAll(
    "androidx.compose.animation.ExperimentalSharedTransitionApi", "androidx.compose.foundation.ExperimentalFoundationApi",
    "androidx.compose.material3.ExperimentalMaterial3Api", "kotlinx.serialization.ExperimentalSerializationApi",
    "androidx.media3.common.util.UnstableApi", "kotlinx.coroutines.ExperimentalCoroutinesApi") } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.okhttp3:okhttp-coroutines:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:1.13.0")
    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")
    implementation("me.saket.telephoto:zoomable-image-coil3:0.19.0")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.2")
    implementation("androidx.media3:media3-ui-compose:1.11.2")
    implementation("androidx.camera:camera-compose:1.7.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("io.github.zxing-cpp:android:3.2.3")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.47.0")
}
