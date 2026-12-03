plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ahmed.mdbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ahmed.mdbridge"
        // Ahmed's device is Android 16 (API 36); the module targets it
        // directly instead of pretending to support the whole ecosystem.
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Xposed API is provided by the framework at runtime; never bundle it.
    compileOnly("de.robv.android.xposed:api:82")
}
