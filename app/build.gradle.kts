plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.fitlogger.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fitlogger.app"
        minSdk = 31
        targetSdk = 36
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = System.getenv("GITHUB_REF_NAME")
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("v")) it.removePrefix("v") else it }
            ?: "0.0.0-dev"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("release/fitlogger-release.jks")
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            keyAlias = "fitlogger"
            keyPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all { it.useJUnitPlatform() }
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":obd-core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testRuntimeOnly(libs.junit5.platform.launcher)
}

// Never fall back to debug signing: a release build without the keystore password must fail.
// Checked only when a release task is actually requested, so debug builds and tests are unaffected.
gradle.taskGraph.whenReady {
    val releaseRequested = allTasks.any { it.project == project && it.name.contains("Release") }
    if (releaseRequested && System.getenv("RELEASE_KEYSTORE_PASSWORD").isNullOrEmpty()) {
        throw GradleException(
            "RELEASE_KEYSTORE_PASSWORD is not set. Release builds must be signed with " +
                "release/fitlogger-release.jks; refusing to build an unsigned or debug-signed release."
        )
    }
}
