plugins {
    id("com.android.library")
}

val ndkRelease = "27.1.12297006"

android {
    namespace = "io.github.davidpp.twopassdictation"
    compileSdk = 36
    ndkVersion = ndkRelease

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].jniLibs.srcDir(
        layout.buildDirectory
            .dir("generated/rustJni")
            .get()
            .asFile,
    )
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

extra["nativeDir"] = "../native"
extra["nativeLib"] = "two_pass_dictation_jni"
apply(from = rootProject.file("rust.gradle.kts"))
