plugins {
    id("com.android.application")
}

android {
    namespace = "com.papermo.nearbyerase.mocktarget"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.papermo.nearbyerase.mocktarget"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-mock"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDirs(
        "src/main/java",
        "../app/src/main/java/com/papermo/nearbyerase/protocol"
    )

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        disable += setOf("HardcodedText", "SetTextI18n", "OldTargetApi")
    }
}

// The mock target UI and log text are Chinese; do not depend on the JVM's
// platform default charset when compiling on Windows.
tasks.withType<org.gradle.api.tasks.compile.JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
