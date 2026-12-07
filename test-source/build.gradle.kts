plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.tvlink.testsource"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "dev.tvlink.testsource"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0-probe008"
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.srcDir(rootProject.file("shared-protocol/src/timing/kotlin"))
    }
}

dependencies {
    implementation(project(":shared-protocol"))
    testImplementation("junit:junit:4.13.2")
}
