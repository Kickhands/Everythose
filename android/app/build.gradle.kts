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
        versionCode = 7
        versionName = "0.5.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Anyone can build and install this. Published releases are signed again with the
            // release key by android/release.ps1.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

// No dependencies on purpose: plain Android framework only, to keep the app small.
