plugins {
    id("com.android.application") version "9.2.1"
    id("org.jetbrains.kotlin.android") version "2.4.0"
}
android {
    namespace = "dev.lantahur.lab"
    compileSdk = 36
    defaultConfig {
        // Keep this pilot identity stable so Android retains existing models and encrypted chats.
        applicationId = "dev.lantahur.janus.multi"
        minSdk = 31
        targetSdk = 36
        versionCode = 19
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

android.testOptions.unitTests.isIncludeAndroidResources = true
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url","https://repo.maven.apache.org/maven2")
    maxHeapSize="1300m"
}
android.packaging.jniLibs.useLegacyPackaging = true
