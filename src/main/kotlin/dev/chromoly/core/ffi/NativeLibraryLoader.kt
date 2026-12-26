package dev.chromoly.core.ffi

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Locale

/**
 * Resolves and extracts the embedded platform-specific `chromoly_core` cdylib from
 * `natives/<os>-<arch>/<library>` inside the plugin Shadow JAR.
 *
 * Supported embedded resource naming:
 * - Windows x86_64: `natives/windows-x86_64/chromoly_core.dll`
 * - Linux x86_64:   `natives/linux-x86_64/libchromoly_core.so`
 * - Linux aarch64:  `natives/linux-aarch64/libchromoly_core.so`
 * - macOS aarch64:  `natives/macos-aarch64/libchromoly_core.dylib`
 * - macOS x86_64:   `natives/macos-x86_64/libchromoly_core.dylib`
 */
object NativeLibraryLoader {
    const val SYSTEM_PROPERTY_PATH: String = "chromoly.native.path"
    const val BASE_NAME: String = "chromoly_core"
    const val RESOURCE_ROOT: String = "natives"

    enum class Source {
        /** Explicit `-Dchromoly.native.path` override. */
        OVERRIDE,

        /** Extracted from `natives/<os>-<arch>/<library>` embedded inside the JAR. */
        EMBEDDED,

        /** Found in plugin data directory or local `rust-core/target/release/` dev output. */
        FILESYSTEM_FALLBACK,
    }

    data class ResolvedNative(
        val path: Path,
        val source: Source,
        val sha256: String? = null,
        val resourcePath: String? = null,
        val ephemeral: Boolean = false,
    ) {
        val shortSha256: String?
            get() = sha256?.take(16)
    }

    /** Normalizes the OS name to match Gradle staging folders (`windows`, `linux`, `macos`). */
    fun normalizeOs(osName: String = System.getProperty("os.name") ?: ""): String {
        val lower = osName.lowercase(Locale.ROOT)
        return when {
            lower.contains("mac") || lower.contains("darwin") -> "macos"
            lower.contains("win") -> "windows"
            lower.contains("linux") -> "linux"
            else -> lower.replace(Regex("[^a-z0-9]+"), "-").trim('-')
        }
    }

    /** Normalizes the CPU architecture to match Gradle staging folders (`x86_64`, `aarch64`). */
    fun normalizeArch(osArch: String = System.getProperty("os.arch") ?: ""): String {
        val lower = osArch.lowercase(Locale.ROOT)
        return when (lower) {
            "amd64", "x86_64", "x64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> lower.replace(Regex("[^a-z0-9]+"), "-").trim('-')
        }
    }

    /** Returns the normalized `<os>-<arch>` folder identifier. */
    fun platformClassifier(
        osName: String = System.getProperty("os.name") ?: "",
        osArch: String = System.getProperty("os.arch") ?: "",
    ): String = "${normalizeOs(osName)}-${normalizeArch(osArch)}"

    /** Returns the platform-specific shared library filename. */
    fun platformLibraryFileName(osName: String = System.getProperty("os.name") ?: ""): String =
        when (normalizeOs(osName)) {
            "windows" -> "$BASE_NAME.dll"
            "macos" -> "lib$BASE_NAME.dylib"
            else -> "lib$BASE_NAME.so"
        }

    /** Returns the embedded JAR resource path (`natives/<os>-<arch>/<library>`). */
    fun embeddedResourcePath(
        osName: String = System.getProperty("os.name") ?: "",
        osArch: String = System.getProperty("os.arch") ?: "",
    ): String = "$RESOURCE_ROOT/${platformClassifier(osName, osArch)}/${platformLibraryFileName(osName)}"

    /**
     * Resolves and (when bundled) safely extracts the native library with SHA-256 verification.
     *
     * Search order:
     * 1. `-Dchromoly.native.path=/path/to/lib`
     * 2. Embedded JAR resource `natives/<os>-<arch>/<lib>`
     * 3. Filesystem fallbacks (`<pluginDataDir>/native/<lib>`, `<pluginDataDir>/<lib>`,
     *    `rust-core/target/release/<lib>`)
     */
    fun resolveAndExtract(
        pluginDataDir: Path? = null,
        version: String = "1.0.0",
        classLoader: ClassLoader = NativeLibraryLoader::class.java.classLoader,
        osName: String = System.getProperty("os.name") ?: "",
        osArch: String = System.getProperty("os.arch") ?: "",
    ): ResolvedNative? {
        // 1. Explicit override property.
        System.getProperty(SYSTEM_PROPERTY_PATH)?.takeIf { it.isNotBlank() }?.let { override ->
            val path = Path.of(override)
            if (Files.isRegularFile(path)) {
                return ResolvedNative(path = path, source = Source.OVERRIDE)
            }
        }

        // 2. Embedded single-JAR native binary.
        val resourcePath = embeddedResourcePath(osName, osArch)
        val resourceStream = classLoader.getResourceAsStream(resourcePath)
        if (resourceStream != null) {
            val bytes = resourceStream.use { it.readBytes() }
            val platform = platformClassifier(osName, osArch)
            val fileName = platformLibraryFileName(osName)
            val targetDir = if (pluginDataDir != null) {
                pluginDataDir.resolve(RESOURCE_ROOT).resolve(platform)
            } else {
                Path.of(System.getProperty("java.io.tmpdir"), "chromoly-$RESOURCE_ROOT-$platform")
            }
            val extracted = extractVerified(
                bytes = bytes,
                targetDir = targetDir,
                libraryFileName = fileName,
                version = version,
                resourcePath = resourcePath,
                ephemeral = pluginDataDir == null,
            )
            return extracted
        }

        // 3. Local development / manual placement fallbacks.
        val fileName = platformLibraryFileName(osName)
        if (pluginDataDir != null) {
            val nested = pluginDataDir.resolve("native").resolve(fileName)
            if (Files.isRegularFile(nested)) {
                return ResolvedNative(path = nested, source = Source.FILESYSTEM_FALLBACK)
            }
            val direct = pluginDataDir.resolve(fileName)
            if (Files.isRegularFile(direct)) {
                return ResolvedNative(path = direct, source = Source.FILESYSTEM_FALLBACK)
            }
        }

        if (platformClassifier(osName, osArch) == platformClassifier()) {
            val devRelease = Path.of("rust-core", "target", "release", fileName)
            if (Files.isRegularFile(devRelease)) {
                return ResolvedNative(path = devRelease, source = Source.FILESYSTEM_FALLBACK)
            }
        }

        return null
    }

