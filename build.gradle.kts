import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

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
val velocityApiVersion: String by project
val junitVersion: String by project

// Normalized <os>-<arch> identifier matching dev.chromoly.core.ffi.NativeLibraryLoader
fun detectHostOs(): String {
    val osName = System.getProperty("os.name").lowercase()
    return when {
        osName.contains("mac") || osName.contains("darwin") -> "macos"
        osName.contains("win") -> "windows"
        osName.contains("linux") -> "linux"
        else -> osName.replace(Regex("[^a-z0-9]+"), "-")
    }
}

fun detectHostArch(): String {
    val arch = System.getProperty("os.arch").lowercase()
    return when (arch) {
        "amd64", "x86_64", "x64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> arch.replace(Regex("[^a-z0-9]+"), "-")
    }
}

fun nativeLibraryFileName(os: String): String = when (os) {
    "windows" -> "chromoly_core.dll"
    "macos" -> "libchromoly_core.dylib"
    else -> "libchromoly_core.so"
}

fun resolveCargoExecutable(): String {
    val exeName = if (detectHostOs() == "windows") "cargo.exe" else "cargo"
    val cargoHome = System.getenv("CARGO_HOME")?.takeIf { it.isNotBlank() }
    val candidates = listOfNotNull(
        cargoHome?.let { File(it, "bin/$exeName") },
        File(System.getProperty("user.home"), ".cargo/bin/$exeName"),
    )
    candidates.firstOrNull { it.isFile }?.let { return it.absolutePath }
    return "cargo"
}

val hostOs = detectHostOs()
val hostArch = detectHostArch()
val hostPlatform = "$hostOs-$hostArch"
val hostLibName = nativeLibraryFileName(hostOs)
val skipRustBuild = (findProperty("skipRustBuild")?.toString() ?: "false").toBoolean()
val extraNativesDir = findProperty("nativesDir")?.toString()?.takeIf { it.isNotBlank() }?.let { file(it) }
val generatedNativesDir = layout.buildDirectory.dir("generated-natives")

dependencies {
    implementation(kotlin("stdlib"))
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    compileOnly("com.velocitypowered:velocity-api:$velocityApiVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation("com.velocitypowered:velocity-api:$velocityApiVersion")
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
    val buildRustCore = register<Exec>("buildRustCore") {
        group = "rust"
        description = "Builds the rust-core cdylib in release mode using Cargo."
        enabled = !skipRustBuild
        workingDir = file("rust-core")
        commandLine(resolveCargoExecutable(), "build", "--release")
        inputs.dir("rust-core/src")
        inputs.file("rust-core/Cargo.toml")
        if (file("rust-core/Cargo.lock").exists()) {
            inputs.file("rust-core/Cargo.lock")
        }
        outputs.file("rust-core/target/release/$hostLibName")
    }

    register<Exec>("testRustCore") {
        group = "rust"
        description = "Runs rust-core Cargo unit tests."
        workingDir = file("rust-core")
        commandLine(resolveCargoExecutable(), "test")
    }

    val stageHostNative = register<Copy>("stageHostNative") {
        group = "rust"
        description = "Stages the built host rust-core cdylib into natives/$hostPlatform/."
        enabled = !skipRustBuild
        dependsOn(buildRustCore)
        from(layout.projectDirectory.file("rust-core/target/release/$hostLibName"))
        into(generatedNativesDir.map { it.dir("natives/$hostPlatform") })
    }

    val stageExtraNatives = register<Copy>("stageExtraNatives") {
        group = "rust"
        description = "Stages prebuilt multi-arch native binaries from -PnativesDir into natives/**."
        enabled = extraNativesDir != null
        if (extraNativesDir != null) {
            from(extraNativesDir)
            into(generatedNativesDir.map { it.dir("natives") })
        }
    }

    processResources {
        dependsOn(stageHostNative, stageExtraNatives)
        from(generatedNativesDir) {
            include("natives/**")
        }
        val props = mapOf("version" to project.version.toString())
        inputs.properties(props)
        filteringCharset = "UTF-8"
        filesMatching(listOf("paper-plugin.yml", "velocity-plugin.json")) {
            expand(props)
        }
    }

    test {
        useJUnitPlatform()
        jvmArgs(
            "--enable-preview",
            "--enable-native-access=ALL-UNNAMED",
        )
        // Optional override for testing an externally built native library.
        System.getProperty("chromoly.native.path")?.let {
            systemProperty("chromoly.native.path", it)
        }
    }

    shadowJar {
        archiveClassifier.set("")
        relocate("kotlin", "dev.chromoly.shaded.kotlin")
        manifest {
            attributes("Enable-Native-Access" to "ALL-UNNAMED")
        }
    }

    jar {
        archiveClassifier.set("thin")
        manifest {
            attributes("Enable-Native-Access" to "ALL-UNNAMED")
        }
    }

    build {
        dependsOn(shadowJar)
    }
}
