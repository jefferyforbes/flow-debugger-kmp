package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** Resolves executables from PATH first, then standard fallback locations. */
object ToolLocator {
    internal var drawtextOverride: Boolean? = null
    internal var ffmpegOverride: String? = null
    internal var ffprobeOverride: String? = null
    private var cachedHasDrawtext: Boolean? = null

    fun find(name: String, fallback: String? = null): String? {
        val path = CliRuntime.getenv("PATH").orEmpty()
        for (dir in path.split(":").filter { it.isNotEmpty() }) {
            val candidate = "$dir/$name"
            if (CliRuntime.isExecutable(candidate)) return candidate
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
            if (CliRuntime.isExecutable(cand)) return cand
        }
        return null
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
