plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.hfrdy60.injectorpro"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hfrdy60.injectorpro"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".editor"
            versionNameSuffix = "-editor"
            manifestPlaceholders["appLabel"] = "INJECTOR PRO EDITOR"
        }
        getByName("release") {
            manifestPlaceholders["appLabel"] = "INJECTOR PRO"
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.03.00"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
