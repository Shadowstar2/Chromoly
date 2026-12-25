import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("com.gradleup.shadow")
}

group = "dev.chromoly"
version = property("chromolyVersion").toString()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") {
        name = "papermc"
    }
}

val paperApiVersion: String by project
val junitVersion: String by project

dependencies {
    implementation(kotlin("stdlib"))
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        allWarningsAsErrors.set(false)
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
        )
    }
}

tasks {
    processResources {
        val props = mapOf("version" to project.version.toString())
        inputs.properties(props)
        filteringCharset = "UTF-8"
        filesMatching("paper-plugin.yml") {
            expand(props)
        }
    }

    test {
        useJUnitPlatform()
        jvmArgs(
            "--enable-preview",
            "--enable-native-access=ALL-UNNAMED",
        )
        // Forward optional path to built chromoly_core native library for FFI parity tests.
        System.getProperty("chromoly.native.path")?.let {
            systemProperty("chromoly.native.path", it)
        }
    }

    shadowJar {
        archiveClassifier.set("")
        relocate("kotlin", "dev.chromoly.shaded.kotlin")
    }

    jar {
        archiveClassifier.set("thin")
    }

    build {
        dependsOn(shadowJar)
    }

    register<Exec>("buildRustCore") {
        group = "rust"
        description = "Builds the rust-core cdylib in release mode using Cargo."
        workingDir = file("rust-core")
        commandLine("cargo", "build", "--release")
    }

    register<Exec>("testRustCore") {
        group = "rust"
        description = "Runs rust-core Cargo unit tests."
        workingDir = file("rust-core")
        commandLine("cargo", "test")
    }
}
