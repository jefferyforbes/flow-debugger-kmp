package com.jefferyforbes.flowdebugger.cli.platform

import com.jefferyforbes.flowdebugger.cli.CliRuntime

/**
 * Centralized artifact directory resolution for CLI/MCP spillover files and reproducer bundles.
 * Supports `FLOW_DEBUGGER_ARTIFACT_DIR` overrides and isolated temp directories in tests.
 */
internal object CliArtifactPaths {
    const val DEFAULT_BASE_DIR = ".artifacts/flow-debugger"
    const val ENV_VAR = "FLOW_DEBUGGER_ARTIFACT_DIR"

    internal var baseDirOverrideForTesting: String? = null

    fun baseDir(): String {
        val raw = baseDirOverrideForTesting
            ?: CliRuntime.getenv(ENV_VAR)
            ?: DEFAULT_BASE_DIR
        return raw.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_DIR }
    }

    fun reproducersDir(): String = "${baseDir()}/reproducers"

    fun mcpFile(fileName: String): String = "${baseDir()}/$fileName"

    fun ensureBaseDir() {
        CompareFiles.mkdirs(baseDir())
    }
}
