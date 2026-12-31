plugins {
    id("com.android.application") version "9.5.3"
}

android {
    namespace = "io.github.davidpp.twopassdictation.consumer"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
        targetSdk = 36
        ndk.abiFilters.add("arm64-v8a")
    }

    // Exercise the AAR's JNI keep rules, even in this debug-signed smoke app.
    buildTypes {
        debug {
            isDebuggable = false
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}

dependencies {
    implementation(files("libs/two-pass-dictation-release.aar"))
}
