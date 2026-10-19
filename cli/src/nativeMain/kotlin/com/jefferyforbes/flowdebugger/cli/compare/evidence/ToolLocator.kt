@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli.compare.evidence

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.X_OK
import platform.posix.access
import platform.posix.getenv

/** Resolves executables from PATH first, then a fallback location. */
object ToolLocator {
    fun find(name: String, fallback: String? = null): String? {
        val path = getenv("PATH")?.toKString().orEmpty()
        for (dir in path.split(":").filter { it.isNotEmpty() }) {
            val candidate = "$dir/$name"
            if (access(candidate, X_OK) == 0) return candidate
        }
        return fallback?.takeIf { access(it, X_OK) == 0 }
    }

    fun ffmpeg(): String? = find("ffmpeg", "/opt/homebrew/bin/ffmpeg")

    fun ffprobe(): String? = find("ffprobe", "/opt/homebrew/bin/ffprobe")
}
