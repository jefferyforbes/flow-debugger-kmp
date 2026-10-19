package com.jefferyforbes.flowdebugger.cli.compare.evidence

/** Optional Atlas lookup: resolves a screen name to a source file; silent on any failure. */
object AtlasResolver {
    private val pathRegex = Regex("""[\w./-]+\.(?:kt|java|xml|swift)""")

    fun resolveFile(screenName: String): String? {
        val exe = ToolLocator.find("atlas") ?: return null
        val symbol = screenName.filter { it.isLetterOrDigit() }
        if (symbol.isEmpty()) return null
        val res = ArgvProcess.run(listOf(exe, "query", "--action", "search", symbol))
        if (!res.ok) return null
        return pathRegex.find(res.output)?.value
    }
}
