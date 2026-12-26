package dev.chromoly.core.ffi

import dev.chromoly.core.protocol.ProtocolConstants
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EmbeddedNativeExtractionTest {
    @Test
    fun `platform classifier and resource path normalize OS and arch accurately`() {
        assertEquals(
            "natives/windows-x86_64/chromoly_core.dll",
            NativeLibraryLoader.embeddedResourcePath(osName = "Windows 11", osArch = "amd64"),
        )
        assertEquals(
            "natives/linux-x86_64/libchromoly_core.so",
            NativeLibraryLoader.embeddedResourcePath(osName = "Linux", osArch = "x86_64"),
        )
        assertEquals(
            "natives/linux-aarch64/libchromoly_core.so",
            NativeLibraryLoader.embeddedResourcePath(osName = "Linux", osArch = "arm64"),
        )
        assertEquals(
            "natives/macos-aarch64/libchromoly_core.dylib",
            NativeLibraryLoader.embeddedResourcePath(osName = "Mac OS X", osArch = "aarch64"),
        )
        assertEquals(
            "natives/macos-x86_64/libchromoly_core.dylib",
            NativeLibraryLoader.embeddedResourcePath(osName = "Darwin", osArch = "amd64"),
        )
    }

    @Test
    fun `missing embedded binary for unsupported platform returns null cleanly`(@TempDir tempDir: Path) {
        val resolved = NativeLibraryLoader.resolveAndExtract(
            pluginDataDir = tempDir,
            version = "1.0.0",
            classLoader = javaClass.classLoader,
            osName = "FreeBSD",
            osArch = "riscv64",
        )
        assertEquals(null, resolved)
        assertEquals(
            "freebsd-riscv64",
            NativeLibraryLoader.platformClassifier(osName = "FreeBSD", osArch = "riscv64"),
        )
    }

    @Test
    fun `extractVerified writes SHA-256 named binary, reuses valid copy, repairs corruption, and prunes stale files`(
        @TempDir tempDir: Path,
    ) {
        val payload = "chromoly-native-test-payload-v1".toByteArray()
        val expectedSha = NativeLibraryLoader.sha256Hex(payload)
        val expectedShort = expectedSha.take(16)
        val targetDir = tempDir.resolve("natives/windows-x86_64")
        Files.createDirectories(targetDir)

        // Seed an older version that should be pruned on extraction.
        val staleFile = targetDir.resolve("chromoly_core-0.9.0-deadbeefdeadbeef.dll")
        Files.write(staleFile, "stale-bytes".toByteArray())

        val first = NativeLibraryLoader.extractVerified(
            bytes = payload,
            targetDir = targetDir,
            libraryFileName = "chromoly_core.dll",
            version = "1.0.0",
            resourcePath = "natives/windows-x86_64/chromoly_core.dll",
            ephemeral = false,
        )
        assertEquals(NativeLibraryLoader.Source.EMBEDDED, first.source)
        assertEquals(expectedSha, first.sha256)
        assertEquals("chromoly_core-1.0.0-$expectedShort.dll", first.path.fileName.toString())
        assertTrue(Files.isRegularFile(first.path))
        assertEquals(expectedSha, NativeLibraryLoader.fileSha256Hex(first.path))
        assertFalse(Files.exists(staleFile), "stale previous version should be pruned")

        // Second call with identical bytes reuses the same file without overwriting.
        val mtimeBefore = Files.getLastModifiedTime(first.path)
        val second = NativeLibraryLoader.extractVerified(
            bytes = payload,
            targetDir = targetDir,
            libraryFileName = "chromoly_core.dll",
            version = "1.0.0",
            resourcePath = "natives/windows-x86_64/chromoly_core.dll",
            ephemeral = false,
        )
        assertEquals(first.path, second.path)
        assertEquals(mtimeBefore, Files.getLastModifiedTime(second.path))

        // Corrupt the extracted file and verify overwrite safety restores the exact SHA-256.
        Files.write(first.path, "corrupted".toByteArray())
        val repaired = NativeLibraryLoader.extractVerified(
            bytes = payload,
            targetDir = targetDir,
            libraryFileName = "chromoly_core.dll",
            version = "1.0.0",
            resourcePath = "natives/windows-x86_64/chromoly_core.dll",
            ephemeral = false,
        )
        assertEquals(first.path, repaired.path)
        assertEquals(expectedSha, NativeLibraryLoader.fileSha256Hex(repaired.path))
    }

    @Test
    fun `embedded native resource is extracted and loaded via SymbolLookup`() {
        val resourcePath = NativeLibraryLoader.embeddedResourcePath()
        val embeddedStream = javaClass.classLoader.getResourceAsStream(resourcePath)
        assertNotNull(
            embeddedStream,
            "Expected embedded native binary on classpath at '$resourcePath'. Run `gradle test` without -PskipRustBuild.",
        )
        val expectedSha = embeddedStream.use { NativeLibraryLoader.sha256Hex(it.readBytes()) }

        val resolved = NativeLibraryLoader.resolveAndExtract(
            pluginDataDir = null,
            version = "1.0.0",
            classLoader = javaClass.classLoader,
        )
        assertNotNull(resolved)
        assertEquals(NativeLibraryLoader.Source.EMBEDDED, resolved.source)
        assertEquals(resourcePath, resolved.resourcePath)
        assertEquals(expectedSha, resolved.sha256)
        assertTrue(resolved.ephemeral)
        assertTrue(resolved.path.fileName.toString().contains(expectedSha.take(16)))
        assertEquals(expectedSha, NativeLibraryLoader.fileSha256Hex(resolved.path))

        // Safe to call repeatedly: ChromolyNative caches the process-lifetime SymbolLookup handle
        // so Rayon's global thread pool never loses its mapped DLL on Windows/POSIX.
        ChromolyNative.load(resolved.path).use { native ->
            assertEquals(ProtocolConstants.PROTOCOL_VERSION.toInt(), native.abiVersion())
            native.verifyStructSizes()
        }
    }

    @Test
    fun `ephemeral extraction cleans up unmapped file after close`(@TempDir tempDir: Path) {
        val payload = "chromoly-ephemeral-cleanup-test".toByteArray()
        val resolved = NativeLibraryLoader.extractVerified(
            bytes = payload,
            targetDir = tempDir,
            libraryFileName = "chromoly_core.dll",
            version = "1.0.0",
            resourcePath = "natives/windows-x86_64/chromoly_core.dll",
            ephemeral = true,
        )
        assertEquals(NativeLibraryLoader.Source.EMBEDDED, resolved.source)
        assertTrue(resolved.ephemeral)
        assertTrue(Files.isRegularFile(resolved.path))

        NativeLibraryLoader.cleanup(resolved)
        assertFalse(Files.exists(resolved.path))
    }
}
