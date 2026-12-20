plugins { id("com.android.application") }

android {
    namespace = "com.aystx.com"
    compileSdk = 37
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    // Package native libraries unchanged so builds match with or without the NDK.
    packaging.jniLibs.keepDebugSymbols += "**/*.so"
    defaultConfig {
        applicationId = "com.aystx.com"
        minSdk = 33
        targetSdk = 37
        versionCode = 26
        versionName = "0.1.25"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        assets.directories.add("../kernel/runtime")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val signingStore = providers.environmentVariable("SIGNING_KEYSTORE")
        .orElse(providers.environmentVariable("SKYDROID_STORE"))
        .orNull
        ?.takeIf { it.isNotBlank() }
    if (signingStore != null) {
        val signingPassword = providers.environmentVariable("SIGNING_STORE_PASSWORD")
            .orElse(providers.environmentVariable("SKYDROID_PASSWORD")).get()
        val signingAlias = providers.environmentVariable("SIGNING_KEY_ALIAS")
            .orNull?.takeIf { it.isNotBlank() } ?: "skydroid"
        val signingKeyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD")
            .orNull?.takeIf { it.isNotBlank() } ?: signingPassword
        signingConfigs.create("prototype") {
            storeFile = file(signingStore)
            storePassword = signingPassword
            keyAlias = signingAlias
            keyPassword = signingKeyPassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (signingStore != null) {
                signingConfigs.getByName("prototype")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug { applicationIdSuffix = ".debug" }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
