package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
                <node index="3" text="Help &amp; FAQ &#65; &#x42; &quot;hi&quot; &apos;ok&apos; &lt;1&gt; &bogus;" resource-id="com.example.shop:id/btn_help" class="android.widget.Button" package="com.example.shop" content-desc="Support link" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[100,240][240,304]" />
                <node index="4" text="Offscreen" resource-id="com.example.shop:id/off_btn" class="android.widget.Button" package="com.example.shop" content-desc="" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[800,100][920,200]" />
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
        assertEquals(5, res.nodeCount)
        assertEquals(2, res.violationsCount)

        val obj = SafeJson.parseObjectOrNull(res.json)
        assertNotNull(obj)
        assertEquals("com.example.shop", SafeJson.strOrNull(obj["activity"]))
        assertEquals(412, SafeJson.intOrNull(obj["screen_width_dp"]))
        assertEquals(915, SafeJson.intOrNull(obj["screen_height_dp"]))
        assertEquals(48, SafeJson.intOrNull(obj["target_threshold_dp"]))
        assertEquals(2, SafeJson.intOrNull(obj["touch_target_violations_count"]))
        assertEquals(4, SafeJson.intOrNull(obj["total_interactive_elements"]))
        assertEquals(5, SafeJson.intOrNull(obj["total_views_inspected"]))
        assertEquals(2, SafeJson.intOrNull(obj["schema_version"]))
        assertEquals("uiautomator", SafeJson.strOrNull(obj["audit_source"]))
        assertTrue(!res.json.contains("secret123"), "Password text must be redacted")
        assertTrue(res.json.contains("[REDACTED_PASSWORD]"))
        assertTrue(!res.json.contains("flow_debugger_pull_tab"), "Debugger chrome must be excluded")

        val views = SafeJson.arrayOrNull(obj["views"])!!
        val helpView = views.mapNotNull { SafeJson.objOrNull(it) }.first { SafeJson.strOrNull(it["id"]) == "btn_help" }
        assertEquals("Help & FAQ A B \"hi\" 'ok' <1> &bogus;", SafeJson.strOrNull(helpView["text"]))
        assertEquals("Support link", SafeJson.strOrNull(helpView["content_desc"]))
        assertEquals(true, SafeJson.boolOrNull(helpView["is_clickable"]))
        assertEquals("node_0", SafeJson.strOrNull(helpView["parent_id"]))

        val interactive = SafeJson.arrayOrNull(obj["interactive_elements"])!!.mapNotNull { SafeJson.objOrNull(it) }
        val closeItem = interactive.first { SafeJson.strOrNull(it["id"]) == "icon_close" }
        assertEquals(32, SafeJson.intOrNull(closeItem["width_dp"]))
        assertEquals(32, SafeJson.intOrNull(closeItem["height_dp"]))
        assertEquals(false, SafeJson.boolOrNull(closeItem["passes_48dp"]))
        val deficit = SafeJson.objOrNull(closeItem["deficit_dp"])!!
        assertEquals(16, SafeJson.intOrNull(deficit["width_deficit"]))
        assertEquals(16, SafeJson.intOrNull(deficit["height_deficit"]))
        assertTrue(SafeJson.strOrNull(closeItem["suggested_remediation"])!!.contains("48dp"))

        val pwItem = interactive.first { SafeJson.strOrNull(it["id"]) == "password_field" }
        assertEquals(true, SafeJson.boolOrNull(pwItem["is_editable"]))

        val defectTypes = SafeJson.arrayOrNull(obj["defects"])!!
            .mapNotNull { SafeJson.strOrNull(SafeJson.objOrNull(it)?.get("type")) }
            .toSet()
        assertTrue("missing_content_description" in defectTypes)
        assertTrue("sibling_crowding" in defectTypes)
        assertTrue("off_screen" in defectTypes)
    }

    @Test
    fun `detects overlapping siblings exempts scrollable children and normalizes density fallbacks`() {
        val rawDump = """
            <hierarchy rotation="0">
              <node index="0" class="android.widget.ScrollView" scrollable="true" clickable="false" bounds="[0,0][400,600]">
                <node index="0" class="android.widget.Button" resource-id="pkg:id/scroll_child" text="InScroll" clickable="true" bounds="[10,550][200,700]" />
              </node>
              <node index="1" class="android.widget.LinearLayout" clickable="false" bounds="[0,0][400,600]">
                <node index="0" class="android.widget.Button" resource-id="pkg:id/ov_a" text="A" clickable="true" bounds="[10,10][110,70]" />
                <node index="1" class="android.widget.Button" resource-id="pkg:id/ov_b" text="B" clickable="true" bounds="[50,20][150,80]" />
              </node>
            </hierarchy>
        """.trimIndent()

        val res = UiAutomatorDumpParser.parseToAuditJson(
            rawOutput = rawDump,
            activityName = "OverlapActivity",
            density = 0f,
            screenWidthDp = 0,
            screenHeightDp = 0,
            minTouchTargetDp = 48
        )
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(res)
        val obj = SafeJson.parseObjectOrNull(res.json)!!
        assertEquals(1.0, SafeJson.doubleOrNull(obj["density"]))
        assertTrue((SafeJson.intOrNull(obj["screen_width_dp"]) ?: 0) >= 400)
        assertTrue((SafeJson.intOrNull(obj["screen_height_dp"]) ?: 0) >= 600)

        val defects = SafeJson.arrayOrNull(obj["defects"])!!.mapNotNull { SafeJson.objOrNull(it) }
        assertTrue(defects.any { SafeJson.strOrNull(it["type"]) == "overlap" })
        assertFalse(defects.any { SafeJson.strOrNull(it["type"]) == "off_screen" && SafeJson.strOrNull(it["element_id"]) == "scroll_child" })
    }

    @Test
    fun `rejects DOCTYPE XML bombs oversized payloads invalid bounds and malformed dumps`() {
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

        val badBounds = "<hierarchy><node bounds=\"invalid\" /><node bounds=\"[10,10][10,20]\" /></hierarchy>"
        val emptySuccess = UiAutomatorDumpParser.parseToAuditJson(badBounds, "com.example", 1.0f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(emptySuccess)
        assertTrue(emptySuccess.nodeCount == 0)

        // Nested parent/child with text do not trigger false overlap; actions & ordinal breadcrumbs verified
        val nestedXml = """
            <hierarchy rotation="0">
              <node index="0" class="android.widget.FrameLayout" content-desc="CardDesc" clickable="true" bounds="[0,0][200,200]">
                <node index="0" class="android.widget.TextView" text="InnerA" bounds="[10,10][100,40]" />
                <node index="1" class="android.widget.TextView" text="" bounds="[10,50][100,90]" />
                <node index="2" class="android.widget.ScrollView" scrollable="true" bounds="[0,100][200,200]">
                  <node index="0" class="android.widget.EditText" text="EditMe" clickable="true" bounds="[10,110][190,170]" />
                </node>
              </node>
            </hierarchy>
        """.trimIndent()
        val nestedRes = UiAutomatorDumpParser.parseToAuditJson(nestedXml, "NestedAct", 1.0f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(nestedRes)
        val nObj = SafeJson.parseObjectOrNull(nestedRes.json)!!
        val nDefects = SafeJson.arrayOrNull(nObj["defects"])!!.mapNotNull { SafeJson.objOrNull(it) }
        assertFalse(nDefects.any { SafeJson.strOrNull(it["type"]) == "overlap" })
        val nViews = SafeJson.arrayOrNull(nObj["views"])!!.mapNotNull { SafeJson.objOrNull(it) }
        assertTrue(nViews.any { SafeJson.strOrNull(it["node_path"]) == "CardDesc > InnerA" })
        assertTrue(nViews.any { SafeJson.strOrNull(it["node_path"]) == "CardDesc > TextView#1" })
        val nInteractive = SafeJson.arrayOrNull(nObj["interactive_elements"])!!.mapNotNull { SafeJson.objOrNull(it) }
        val editElem = nInteractive.first { SafeJson.strOrNull(it["id"]) == "EditMe" }
        val actions = SafeJson.arrayOrNull(editElem["actions"])!!.mapNotNull { SafeJson.strOrNull(it) }.toSet()
        assertEquals(setOf("OnClick", "SetText"), actions)
        val cardActions = SafeJson.arrayOrNull(
            nInteractive.first { SafeJson.strOrNull(it["id"]) == "CardDesc" }["actions"]
        )!!.mapNotNull { SafeJson.strOrNull(it) }.toSet()
        assertTrue("OnClick" in cardActions)

        val oversized = "<hierarchy>" + "a".repeat(4 * 1024 * 1024 + 5) + "</hierarchy>"
        val oversizedRes = UiAutomatorDumpParser.parseToAuditJson(oversized, "com.example", 1.0f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(oversizedRes)
        assertTrue(oversizedRes.error.message.contains("4 MB"))

        val entityBomb = "<hierarchy><!ENTITY foo 'bar'><node bounds=\"[0,0][100,100]\"/></hierarchy>"
        val entityRes = UiAutomatorDumpParser.parseToAuditJson(entityBomb, "com.example", 1.0f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(entityRes)
        assertTrue(entityRes.error.message.contains("DOCTYPE/ENTITY"))

        val boundaryXml = """
            <hierarchy rotation="0">
              <node index="0" class="android.widget.Button" resource-id="pkg:id/exact_pass" text="Exact" clickable="true" long-clickable="false" enabled="true" focusable="false" scrollable="false" bounds="[0,0][48,48]" />
              <node index="1" class="android.widget.Button" resource-id="pkg:id/height_short" text="ShortH" clickable="false" long-clickable="true" enabled="true" focusable="false" scrollable="false" bounds="[0,100][100,147]" />
              <node index="2" class="android.widget.Button" resource-id="pkg:id/disabled_small" text="Off" clickable="true" enabled="false" bounds="[200,200][210,210]" />
              <node index="3" class="android.widget.TextView" package="com.fallback.pkg" text="" clickable="false" enabled="true" bounds="[-5,10][50,60]" />
              <node index="4" class="android.widget.Button" resource-id="pkg:id/off_top_left_bottom" text="Edge" clickable="true" enabled="true" bounds="[10,-2][60,920]" />
            </hierarchy>
        """.trimIndent()
        val boundaryRes = UiAutomatorDumpParser.parseToAuditJson(
            rawOutput = boundaryXml,
            activityName = "   ",
            density = Float.NaN,
            screenWidthDp = -10,
            screenHeightDp = 915,
            minTouchTargetDp = 48
        )
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(boundaryRes)
        assertEquals(5, boundaryRes.nodeCount)
        assertEquals(1, boundaryRes.violationsCount)
        val bObj = SafeJson.parseObjectOrNull(boundaryRes.json)!!
        assertEquals("com.fallback.pkg", SafeJson.strOrNull(bObj["activity"]))
        assertEquals(210, SafeJson.intOrNull(bObj["screen_width_dp"]))
        assertEquals(1, SafeJson.intOrNull(bObj["touch_target_violations_count"]))
        assertEquals(3, SafeJson.intOrNull(bObj["total_interactive_elements"]))
        val exactInteractive = SafeJson.arrayOrNull(bObj["interactive_elements"])!!
            .mapNotNull { SafeJson.objOrNull(it) }
            .first { SafeJson.strOrNull(it["id"]) == "exact_pass" }
        assertEquals(true, SafeJson.boolOrNull(exactInteractive["passes_48dp"]))
        assertEquals(null, exactInteractive["deficit_dp"])
        val shortInteractive = SafeJson.arrayOrNull(bObj["interactive_elements"])!!
            .mapNotNull { SafeJson.objOrNull(it) }
            .first { SafeJson.strOrNull(it["id"]) == "height_short" }
        assertEquals(false, SafeJson.boolOrNull(shortInteractive["passes_48dp"]))
        assertEquals(0, SafeJson.intOrNull(SafeJson.objOrNull(shortInteractive["deficit_dp"])!!["width_deficit"]))
        assertEquals(1, SafeJson.intOrNull(SafeJson.objOrNull(shortInteractive["deficit_dp"])!!["height_deficit"]))

        // Exact edge-by-edge off_screen boundary + 7dp vs 8dp sibling crowding + xOverlap 2 vs 3
        val edgeAndGapXml = """
            <hierarchy rotation="0">
              <node index="0" class="android.widget.FrameLayout" bounds="[0,0][400,800]">
                <node index="0" resource-id="id/in_bounds" text="In" clickable="true" bounds="[0,0][400,800]" />
                <node index="1" resource-id="id/off_l" text="L" clickable="true" bounds="[-1,10][50,60]" />
                <node index="2" resource-id="id/off_r" text="R" clickable="true" bounds="[350,10][401,60]" />
                <node index="3" resource-id="id/off_t" text="T" clickable="true" bounds="[10,-1][60,50]" />
                <node index="4" resource-id="id/off_b" text="B" clickable="true" bounds="[10,750][60,801]" />
                <node index="5" resource-id="id/sib_base" text="B1" clickable="true" bounds="[10,100][60,150]" />
                <node index="6" resource-id="id/sib_gap7" text="B2" clickable="true" bounds="[67,100][117,150]" />
                <node index="7" resource-id="id/sib_gap8" text="B3" clickable="true" bounds="[125,100][175,150]" />
                <node index="8" resource-id="id/pw_empty" text="" password="true" clickable="true" bounds="[10,200][80,250]" />
                <node index="9" resource-id="id/ov_thin" text="Thin" clickable="true" bounds="[10,300][60,350]" />
                <node index="10" resource-id="id/ov_edge2" text="Edge2" clickable="true" bounds="[58,300][110,350]" />
              </node>
            </hierarchy>
        """.trimIndent()
        val edgeRes = UiAutomatorDumpParser.parseToAuditJson(edgeAndGapXml, "EdgeAct", 1.0f, 400, 800, 48)
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(edgeRes)
        val eObj = SafeJson.parseObjectOrNull(edgeRes.json)!!
        val eDefects = SafeJson.arrayOrNull(eObj["defects"])!!.mapNotNull { SafeJson.objOrNull(it) }
        val offIds = eDefects.filter { SafeJson.strOrNull(it["type"]) == "off_screen" }.map { SafeJson.strOrNull(it["element_id"]) }.toSet()
        assertEquals(setOf("off_l", "off_r", "off_t", "off_b"), offIds)
        val crowdIds = eDefects.filter { SafeJson.strOrNull(it["type"]) == "sibling_crowding" }.map { SafeJson.strOrNull(it["element_id"]) }
        assertEquals(listOf("sib_base"), crowdIds)
        assertFalse(eDefects.any { SafeJson.strOrNull(it["type"]) == "overlap" && SafeJson.strOrNull(it["element_id"]) == "ov_thin" })
        assertFalse(edgeRes.json.contains("[REDACTED_PASSWORD]"))

        // Y-axis overlap 3 vs 2, ancestor exemption, XML entities, resolveFrameLabel content-desc/text fallback, and non-hierarchy failure
        val extraXml = """
            <hierarchy rotation="0">
              <node index="0" content-desc="SecDesc" clickable="true" scrollable="true" bounds="[0,0][400,800]">
                <node index="0" text="SubHdr" class="android.widget.EditText" clickable="false" bounds="[10,10][120,60]">
                  <node index="0" bounds="[15,15][50,40]" />
                </node>
                <node index="1" resource-id="id/y_a" text="Y1" clickable="true" bounds="[10,300][60,350]" />
                <node index="2" resource-id="id/y_ov3" text="Y2" clickable="true" bounds="[10,347][60,400]" />
                <node index="3" resource-id="id/y_thin_a" text="YT1" clickable="true" bounds="[200,300][250,350]" />
                <node index="4" resource-id="id/y_thin_b" text="YT2" clickable="true" bounds="[200,348][250,400]" />
                <node index="5" resource-id="id/anc_box" text="A&amp;B &lt;C&gt; &quot;D&quot; &apos;E&apos; &#65; &#x42; &#X43; &unknown; &" clickable="true" bounds="[10,420][120,480]">
                  <node index="0" resource-id="id/desc_box" text="Child" clickable="true" bounds="[20,430][110,470]" />
                </node>
              </node>
            </hierarchy>
        """.trimIndent()
        val extraRes = UiAutomatorDumpParser.parseToAuditJson(extraXml, "ExtraAct", 1.0f, 400, 800, 48)
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(extraRes)
        val exObj = SafeJson.parseObjectOrNull(extraRes.json)!!
        val exViews = SafeJson.arrayOrNull(exObj["views"])!!.mapNotNull { SafeJson.objOrNull(it) }
        assertTrue(exViews.any { SafeJson.strOrNull(it["node_path"]) == "SecDesc > SubHdr > View#0" })
        val ancView = exViews.first { SafeJson.strOrNull(it["id"]) == "anc_box" }
        assertEquals("A&B <C> \"D\" 'E' A B C &unknown; &", SafeJson.strOrNull(ancView["text"]))
        val exInteractive = SafeJson.arrayOrNull(exObj["interactive_elements"])!!.mapNotNull { SafeJson.objOrNull(it) }
        val descActions = SafeJson.arrayOrNull(exInteractive.first { SafeJson.strOrNull(it["id"]) == "desc_box" }["actions"])!!
            .mapNotNull { SafeJson.strOrNull(it) }.toSet()
        assertEquals(setOf("OnClick"), descActions)
        val scrollActions = SafeJson.arrayOrNull(exInteractive.first { SafeJson.strOrNull(it["id"]) == "SecDesc" }["actions"])!!
            .mapNotNull { SafeJson.strOrNull(it) }.toSet()
        assertEquals(setOf("OnClick", "ScrollBy"), scrollActions)
        val exDefects = SafeJson.arrayOrNull(exObj["defects"])!!.mapNotNull { SafeJson.objOrNull(it) }
        assertTrue(exDefects.any { SafeJson.strOrNull(it["type"]) == "overlap" && SafeJson.strOrNull(it["element_id"]) == "y_a" })
        assertFalse(exDefects.any { SafeJson.strOrNull(it["type"]) == "overlap" && SafeJson.strOrNull(it["element_id"]) == "y_thin_a" })
        assertFalse(exDefects.any { SafeJson.strOrNull(it["type"]) == "overlap" && SafeJson.strOrNull(it["element_id"]) == "anc_box" })

        val bridgeFail = UiAutomatorDumpParser.parseToAuditJson("ERROR: null root node returned by UiTestAutomationBridge", "A", 1.0f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(bridgeFail)
        val idleFail = UiAutomatorDumpParser.parseToAuditJson("ERROR: could not get idle state", "A", 1.0f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(idleFail)
    }

    @Test
    fun `ASCII transliterator converts accented ranges quotes dashes currency and empty input`() {
        assertEquals("", AsciiInputTransliterator.transliterate(""))
        assertEquals("A a C c E e I i N n O o U u", AsciiInputTransliterator.transliterate("À à Ç ç È è Ì ì Ñ ñ Ò ò Ù ù"))
        assertEquals("GBP12.50 - 'ok' \"yes\" EUR10\t\n", AsciiInputTransliterator.transliterate("£12.50 — ‘ok’ “yes” €10\t\n"))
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

    @Test
    fun `xml entity length bounds surrogate boundaries negative bounds and crowding thresholds`() {
        // Test entity boundary lengths (len=0 `&;`, len=11 `&#x10FFFF;`, len=12 too long), surrogate codepoints, invalid codepoints, single-quoted attrs, negative bounds, vertical crowding yGap=7 vs yGap=8
        val boundaryXml = """
            <hierarchy rotation='0'>
              <node index='0' text='&; &#0; &#xD800; &#xDFFF; &#xFFFF; &#x10000; &#x10FFFF; &#x110000; &#x123456789; &unclosed' resource-id='id/ent' class='android.widget.TextView' clickable='true' enabled='true' bounds='[-10,0][190,100]' />
              <node index='1' text='vA' resource-id='id/v_a' class='android.widget.Button' clickable='true' enabled='true' bounds='[200,10][300,60]' />
              <node index='2' text='vB' resource-id='id/v_b' class='android.widget.Button' clickable='true' enabled='true' bounds='[200,67][300,120]' />
              <node index='3' text='vC' resource-id='id/v_c' class='android.widget.Button' clickable='true' enabled='true' bounds='[200,128][300,180]' />
              <node index='4' text='no_crowd_x' resource-id='id/v_d' class='android.widget.Button' clickable='true' enabled='true' bounds='[300,182][400,230]' />
              <node index='5' text='bad_bounds' resource-id='id/bad_b' class='android.widget.View' bounds='[0,0][10]' />
            </hierarchy>
        """.trimIndent()
        val parsed = UiAutomatorDumpParser.parseToAuditJson(boundaryXml, "BoundaryAct", 1.0f, 400, 800, 48)
        assertIs<UiAutomatorDumpParser.ParseResult.Success>(parsed)
        val obj = SafeJson.parseObjectOrNull(parsed.json)!!
        val views = SafeJson.arrayOrNull(obj["views"])!!.mapNotNull { SafeJson.objOrNull(it) }
        val entView = views.first { SafeJson.strOrNull(it["id"]) == "ent" }
        val decodedText = SafeJson.strOrNull(entView["text"])!!
        assertTrue(decodedText.contains("&;"))
        assertTrue(decodedText.contains("&#0;"))
        assertTrue(decodedText.contains("&#xD800;"))
        assertTrue(decodedText.contains("&#xDFFF;"))
        assertTrue(decodedText.contains("\uFFFF"))
        assertTrue(decodedText.contains("\uD800\uDC00"))
        assertTrue(decodedText.contains("\uDBFF\uDFFF"))
        assertTrue(decodedText.contains("&#x110000;"))
        assertTrue(decodedText.contains("&#x123456789;"))
        assertTrue(decodedText.contains("&unclosed"))
        assertEquals("-10", entView["bounds_dp"]!!.let { SafeJson.objOrNull(it)!!["left"]?.toString() })

        val defects = SafeJson.arrayOrNull(obj["defects"])!!.mapNotNull { SafeJson.objOrNull(it) }
        val crowdingDefects = defects.filter { SafeJson.strOrNull(it["type"]) == "sibling_crowding" }
        assertTrue(crowdingDefects.any { SafeJson.strOrNull(it["element_id"]) == "v_a" && SafeJson.strOrNull(it["related_element_id"]) == "v_b" })
        assertFalse(crowdingDefects.any { SafeJson.strOrNull(it["element_id"]) == "v_b" && SafeJson.strOrNull(it["related_element_id"]) == "v_c" })
        assertFalse(crowdingDefects.any { SafeJson.strOrNull(it["element_id"]) == "v_c" && SafeJson.strOrNull(it["related_element_id"]) == "v_d" })

        // Oversized (> 4MB), DOCTYPE, ENTITY, and unbalanced hierarchy failures
        val doctypeFail = UiAutomatorDumpParser.parseToAuditJson("<!DOCTYPE foo><hierarchy/>", "A", 1f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(doctypeFail)
        val entityFail = UiAutomatorDumpParser.parseToAuditJson("<!ENTITY bar><hierarchy/>", "A", 1f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(entityFail)
        val unclosedAttr = UiAutomatorDumpParser.parseToAuditJson("<hierarchy><node text=\"abc /></hierarchy>", "A", 1f, 400, 800)
        assertIs<UiAutomatorDumpParser.ParseResult.Failure>(unclosedAttr)
    }
}
