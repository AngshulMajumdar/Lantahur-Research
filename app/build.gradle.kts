plugins {
    id("com.android.application") version "9.2.1"
    id("org.jetbrains.kotlin.android") version "2.4.0"
}
android {
    namespace = "dev.lantahur.lab"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.lantahur.messenger"
        minSdk = 31
        targetSdk = 36
        versionCode = 6
        versionName = "0.5.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.crypto.tink:tink-android:1.18.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
}
android.compileOptions.isCoreLibraryDesugaringEnabled = true
android.defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
android.packaging.resources.excludes += setOf("libsignal_jni*.dylib", "signal_jni*.dll")
android.packaging.jniLibs.excludes += "**/libsignal_jni_testing.so"
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("org.signal:libsignal-client:0.86.5")
    implementation("org.signal:libsignal-android:0.86.5")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
android.buildTypes.getByName("release").isDebuggable = false
