package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdbParserAndAuditMutationTest {

    @Test
    fun `UiAutomatorDumpParser enforces XML entity codepoint boundaries and 4dp sibling crowding boundaries`() {
        val xml = """
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.LinearLayout" package="com.app" clickable="false" enabled="true" bounds="[0,0][800,1600]">
                <node index="0" text="&#x0;&#1;&#xD7FF;&#xD800;&#xDFFF;&#xE000;&#xFFFF;&#x10000;&#x10FFFF;&#x110000;" resource-id="ent_lbl" class="android.widget.TextView" package="com.app" clickable="false" enabled="true" bounds="[0,0][200,40]"/>
                <node index="1" text="H1" resource-id="h_left" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[0,100][100,200]"/>
                <node index="2" text="H2" resource-id="h_crowd" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[114,100][214,200]"/>
                <node index="3" text="H3" resource-id="h_ok" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[230,100][330,200]"/>
                <node index="4" text="V1" resource-id="v_top" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[0,300][100,400]"/>
                <node index="5" text="V2" resource-id="v_crowd" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[0,414][100,514]"/>
                <node index="6" text="V3" resource-id="v_ok" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[0,530][100,630]"/>
              </node>
            </hierarchy>
        """.trimIndent()

        // density = 2.0: 14px = 7dp (< 8dp -> crowded!), 16px = 8dp (>= 8dp -> NOT crowded!)
        val res = UiAutomatorDumpParser.parseToAuditJson(
            rawOutput = xml,
            activityName = "CrowdAct",
            density = 2.0f,
            screenWidthDp = 400,
            screenHeightDp = 800,
            minTouchTargetDp = 48
        )
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(res)
        val obj = SafeJson.parseObjectOrNull(res.json)!!
        val views = obj["views"]!!.jsonArray
        val entText = SafeJson.strOrNull(views[1].jsonObject["text"])!!
        // Invalid entities &#x0;, &#xD800;, &#xDFFF;, &#x110000; remain raw; valid entities decode accurately
        assertTrue(entText.contains("&#x0;"))
        assertTrue(entText.contains("&#xD800;"))
        assertTrue(entText.contains("&#xDFFF;"))
        assertTrue(entText.contains("&#x110000;"))
        assertTrue(entText.contains("\u0001"))
        assertTrue(entText.contains("\uD7FF"))
        assertTrue(entText.contains("\uE000"))
        assertTrue(entText.contains("\uFFFF"))
        assertTrue(entText.contains("\uD800\uDC00")) // U+10000
        assertTrue(entText.contains("\uDBFF\uDFFF")) // U+10FFFF

        val defects = obj["defects"]!!.jsonArray.map { it.jsonObject }
        val crowdMessages = defects
            .filter { SafeJson.strOrNull(it["type"]) == "sibling_crowding" }
            .map { SafeJson.strOrNull(it["element_id"]) to SafeJson.strOrNull(it["related_element_id"]) }
        assertTrue(("h_left" to "h_crowd") in crowdMessages)
        assertFalse(("h_crowd" to "h_ok") in crowdMessages) // 4dp gap is allowed
        assertTrue(("v_top" to "v_crowd") in crowdMessages)
        assertFalse(("v_crowd" to "v_ok") in crowdMessages) // 4dp vertical gap is allowed
    }

    @Test
    fun `AdbAuditClient resolves combined display metrics falls back on dump failures and handles FLAG_SECURE`() {
        val xml = """<hierarchy rotation="0"><node index="0" text="Ok" resource-id="btn" class="android.widget.Button" package="com.app" clickable="true" enabled="true" bounds="[0,0][200,120]"/></hierarchy>"""
        val cmds = mutableListOf<String>()
        var failMode = "none"
        val adb = FakeAdbRunner { args ->
            val joined = args.joinToString(" ")
            cmds += joined
            when {
                joined.contains("wm density && wm size") ->
                    if (failMode == "bad_metrics") AdbResult(0, "density: 0\nsize: 1080x2400")
                    else AdbResult(0, "Physical density: 320\nPhysical size: 1080x2400")
                joined.contains("wm density") -> AdbResult(0, "Physical density: 480")
                joined.contains("wm size") -> AdbResult(0, "Physical size: 1080x2400")
                joined.contains("uiautomator dump /dev/tty") -> AdbResult(1, "tty disabled")
                joined.contains("uiautomator dump --compressed") ->
                    when (failMode) {
                        "flag_secure" -> AdbResult(1, "ERROR: FLAG_SECURE window")
                        "empty_err" -> AdbResult(1, "")
                        else -> AdbResult(0, "UI hierchary dumped to file")
                    }
                joined.contains("uiautomator dump") -> AdbResult(0, "ERROR: could not get idle state")
                joined.contains("exec-out cat") -> AdbResult(0, xml)
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(adb, driverMode = AdbAuditClient.DRIVER_UIAUTOMATOR)
        val okJson = client.captureAuditJson("com.app", minTouchTargetDp = 48, maxAttempts = 1, intervalMs = 0L)
        assertNotNull(okJson)
        val parsed = SafeJson.parseObjectOrNull(okJson)!!
        assertEquals(2.0, SafeJson.doubleOrNull(parsed["density"])!!, 0.001)
        assertEquals(540, SafeJson.intOrNull(parsed["screen_width_dp"]))
        assertEquals(1200, SafeJson.intOrNull(parsed["screen_height_dp"]))
        assertTrue(cmds.any { it.contains("--compressed") })

        // FLAG_SECURE classification
        val client2 = AdbAuditClient(adb, driverMode = AdbAuditClient.DRIVER_UIAUTOMATOR)
        failMode = "flag_secure"
        assertNull(client2.captureAuditJson("com.app", minTouchTargetDp = 48, maxAttempts = 1, intervalMs = 0L))
        assertIs<AdbTransportError.FlagSecureBlocked>(client2.lastTransportError)

        // Empty dump error + bad combined metrics fallback
        val client3 = AdbAuditClient(adb, driverMode = AdbAuditClient.DRIVER_UIAUTOMATOR)
        failMode = "empty_err"
        assertNull(client3.captureAuditJson("com.app", minTouchTargetDp = 48, maxAttempts = 1, intervalMs = 0L))
        val timeoutErr = assertIs<AdbTransportError.DumpTimeout>(client3.lastTransportError)
        assertTrue(timeoutErr.message.contains("exit=1"))
    }
}
