plugins {
    id("com.android.library")
}

val ndkRelease = "27.1.12297006"
val jniDir = layout.buildDirectory.dir("generated/rustJni")
val cargoTarget =
    layout.buildDirectory
        .dir("cargo")
        .get()
        .asFile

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

    sourceSets["main"].jniLibs.srcDir(jniDir.get().asFile)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}

val ndk = androidComponents.sdkComponents.sdkDirectory.map { it.dir("ndk/$ndkRelease") }
val androidRust =
    tasks.register<Exec>("androidRust") {
        val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
        val linker = ndk.get().file("toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android31-clang")
        workingDir("../native")
        environment("CARGO_TARGET_DIR", cargoTarget)
        environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", linker.asFile)
        val cargoHome = providers.environmentVariable("CARGO_HOME").getOrElse(System.getProperty("user.home") + "/.cargo")
        val flags =
            listOf(
                "-Clink-arg=-Wl,-z,max-page-size=16384",
                "--remap-path-prefix=$cargoHome=cargo",
                "--remap-path-prefix=${rootDir.parentFile}=two-pass-dictation",
            )
        environment("CARGO_ENCODED_RUSTFLAGS", flags.joinToString("\u001f"))
        commandLine("cargo", "build", "--locked", "--release", "--target", "aarch64-linux-android")
    }
val packageRust =
    tasks.register<Sync>("packageRust") {
        dependsOn(androidRust)
        from(cargoTarget.resolve("aarch64-linux-android/release/libtwo_pass_dictation_jni.so"))
        into(jniDir.map { it.dir("arm64-v8a") })
    }
tasks.named("preBuild") {
    dependsOn(packageRust)
}

val hostRust =
    tasks.register<Exec>("hostRust") {
        workingDir("../native")
        environment("CARGO_TARGET_DIR", cargoTarget)
        commandLine("cargo", "build", "--locked")
    }

tasks.withType<Test>().configureEach {
    // NativeTest and Robolectric use different classloaders. A JVM cannot load
    // the same JNI library into both; exercise the real library in each.
    forkEvery = 1
    dependsOn(hostRust)
    inputs.files(cargoTarget.resolve("debug").resolve(System.mapLibraryName("two_pass_dictation_jni")))
    systemProperty("java.library.path", cargoTarget.resolve("debug"))
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
}
