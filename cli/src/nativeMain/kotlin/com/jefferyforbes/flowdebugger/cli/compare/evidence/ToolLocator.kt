@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli.compare.evidence

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.X_OK
import platform.posix.access
import platform.posix.getenv

/** Resolves executables from PATH first, then standard fallback locations. */
object ToolLocator {
    internal var drawtextOverride: Boolean? = null
    private var cachedHasDrawtext: Boolean? = null

    fun find(name: String, fallback: String? = null): String? {
        val path = getenv("PATH")?.toKString().orEmpty()
        for (dir in path.split(":").filter { it.isNotEmpty() }) {
            val candidate = "$dir/$name"
            if (access(candidate, X_OK) == 0) return candidate
        }
        val commonFallbacks = listOfNotNull(
            fallback,
            "/opt/homebrew/bin/$name",
            "/usr/local/bin/$name",
            "/usr/bin/$name",
            "./tools/$name",
            "./build/bin/host/releaseExecutable/$name",
            "./build/bin/host/debugExecutable/$name"
        )
        for (cand in commonFallbacks) {
            if (access(cand, X_OK) == 0) return cand
        }
        return null
    }

    fun ffmpeg(): String? = find("ffmpeg")

    fun ffprobe(): String? = find("ffprobe")

    fun hasDrawtext(): Boolean {
        drawtextOverride?.let { return it }
        cachedHasDrawtext?.let { return it }
        val exe = ffmpeg() ?: return false
        val res = ArgvProcess.run(listOf(exe, "-v", "quiet", "-filters"))
        val detected = res.ok && res.output.contains("drawtext")
        cachedHasDrawtext = detected
        return detected
    }
}
