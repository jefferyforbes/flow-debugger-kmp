package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.orion.nativeio.fs.PlatformFileSystem

/** Minimal file helpers for the compare pipeline (backed by com.orion:orion-native-io). */
object CompareFiles {
    fun fileExists(path: String): Boolean = PlatformFileSystem.exists(path)

    fun mkdirs(path: String) {
        check(PlatformFileSystem.mkdirs(path)) { "Failed to create directory: $path" }
    }

    fun write(path: String, content: String): Boolean =
        PlatformFileSystem.writeText(path, content)

    fun read(path: String): String? =
        if (PlatformFileSystem.exists(path)) PlatformFileSystem.readText(path) else null
}