    /** Backwards-compatible helper returning only the resolved library [Path]. */
    fun resolveLibraryPath(pluginDataDir: Path? = null): Path? =
        resolveAndExtract(pluginDataDir = pluginDataDir)?.path

    /**
     * Atomically extracts [bytes] into [targetDir] using a versioned + SHA-256 filename.
     * Reuses an existing identical binary to stay safe against Windows file locking.
     */
    internal fun extractVerified(
        bytes: ByteArray,
        targetDir: Path,
        libraryFileName: String,
        version: String,
        resourcePath: String,
        ephemeral: Boolean,
    ): ResolvedNative {
        Files.createDirectories(targetDir)

        val sha256 = sha256Hex(bytes)
        val shortHash = sha256.take(16)
        val dotIndex = libraryFileName.lastIndexOf('.')
        val stem = if (dotIndex > 0) libraryFileName.substring(0, dotIndex) else libraryFileName
        val ext = if (dotIndex > 0) libraryFileName.substring(dotIndex) else ""
        val safeVersion = version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetFileName = "$stem-$safeVersion-$shortHash$ext"
        val targetFile = targetDir.resolve(targetFileName)

        // Fast path: reuse if already extracted and SHA-256 matches exactly.
        if (Files.isRegularFile(targetFile) && runCatching { fileSha256Hex(targetFile) == sha256 }.getOrDefault(false)) {
            pruneOldVersions(targetDir, stem, ext, keepFileName = targetFileName)
            return ResolvedNative(
                path = targetFile,
                source = Source.EMBEDDED,
                sha256 = sha256,
                resourcePath = resourcePath,
                ephemeral = ephemeral,
            )
        }

        val tempFile = Files.createTempFile(targetDir, "$stem-", ".tmp")
        try {
            Files.write(tempFile, bytes)
            val writtenHash = fileSha256Hex(tempFile)
            check(writtenHash == sha256) {
                "SHA-256 mismatch while extracting $resourcePath: expected=$sha256, actual=$writtenHash"
            }
            applyPosixPermissions(tempFile)

            try {
                Files.move(
                    tempFile,
                    targetFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING)
            } catch (moveEx: IOException) {
                // Another process/classloader may have moved the identical verified file concurrently.
                if (Files.isRegularFile(targetFile) &&
                    runCatching { fileSha256Hex(targetFile) == sha256 }.getOrDefault(false)
                ) {
                    runCatching { Files.deleteIfExists(tempFile) }
                } else {
                    throw moveEx
                }
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tempFile) }
            throw t
        }

        pruneOldVersions(targetDir, stem, ext, keepFileName = targetFileName)
        return ResolvedNative(
            path = targetFile,
            source = Source.EMBEDDED,
            sha256 = sha256,
            resourcePath = resourcePath,
            ephemeral = ephemeral,
        )
    }

    /** Best-effort cleanup of stale extracted versions of the same library (ignores locked files). */
    private fun pruneOldVersions(targetDir: Path, stem: String, ext: String, keepFileName: String) {
        val prefix = "$stem-"
        runCatching {
            Files.list(targetDir).use { entries ->
                entries.forEach { candidate ->
                    val name = candidate.fileName.toString()
                    if (name != keepFileName &&
                        name.startsWith(prefix) &&
                        (ext.isEmpty() || name.endsWith(ext)) &&
                        Files.isRegularFile(candidate)
                    ) {
                        runCatching { Files.deleteIfExists(candidate) }
                    }
                }
            }
        }
    }

    /** Best-effort cleanup for ephemeral extracted libraries after native handles have closed. */
    fun cleanup(resolved: ResolvedNative?) {
        if (resolved == null || !resolved.ephemeral) return
        runCatching { Files.deleteIfExists(resolved.path) }
    }

    private fun applyPosixPermissions(path: Path) {
        runCatching {
            val perms = setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_EXECUTE,
            )
            Files.setPosixFilePermissions(path, perms)
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    internal fun fileSha256Hex(path: Path): String = sha256Hex(Files.readAllBytes(path))
}
