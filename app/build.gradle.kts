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
        versionCode = 2
        versionName = "0.1.1-experimental"
    }

    buildFeatures {
        // BuildConfig.MOCK_BUILD gates the mock-test-only PSM override; the
        // production and debug variants keep the fixed Apple PSM 0x82.
        buildConfig = true
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            buildConfigField("boolean", "MOCK_BUILD", "false")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            buildConfigField("boolean", "MOCK_BUILD", "false")
            // Convenience for personal sideloading only. Replace with your own
            // keystore before sharing builds with anyone else.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("mock") {
            // Test-only build: separate application id, editable target PSM for
            // the Android mock-target app, same safety gates as production.
            initWith(getByName("debug"))
            isDebuggable = true
            isMinifyEnabled = false
            applicationIdSuffix = ".mock"
            versionNameSuffix = "-mock"
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "MOCK_BUILD", "true")
            resValue("string", "app_name", "附近恢复抹除 Mock")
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
