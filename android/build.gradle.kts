plugins {
    id("com.android.library") version "9.5.3" apply false
    id("com.android.application") version "9.5.3" apply false
}

val ktlint =
    configurations.create("ktlint") {
        attributes.attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED))
    }

dependencies {
    ktlint("com.pinterest.ktlint:ktlint-cli:1.8.0")
}

for (task in listOf("ktlintCheck", "ktlintFormat")) {
    tasks.register<JavaExec>(task) {
        group = "verification"
        classpath = ktlint
        mainClass.set("com.pinterest.ktlint.Main")
        if (task == "ktlintFormat") {
            jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
            args("-F")
        }
        args("*.gradle.kts", "*/build.gradle.kts", "*/src/**/*.kt")
    }
}
