package com.jefferyforbes.flowdebugger.cli.platform

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.HostOs

/** Resolves executables from PATH first, then standard fallback locations. */
object ToolLocator {
    internal var drawtextOverride: Boolean? = null
    internal var ffmpegOverride: String? = null
    internal var ffprobeOverride: String? = null
    private var cachedHasDrawtext: Boolean? = null

    fun find(name: String, fallback: String? = null): String? =
        findOnPath(name) ?: findInFallbacks(name, fallback)

    private fun findOnPath(name: String): String? {
        val isWindows = CliRuntime.hostOs == HostOs.WINDOWS
        val pathSeparator = if (isWindows) ";" else ":"
        val dirSeparator = if (isWindows) "\\" else "/"
        val candidateNames = if (isWindows && !name.endsWith(".exe", ignoreCase = true)) {
            listOf("$name.exe", name)
        } else {
            listOf(name)
        }
        val path = CliRuntime.getenv("PATH").orEmpty()
        return path.splitToSequence(pathSeparator)
            .filter { it.isNotEmpty() }
            .map { it.trimEnd('/', '\\') }
            .flatMap { cleanDir -> candidateNames.asSequence().map { "$cleanDir$dirSeparator$it" } }
            .firstOrNull { CliRuntime.isExecutable(it) }
    }

    private fun findInFallbacks(name: String, fallback: String?): String? {
        val commonFallbacks = listOfNotNull(
            fallback,
            "/opt/homebrew/bin/$name",
            "/usr/local/bin/$name",
            "/usr/bin/$name",
            "./tools/$name",
            "./build/bin/host/releaseExecutable/$name",
            "./build/bin/host/debugExecutable/$name"
        )
        return commonFallbacks.firstOrNull { CliRuntime.isExecutable(it) }
    }

    fun ffmpeg(): String? {
        ffmpegOverride?.let { return it.ifEmpty { null } }
        return find("ffmpeg")
    }

    fun ffprobe(): String? {
        ffprobeOverride?.let { return it.ifEmpty { null } }
        return find("ffprobe")
    }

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
