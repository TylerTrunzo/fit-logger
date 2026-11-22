plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

android {
    namespace = "com.fitlogger.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fitlogger.app"
        minSdk = 31
        targetSdk = 36
        // Release tags look like v0.1.1. versionCode is derived from the version itself
        // (major*10000 + minor*100 + patch) so local and CI builds of the same version agree
        // and every newer version installs over an older one.
        val tagVersion = System.getenv("APP_VERSION")?.takeIf { it.isNotBlank() }
            ?: System.getenv("GITHUB_REF_NAME")?.takeIf { System.getenv("GITHUB_REF_TYPE") == "tag" && it.matches(Regex("v\\d+\\.\\d+\\.\\d+")) }
                ?.removePrefix("v")
        versionName = tagVersion ?: "0.0.0-dev"
        versionCode = tagVersion?.split(".")?.map { it.toInt() }
            ?.let { (major, minor, patch) -> major * 10000 + minor * 100 + patch } ?: 1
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

// Exported schemas are committed: every update must migrate, never destroy (see global constraints).
room {
    schemaDirectory("$projectDir/schemas")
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
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.play.services.location)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testImplementation(libs.poi.ooxml)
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
