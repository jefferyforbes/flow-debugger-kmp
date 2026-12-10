package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles

/**
 * Checked file writer for MCP artifacts that creates target parent directories
 * before writing and surfaces I/O failures explicitly instead of silently dropping them.
 */
internal object McpFileWriter {

    fun ensureParentDir(filePath: String) {
        val parent = parentDirOf(filePath) ?: return
        CompareFiles.mkdirs(parent)
    }

    fun writeText(filePath: String, content: String): Pair<Boolean, String?> {
        ensureParentDir(filePath)
        return if (CompareFiles.write(filePath, content)) {
            true to null
        } else {
            false to "Failed to write file '$filePath'"
        }
    }

    fun writeBytes(filePath: String, bytes: ByteArray): Pair<Boolean, String?> {
        ensureParentDir(filePath)
        return if (CliRuntime.writeFileBytes(filePath, bytes)) {
            true to null
        } else {
            false to "Failed to write binary file '$filePath'"
        }
    }

    internal fun parentDirOf(filePath: String): String? {
        val normalized = filePath.replace('\\', '/')
        val idx = normalized.lastIndexOf('/')
        return if (idx > 0) normalized.substring(0, idx) else null
    }
}
