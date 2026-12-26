package dev.chromoly.core.ffi

import java.lang.management.ManagementFactory

/**
 * Checks whether FFM native access (`--enable-native-access=ALL-UNNAMED`) is active
 * for the current module/unnamed classpath.
 *
 * Uses `Module.isNativeAccessEnabled()` on Java 22+ and falls back to inspecting
 * JVM startup arguments on Java 21 (where FFM is a preview API).
 */
object NativeAccessCheck {
    const val REQUIRED_FLAG: String = "--enable-native-access=ALL-UNNAMED"

    fun isEnabled(
        targetClass: Class<*> = NativeAccessCheck::class.java,
        inputArgs: List<String> = ManagementFactory.getRuntimeMXBean().inputArguments,
    ): Boolean {
        // Java 22+ exposes Module.isNativeAccessEnabled() directly.
        val method = runCatching {
            Module::class.java.getMethod("isNativeAccessEnabled")
        }.getOrNull()
        if (method != null) {
            return runCatching { method.invoke(targetClass.module) as Boolean }.getOrDefault(false)
        }

        // Java 21 fallback: check JVM launch flags.
        return hasAllUnnamedFlag(inputArgs)
    }

    internal fun hasAllUnnamedFlag(inputArgs: List<String>): Boolean =
        inputArgs.any { arg ->
            arg == REQUIRED_FLAG ||
                (arg.startsWith("--enable-native-access=") &&
                    arg.substringAfter('=').split(',').any { it.trim() == "ALL-UNNAMED" })
        }
}
