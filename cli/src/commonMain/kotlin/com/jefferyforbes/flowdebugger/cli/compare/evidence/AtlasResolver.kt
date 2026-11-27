package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.platform.ProcessResult
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator

/** Optional Atlas lookup: resolves a screen name to a source file; silent on any failure. */
object AtlasResolver {
    private val pathRegex = Regex("""[\w./-]+\.(?:kt|java|xml|swift)""")
    internal var runnerOverride: ((List<String>) -> ProcessResult)? = null

    fun resolveFile(screenName: String, project: String? = null): String? {
        val exe = if (runnerOverride != null) "atlas" else ToolLocator.find("atlas") ?: return null
        val trimmed = screenName.trim()
        val stripped = trimmed.removeSuffix(".kt").removeSuffix(".java").removeSuffix(".xml").removeSuffix(".swift")
        val symbol = stripped.filter { it.isLetterOrDigit() || it == '_' }
        if (symbol.isEmpty()) return null
        val cmd = mutableListOf(exe, "query")
        if (!project.isNullOrBlank()) {
            cmd += listOf("--project", project)
        }
        cmd += listOf("--action", "symbol", "--target", symbol)
        val res = runnerOverride?.invoke(cmd) ?: ArgvProcess.run(cmd)
        if (!res.ok) return null
        if (!res.output.contains("\"node\"") && res.output.contains("\"candidates\":[]")) return null
        return pathRegex.find(res.output)?.value
    }
}
