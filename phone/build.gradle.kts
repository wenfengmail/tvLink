plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.tvlink.phone"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "dev.tvlink.phone"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.2.3-probe003"
    }
    buildFeatures { compose = true; aidl = true; buildConfig = true }
    ndkVersion = "27.3.13750724"
    externalNativeBuild {
        cmake {
            path = rootProject.file("shared-protocol/src/android/c/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildTypes {
        getByName("debug") {
            ndk { abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a")) }
            externalNativeBuild.cmake.arguments.add("-DTVLINK_TCP_OBSERVER=ON")
        }
        getByName("release") {
            externalNativeBuild.cmake.arguments.add("-DTVLINK_TCP_OBSERVER=OFF")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.srcDir(rootProject.file("shared-protocol/src/android/kotlin"))
        kotlin.srcDir(rootProject.file("shared-protocol/src/timing/kotlin"))
    }
    sourceSets.named("debug") {
        kotlin.srcDir(rootProject.file("shared-protocol/src/androidDebug/kotlin"))
    }
}

dependencies {
    implementation(project(":shared-protocol"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
