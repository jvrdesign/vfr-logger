// Android app: USB transport, foreground service, GPS, Compose UI.
// AGP 9 compiles Kotlin itself (built-in Kotlin); only the Compose compiler
// plugin is added.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Releases: VFR_VERSION=1.2.3 (set from the git tag) gives versionName 1.2.3 and
// versionCode 10203, which must grow with every release. Other builds are "dev".
val release = providers.environmentVariable("VFR_VERSION").orNull?.takeIf { it.isNotEmpty() }
val releaseCode = release?.let { v ->
    val parts = v.split(".").map { it.toIntOrNull() ?: -1 }
    require(parts.size == 3 && parts.all { it in 0..99 }) { "VFR_VERSION must be like 1.2.3, each part 0-99: $v" }
    parts[0] * 10000 + parts[1] * 100 + parts[2]
}

android {
    namespace = "vfr.logger"
    // Compose 1.13 needs API 37.1+; 37.2 is the current minor release.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "vfr.logger"
        minSdk = 34
        targetSdk = 37
        versionCode = releaseCode ?: 1
        versionName = release ?: "dev"
        // Diagnostic run logs: off for users, on when built in a development checkout (private/ exists).
        // Only the default; the app has a switch. Build releases from a clean clone.
        buildConfigField("boolean", "RUN_LOG_DEFAULT", rootProject.file("../private").isDirectory.toString())
    }

    buildTypes {
        release {
            // Unsigned here: the release workflow signs it in a job of its own,
            // so no build tool or library ever sees the key.
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.usb.serial)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)
}
