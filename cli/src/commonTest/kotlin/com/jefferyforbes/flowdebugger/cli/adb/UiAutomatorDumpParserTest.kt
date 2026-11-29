package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UiAutomatorDumpParserTest {

    @Test
    fun `parses tty dump stripping trailing banner converting dp redacting passwords and detecting defects`() {
        val rawDump = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example.shop" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][824,1830]">
                <node index="0" text="" resource-id="com.example.shop:id/flow_debugger_pull_tab" class="android.view.View" package="com.example.shop" content-desc="DEBUG" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[728,800][824,944]" />
                <node index="1" text="secret123" resource-id="com.example.shop:id/password_field" class="android.widget.EditText" package="com.example.shop" content-desc="" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="true" bounds="[32,100][400,200]" />
                <node index="2" text="" resource-id="com.example.shop:id/icon_close" class="android.widget.ImageButton" package="com.example.shop" content-desc="" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[32,240][96,304]" />
                <node index="3" text="Help" resource-id="com.example.shop:id/btn_help" class="android.widget.Button" package="com.example.shop" content-desc="" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[100,240][240,304]" />
              </node>
            </hierarchy>
            UI hierchary dumped to: /dev/tty
        """.trimIndent()

        val res = UiAutomatorDumpParser.parseToAuditJson(
            rawOutput = rawDump,
            activityName = "com.example.shop",
            density = 2.0f,
            screenWidthDp = 412,
            screenHeightDp = 915,
            minTouchTargetDp = 48
        )
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(res)
        assertEquals(4, res.nodeCount)
        assertEquals(2, res.violationsCount)

        val obj = SafeJson.parseObjectOrNull(res.json)
        assertNotNull(obj)
        assertEquals("uiautomator", SafeJson.strOrNull(obj["audit_source"]))
        assertTrue(!res.json.contains("secret123"), "Password text must be redacted")
        assertTrue(res.json.contains("[REDACTED_PASSWORD]"))
        assertTrue(!res.json.contains("flow_debugger_pull_tab"), "Debugger chrome must be excluded")
        assertTrue(res.json.contains("missing_content_description"))
        assertTrue(res.json.contains("sibling_crowding"))
        assertTrue(res.json.contains("FrameLayout#0 > icon_close"))
    }

    @Test
    fun `rejects DOCTYPE XML bombs and malformed dumps`() {
        val xxeDump = """
            <?xml version="1.0"?>
            <!DOCTYPE hierarchy [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <hierarchy rotation="0"></hierarchy>
        """.trimIndent()
        val xxeRes = UiAutomatorDumpParser.parseToAuditJson(xxeDump, "com.example", 2.0f, 412, 915)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(xxeRes)
        assertIs<AdbTransportError.MalformedPayload>(xxeRes.error)

        val missingEnd = "<hierarchy><node bounds=\"[0,0][100,100]\" />"
        val truncatedRes = UiAutomatorDumpParser.parseToAuditJson(missingEnd, "com.example", 2.0f, 412, 915)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(truncatedRes)
    }

    @Test
    fun `ASCII transliterator converts accented characters and symbols cleanly`() {
        assertEquals("hello", AsciiInputTransliterator.transliterate("héllo"))
        assertEquals("GBP12.50 - EUR10", AsciiInputTransliterator.transliterate("£12.50 — €10"))
    }

    @Test
    fun `skipped containers preserve XML stack depth decodes supplementary entities and detects vertical crowding`() {
        val rawDump = """
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="com.example:id/root_col" class="android.widget.LinearLayout" package="com.example" content-desc="" clickable="false" enabled="true" focusable="false" scrollable="true" long-clickable="false" password="false" bounds="[0,0][800,1600]">
                <node index="0" text="" resource-id="" class="android.view.ViewStub" package="com.example" content-desc="" clickable="false" enabled="true" focusable="false" scrollable="false" long-clickable="false" password="false" bounds="[0,0][0,0]">
                  <node index="0" text="Ghost" resource-id="com.example:id/ghost" class="android.widget.TextView" bounds="[0,0][0,0]" />
                </node>
                <node index="1" text="" resource-id="com.example:id/flow_debugger_host" class="android.widget.FrameLayout" bounds="[0,0][100,100]">
                  <node index="0" text="DebuggerChild" resource-id="com.example:id/internal_child" class="android.widget.Button" clickable="true" enabled="true" bounds="[10,10][90,90]" />
                </node>
                <node index="2" text="Hi &#128512; &#x1F600;" resource-id="com.example:id/btn_top" class="android.widget.Button" content-desc="Top" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[40,100][240,200]" />
                <node index="3" text="Bottom" resource-id="com.example:id/btn_bottom" class="android.widget.Button" content-desc="Bottom" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[40,208][240,308]" />
              </node>
            </hierarchy>
        """.trimIndent()

        val res = UiAutomatorDumpParser.parseToAuditJson(
            rawOutput = rawDump,
            activityName = "com.example",
            density = 2.0f,
            screenWidthDp = 400,
            screenHeightDp = 800,
            minTouchTargetDp = 48
        )
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(res)
        assertEquals(3, res.nodeCount)
        assertTrue(!res.json.contains("internal_child"))
        assertTrue(!res.json.contains("DebuggerChild"))
        assertTrue(res.json.contains("root_col > btn_top"))
        assertTrue(res.json.contains("Hi \uD83D\uDE00 \uD83D\uDE00"))
        assertTrue(res.json.contains("sibling_crowding"))
        assertTrue(res.json.contains("vertical interactive siblings"))
    }
}
