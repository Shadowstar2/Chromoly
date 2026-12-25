package dev.chromoly.ffi

import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves the OS-specific `chromoly_core` native library filename and path.
 *
 * Placement conventions:
 * - Windows: `chromoly_core.dll`
 * - Linux:   `libchromoly_core.so`
 * - macOS:   `libchromoly_core.dylib`
 */
object NativeLibraryLoader {
    const val SYSTEM_PROPERTY_PATH: String = "chromoly.native.path"
    const val BASE_NAME: String = "chromoly_core"

    /** Returns the platform-specific shared library filename. */
    fun platformLibraryFileName(osName: String = System.getProperty("os.name") ?: ""): String {
        val lower = osName.lowercase()
        return when {
            lower.contains("win") -> "$BASE_NAME.dll"
            lower.contains("mac") || lower.contains("darwin") -> "lib$BASE_NAME.dylib"
            else -> "lib$BASE_NAME.so"
        }
    }

    /**
     * Locates the native library file using the following search order:
     * 1. `-Dchromoly.native.path=/path/to/lib`
     * 2. `<pluginDataDir>/native/<platform-lib>`
     * 3. `<pluginDataDir>/<platform-lib>`
     * 4. `rust-core/target/release/<platform-lib>` (convenience for local dev/testing)
     */
    fun resolveLibraryPath(pluginDataDir: Path? = null): Path? {
        val fileName = platformLibraryFileName()

        System.getProperty(SYSTEM_PROPERTY_PATH)?.takeIf { it.isNotBlank() }?.let { override ->
            val path = Path.of(override)
            if (Files.isRegularFile(path)) return path
        }

        if (pluginDataDir != null) {
            val nested = pluginDataDir.resolve("native").resolve(fileName)
            if (Files.isRegularFile(nested)) return nested

            val direct = pluginDataDir.resolve(fileName)
            if (Files.isRegularFile(direct)) return direct
        }

        val devRelease = Path.of("rust-core", "target", "release", fileName)
        if (Files.isRegularFile(devRelease)) return devRelease

        return null
    }
}
