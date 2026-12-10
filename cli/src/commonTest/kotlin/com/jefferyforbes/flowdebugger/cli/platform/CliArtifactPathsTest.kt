package com.jefferyforbes.flowdebugger.cli.platform

import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliArtifactPathsTest {

    @AfterTest
    fun tearDown() {
        CliArtifactPaths.baseDirOverrideForTesting = null
    }

    @Test
    fun `CliArtifactPaths isolates MCP spillover and reproducers under configured base dir`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_artifact_iso_")
        try {
            CliArtifactPaths.baseDirOverrideForTesting = "$tmpDir/custom-artifacts/"
            assertEquals("$tmpDir/custom-artifacts", CliArtifactPaths.baseDir())
            assertEquals("$tmpDir/custom-artifacts/reproducers", CliArtifactPaths.reproducersDir())
            assertEquals("$tmpDir/custom-artifacts/mcp_audit_7.json", CliArtifactPaths.mcpFile("mcp_audit_7.json"))

            val huge = "x".repeat(5_000)
            val bounded = FlowDebuggerMcpServer.boundWithSpillover("fd_test", 7, huge)
            val expectedSpill = "$tmpDir/custom-artifacts/fd_test_7.txt"
            assertTrue(bounded.contains(expectedSpill), "Spillover should target isolated dir: $bounded")
            assertEquals(huge, PlatformFileSystem.readText(expectedSpill))
        } finally {
            CliArtifactPaths.baseDirOverrideForTesting = null
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
