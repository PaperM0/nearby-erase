plugins {
    id("com.android.application")
}

android {
    namespace = "com.papermo.nearbyerase"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.papermo.nearbyerase"
        // BluetoothDevice#createInsecureL2capChannel was added in API 29.
        minSdk = 29
        // 34 keeps the platform's normal (non-edge-to-edge) insets on Android 15
        // while still compiling against the current SDK. The app is sideload-only.
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-experimental"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            // Convenience for personal sideloading only. Replace with your own
            // keystore before sharing builds with anyone else.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        // The UI is intentionally Chinese-only and hard-coded; strings are not
        // extracted for translation. targetSdk 34 is deliberate (see defaultConfig).
        disable += setOf("HardcodedText", "SetTextI18n", "OldTargetApi")
    }
}
