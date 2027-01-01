plugins {
    id("com.android.application") version "9.2.1"
    id("org.jetbrains.kotlin.android") version "2.4.0"
}
android {
    namespace = "dev.lantahur.lab"
    compileSdk = 36
    defaultConfig {
        // Separate package so V1 retains its model and history.
        applicationId = "dev.lantahur.cloud.pilot"
        minSdk = 31
        targetSdk = 36
        versionCode = 12
        versionName = "Release"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.crypto.tink:tink-android:1.18.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
}
android.compileOptions.isCoreLibraryDesugaringEnabled = true
android.defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
android.packaging.resources.excludes += setOf("libsignal_jni*.dylib", "signal_jni*.dll")
android.packaging.jniLibs.excludes += "**/libsignal_jni_testing.so"
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("com.google.errorprone:error_prone_annotations:2.48.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.signal:libsignal-client:0.86.5")
    implementation("org.signal:libsignal-android:0.86.5")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
android.buildTypes.getByName("release").isDebuggable = false

android.testOptions.unitTests.isIncludeAndroidResources = true
dependencies {
    testImplementation("com.google.guava:guava:33.5.0-android")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url","https://repo.maven.apache.org/maven2")
    maxHeapSize="1300m"
}
android.packaging.jniLibs.useLegacyPackaging = true
