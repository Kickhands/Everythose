plugins {
    id("com.android.application")
}

android {
    namespace = "com.everythose.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.everythose.app"
        minSdk = 30 // Android 11: "All files access" exists from here on
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Signed with the debug key for now so the release build can be installed for testing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

// No dependencies on purpose: plain Android framework only, to keep the app small.
