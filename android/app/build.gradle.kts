plugins {
    id("com.android.application")
}

val withNano = providers.gradleProperty("withNano").orNull == "true"

android {
    namespace = "io.github.davidpp.twopassdictation.app"
    compileSdk = 36
    ndkVersion = "27.1.12297006"

    defaultConfig {
        minSdk = 33
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        ndk.abiFilters.add("arm64-v8a")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].kotlin.srcDir(if (withNano) "src/nano/kotlin" else "src/plain/kotlin")
}

dependencies {
    implementation(project(":two-pass-dictation"))
    testImplementation("junit:junit:4.13.2")
    if (withNano) {
        implementation(project(":nano"))
        runtimeOnly(files(rootProject.file("nano/libs/sherpa-onnx-2.0.4.aar")))
    }
}
