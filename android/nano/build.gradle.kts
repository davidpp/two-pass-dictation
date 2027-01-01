plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.davidpp.twopassdictation.nano"
    compileSdk = 36
    ndkVersion = "27.1.12297006"

    defaultConfig {
        minSdk = 33
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// A local AAR cannot be nested inside another AAR. The host packages it.
val sherpa = file("libs/sherpa-onnx-2.0.4.aar")
check(sherpa.isFile) { "Run nano/fetch-sherpa.sh from android/ first. See docs/nano.md." }
dependencies {
    compileOnly(files(sherpa))
    testImplementation(files(sherpa))
    testImplementation("junit:junit:4.13.2")
}
