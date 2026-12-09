package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FaultMatrixRunnerTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
    }

    @Test
    fun `resolveSpec parses built-in CSV presets JSON files and rejects unknown names`() {
        val (presets, err) = FaultMatrixProfile.resolveSpec("normal,offline,server_500,clock_skew")
        assertNull(err)
        assertEquals(listOf("normal", "offline", "server_500", "clock_skew"), presets?.map { it.name })
        assertTrue(presets!![1].offlineMode)
        assertEquals(500, presets[2].httpOverrides["/*"]?.statusCode)

        val (bad, badErr) = FaultMatrixProfile.resolveSpec("offline,does_not_exist")
        assertNull(bad)
        assertNotNull(badErr)

        val dir = CliRuntime.createTempDir("/tmp", "fd_fault_spec_")
        val specPath = "$dir/matrix.json"
        CompareFiles.write(
            specPath,
            """{"profiles":[{"name":"custom_429","http_overrides":{"/v1/*":{"status_code":429,"delay_ms":100}}}]}"""
        )
        val (fromFile, fileErr) = FaultMatrixProfile.resolveSpec(specPath)
        assertNull(fileErr)
        assertEquals("custom_429", fromFile?.single()?.name)
        assertEquals(429, fromFile?.single()?.httpOverrides?.get("/v1/*")?.statusCode)
        CliRuntime.removeDir(dir)
    }

    @Test
    fun `runMatrix verifies graceful degradation writes failure bundle and resets faults in finally`() {
        val requests = mutableListOf<String>()
        var currentProfile = ""
        DevServerClient.requestOverride = { _, method, path, _, body ->
            requests += "$method $path ${body.orEmpty()}".trim()
            when {
                path == "/v1/faults" -> {
                    currentProfile = body.orEmpty()
                    LoopbackHttpReply(200, """{"ok":true}""")
                }
                path == "/v1/events/clear" -> LoopbackHttpReply(200, """{"ok":true}""")
                path.startsWith("/v1/waitForIdle") -> LoopbackHttpReply(200, """{"idle":true,"elapsed_ms":10}""")
                path.startsWith("/v1/screen") -> {
                    val defects = if (currentProfile.contains("500")) {
                        """[{"type":"overlap","severity":"ERROR","element_id":"err_banner","message":"overlaps button"}]"""
                    } else {
                        "[]"
                    }
                    LoopbackHttpReply(
                        200,
                        """{"screen_fingerprint":"fp1","activity":"Cart","touch_target_violations_count":0,"defects":$defects}"""
                    )
                }
                path.startsWith("/v1/events") -> {
                    val count = if (currentProfile.contains("\"offline_mode\":true")) 1 else 0
                    LoopbackHttpReply(200, """{"latest_seq":1,"count":$count,"events":[]}""")
                }
                else -> LoopbackHttpReply(404, """{"error":"unknown"}""")
            }
        }

        val bundleRoot = CliRuntime.createTempDir("/tmp", "fd_fault_bundles_")
        try {
            val endpoint = DevServerClient.EndpointConfig(port = 41111, token = "tok", platform = "desktop")
            val profiles = FaultMatrixProfile.resolveSpec("normal,offline,server_500").first!!
            val outcomes = FaultMatrixRunner.runMatrix(endpoint, profiles, minTouchTargetDp = 48, bundleDir = bundleRoot)

            assertEquals(3, outcomes.size)
            assertTrue(outcomes[0].passed)
            assertFalse(outcomes[1].passed)
            assertEquals(1, outcomes[1].exceptionEventsCount)
            assertTrue(CompareFiles.fileExists("$bundleRoot/fault_offline/fault_profile.json"))
            assertFalse(outcomes[2].passed)
            assertEquals(1, outcomes[2].errorDefectsCount)
            assertTrue(CompareFiles.fileExists("$bundleRoot/fault_server_500/screen.json"))
            assertTrue(requests.last().contains("POST /v1/faults") && requests.last().contains("\"reset\":true"))
        } finally {
            CliRuntime.removeDir(bundleRoot)
        }
    }

    @Test
    fun `CrawlCommand parses fault-matrix CLI option`() {
        val (cfg, err) = CrawlCommand.parseCrawlArgs(listOf("--max-states", "5", "--fault-matrix", "normal,offline"))
        assertNull(err)
        assertEquals("normal,offline", cfg?.faultMatrixSpec)
    }
}
