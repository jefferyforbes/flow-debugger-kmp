package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowPathGeneratorTest {

    private fun node(
        id: String,
        hash: String,
        elements: List<CrawlElement> = emptyList()
    ): CrawlStateNode = CrawlStateNode(
        id = id,
        hash = hash,
        activityName = "Screen_$id",
        screenWidthDp = 412,
        screenHeightDp = 892,
        density = 2.0f,
        interactiveElements = elements,
        touchTargetViolationsCount = elements.count { !it.passes48dp }
    )

    private fun element(
        id: String,
        className: String = "Button",
        leftDp: Int = 0,
        topDp: Int = 0,
        text: String? = null,
        contentDesc: String? = null,
        testTag: String? = null
    ): CrawlElement = CrawlElement(
        id = id,
        className = className,
        leftDp = leftDp,
        topDp = topDp,
        widthDp = 100,
        heightDp = 48,
        passes48dp = true,
        text = text,
        contentDesc = contentDesc,
        testTag = testTag
    )

    @Test
    fun `findShortestPath prefers forward edges skips cycles and self loops and handles root target`() {
        val graph = CrawlStateGraph(
            nodes = linkedMapOf(
                "h0" to node("state_0", "h0"),
                "h1" to node("state_1", "h1"),
                "h2" to node("state_2", "h2"),
                "h3" to node("state_3", "h3")
            ),
            transitions = listOf(
                CrawlTransition("h0", "h0", "tap", "self_loop"),
                CrawlTransition("h0", "h1", "tap", "to_1"),
                CrawlTransition("h1", "h0", "backtrack", "KEYCODE_BACK"),
                CrawlTransition("h1", "h2", "tap", "to_2"),
                CrawlTransition("h2", "h3", "scroll", "scroll_list"),
                CrawlTransition("h0", "h3", "tap", "shortcut_to_3")
            )
        )

        assertTrue(FlowPathGenerator.findShortestPath(CrawlStateGraph(), "h0").isEmpty())
        assertTrue(FlowPathGenerator.findShortestPath(graph, "h0").isEmpty())
        assertTrue(FlowPathGenerator.findShortestPath(graph, "missing").isEmpty())

        val toH3 = FlowPathGenerator.findShortestPath(graph, "h3")
        assertEquals(1, toH3.size)
        assertEquals("shortcut_to_3", toH3.first().targetElementId)

        val toH2 = FlowPathGenerator.findShortestPath(graph, "h2")
        assertEquals(listOf("to_1", "to_2"), toH2.map { it.targetElementId })
    }

    @Test
    fun `findShortestPath falls back to backtrack edges only when forward edges cannot reach target`() {
        val graph = CrawlStateGraph(
            nodes = linkedMapOf(
                "h0" to node("state_0", "h0"),
                "h1" to node("state_1", "h1"),
                "h2" to node("state_2", "h2")
            ),
            transitions = listOf(
                CrawlTransition("h0", "h1", "tap", "enter_1"),
                CrawlTransition("h1", "h2", "backtrack", "KEYCODE_BACK"),
                CrawlTransition("h1", "h2", "tap_failed", "broken_btn")
            )
        )

        val path = FlowPathGenerator.findShortestPath(graph, "h2")
        assertEquals(listOf("tap", "backtrack"), path.map { it.actionType })

        val manifest = FlowPathGenerator.generateManifestJson(graph, "com.example.app", "h2")
        assertEquals(2, manifest.stepCount)
        val rootObj = SafeJson.parseObjectOrNull(manifest.manifestJson)!!
        val steps = rootObj["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray
        assertEquals("route", SafeJson.strOrNull(steps[1].jsonObject["type"]))
        assertEquals("__back__", SafeJson.strOrNull(steps[1].jsonObject["target"]))
        assertNull(steps[1].jsonObject["selector"])
    }

    @Test
    fun `generateManifestJson emits FlowManifest v1 with single-field selector priority index disambiguation and terminal step`() {
        val sibling1 = element(id = "btn_dup", className = "ComposeSemanticsNode(Button)", topDp = 10, text = "Submit")
        val sibling2 = element(id = "btn_dup", className = "ComposeSemanticsNode(Button)", topDp = 80, text = "Submit")
        val tagElem = element(id = "id_tag", testTag = "tag_primary", contentDesc = "desc_ignored", text = "text_ignored")
        val descElem = element(id = "id_desc", contentDesc = "Open Cart", text = "Cart")
        val viewResElem = element(id = "btn_android", className = "android.widget.Button")
        val composeIdElem = element(id = "compose_item", className = "ComposeSemanticsNode(Box)")
        val classOnlyElem = element(id = "no-id", className = "CustomWidget")

        val graph = CrawlStateGraph(
            nodes = linkedMapOf(
                "h0" to node("state_0", "h0", listOf(tagElem, descElem)),
                "h1" to node("state_1", "h1", listOf(sibling1, sibling2, viewResElem, composeIdElem, classOnlyElem)),
                "h2" to node("state_2", "h2", listOf(viewResElem, composeIdElem, classOnlyElem))
            ),
            transitions = listOf(
                CrawlTransition("h0", "h1", "tap", "id_tag", targetElementKey = tagElem.uniqueKey()),
                CrawlTransition("h1", "h2", "input", "btn_dup", inputValue = "hello", targetElementKey = sibling2.uniqueKey())
            )
        )

        val terminalCrash = CrawlTransition("h2", "h2", "tap_failed", "btn_android", targetElementKey = viewResElem.uniqueKey())
        val payload = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "com.example.shop",
            targetStateHash = "h2",
            terminalStep = terminalCrash,
            options = FlowPathGenerator.ManifestOptions(flowId = "crash_1", flowName = "Crash Repro")
        )
        assertEquals(3, payload.stepCount)
        assertEquals(payload, payload.copy())
        assertNotEquals(payload, payload.copy(stepCount = 9))

        val root = SafeJson.parseObjectOrNull(payload.manifestJson)!!
        assertEquals(1, SafeJson.intOrNull(root["version"]))
        assertEquals("com.example.shop", SafeJson.strOrNull(root["app_id"]))
        val flow = root["flows"]!!.jsonArray[0].jsonObject
        assertEquals("crash_1", SafeJson.strOrNull(flow["id"]))
        val steps = flow["steps"]!!.jsonArray
        assertEquals(3, steps.size)

        // Step 1: test_tag priority over content_desc/text
        val step1 = steps[0].jsonObject
        assertEquals("Step_1_tap_id_tag", SafeJson.strOrNull(step1["name"]))
        assertEquals("tag_primary", SafeJson.strOrNull(step1["target"]))
        assertEquals(1, SafeJson.intOrNull(step1["delay_sec"]))
        assertEquals("tag_primary", SafeJson.strOrNull(step1["selector"]!!.jsonObject["test_tag"]))
        assertNull(step1["selector"]!!.jsonObject["text"])
        assertNull(step1["selector"]!!.jsonObject["index"])

        // Step 2: sibling2 disambiguated with index=1 and input_text
        val step2 = steps[1].jsonObject
        assertEquals("Step_2_input_btn_dup", SafeJson.strOrNull(step2["name"]))
        assertEquals("input", SafeJson.strOrNull(step2["type"]))
        assertEquals("hello", SafeJson.strOrNull(step2["input_text"]))
        assertEquals("Submit", SafeJson.strOrNull(step2["selector"]!!.jsonObject["text"]))
        assertEquals(1, SafeJson.intOrNull(step2["selector"]!!.jsonObject["index"]))

        // Step 3: terminal tap_failed normalized to tap + Android resource_id
        val step3 = steps[2].jsonObject
        assertEquals("Step_3_tap_btn_android", SafeJson.strOrNull(step3["name"]))
        assertEquals("tap", SafeJson.strOrNull(step3["type"]))
        assertEquals("btn_android", SafeJson.strOrNull(step3["selector"]!!.jsonObject["resource_id"]))

        // Verify index disambiguation across all remaining selector types (test_tag, resource_id, content_desc, class_name)
        val dupTag1 = element(id = "t1", testTag = "dup_tag", topDp = 10)
        val dupTag2 = element(id = "t2", testTag = "dup_tag", topDp = 60)
        val dupRes1 = element(id = "dup_res", className = "android.widget.Button", topDp = 110)
        val dupRes2 = element(id = "dup_res", className = "android.widget.Button", topDp = 160)
        val dupDesc1 = element(id = "d1", contentDesc = "dup_desc", topDp = 210)
        val dupDesc2 = element(id = "d2", contentDesc = "dup_desc", topDp = 260)
        val dupCls1 = element(id = "no-id", className = "WidgetA", topDp = 310)
        val dupCls2 = element(id = "no-id", className = "WidgetA", topDp = 360)
        val dupGraph = CrawlStateGraph(
            nodes = linkedMapOf(
                "r" to node("state_0", "r", listOf(dupTag1, dupTag2, dupRes1, dupRes2, dupDesc1, dupDesc2, dupCls1, dupCls2))
            )
        )
        for ((elem, expectedField) in listOf(dupTag2 to "test_tag", dupRes2 to "resource_id", dupDesc2 to "content_desc", dupCls2 to "class_name")) {
            val res = FlowPathGenerator.generateManifestJson(
                dupGraph,
                "com.example.shop",
                "r",
                terminalStep = CrawlTransition("r", "r", "tap", elem.id, targetElementKey = elem.uniqueKey())
            )
            val sel = SafeJson.parseObjectOrNull(res.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject["selector"]!!.jsonObject
            assertEquals(1, SafeJson.intOrNull(sel["index"]), "Expected index=1 for $expectedField")
            assertNotNull(sel[expectedField])
        }

        // Check content_desc, Compose id, class_name, and scroll/input_skipped normalization
        val auxGraph = CrawlStateGraph(
            nodes = linkedMapOf("a" to node("state_0", "a", listOf(descElem, composeIdElem, classOnlyElem))),
            transitions = emptyList()
        )
        val descPayload = FlowPathGenerator.generateManifestJson(
            auxGraph,
            "com.example.shop",
            "a",
            terminalStep = CrawlTransition("a", "a", "scroll_failed", "no-id", targetElementKey = classOnlyElem.uniqueKey())
        )
        val descStep = SafeJson.parseObjectOrNull(descPayload.manifestJson)!!["flows"]!!
            .jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject
        assertEquals("scroll", SafeJson.strOrNull(descStep["type"]))
        assertEquals("down", SafeJson.strOrNull(descStep["direction"]))
        assertEquals("CustomWidget", SafeJson.strOrNull(descStep["selector"]!!.jsonObject["class_name"]))

        val skippedInputWithVal = FlowPathGenerator.generateManifestJson(
            auxGraph,
            "com.example.shop",
            "a",
            terminalStep = CrawlTransition("a", "a", "input_skipped", "compose_item", inputValue = "abc")
        )
        val skippedStep = SafeJson.parseObjectOrNull(skippedInputWithVal.manifestJson)!!["flows"]!!
            .jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject
        assertEquals("input", SafeJson.strOrNull(skippedStep["type"]))
        assertEquals("abc", SafeJson.strOrNull(skippedStep["input_text"]))
        assertEquals("compose_item", SafeJson.strOrNull(skippedStep["selector"]!!.jsonObject["test_tag"]))

        val skippedInputNoVal = FlowPathGenerator.generateManifestJson(
            auxGraph,
            "com.example.shop",
            "a",
            terminalStep = CrawlTransition("a", "a", "input_skipped", "missing_elem", inputValue = null)
        )
        val skippedTap = SafeJson.parseObjectOrNull(skippedInputNoVal.manifestJson)!!["flows"]!!
            .jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject
        assertEquals("tap", SafeJson.strOrNull(skippedTap["type"]))
        assertNotNull(skippedTap["selector"]!!.jsonObject["test_tag"])
    }

    @Test
    fun `empty testTag falls back to id during duplicate sibling index disambiguation and rootStateHash scopes matrix BFS`() {
        val sib1 = element(id = "dup_id", testTag = "", className = "ComposeSemanticsNode", topDp = 10)
        val sib2 = element(id = "dup_id", testTag = "", className = "ComposeSemanticsNode", topDp = 80)
        val sib3 = element(id = "dup_id", testTag = "   ", className = "ComposeSemanticsNode", topDp = 150)

        val env0Root = node("state_0", "env0_root", listOf(element(id = "btn_env0", text = "Env0")))
        val env0Detail = node("state_1", "env0_detail", emptyList())
        val env1Root = node("state_2", "env1_root", listOf(element(id = "btn_open_detail", text = "Open Detail")))
        val env1Detail = node("state_3", "env1_detail", listOf(sib1, sib2, sib3))

        val graph = CrawlStateGraph(
            nodes = linkedMapOf(
                "env0_root" to env0Root,
                "env0_detail" to env0Detail,
                "env1_root" to env1Root,
                "env1_detail" to env1Detail
            ),
            transitions = listOf(
                CrawlTransition("env0_root", "env0_detail", "tap", "btn_env0"),
                CrawlTransition("env1_root", "env1_detail", "tap", "btn_open_detail")
            )
        )

        // Without rootStateHash, env1_detail is unreachable from env0_root; with rootStateHash="env1_root", full path + index=2 is emitted
        assertTrue(FlowPathGenerator.findShortestPath(graph, "env1_detail").isEmpty())
        val scopedPath = FlowPathGenerator.findShortestPath(graph, "env1_detail", rootStateHash = "env1_root")
        assertEquals(listOf("btn_open_detail"), scopedPath.map { it.targetElementId })

        val payload = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "com.example.shop",
            targetStateHash = "env1_detail",
            terminalStep = CrawlTransition("env1_detail", "env1_detail", "tap", sib3.id, targetElementKey = sib3.uniqueKey()),
            options = FlowPathGenerator.ManifestOptions(rootStateHash = "env1_root")
        )
        assertEquals(2, payload.stepCount)
        val steps = SafeJson.parseObjectOrNull(payload.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray
        assertEquals("btn_open_detail", SafeJson.strOrNull(steps[0].jsonObject["target"]))
        val dupSel = steps[1].jsonObject["selector"]!!.jsonObject
        assertEquals("dup_id", SafeJson.strOrNull(dupSel["test_tag"]))
        assertEquals(2, SafeJson.intOrNull(dupSel["index"]))

        // Unknown rootStateHash falls back to first graph node
        val fallbackPath = FlowPathGenerator.findShortestPath(graph, "env0_detail", rootStateHash = "missing_hash")
        assertEquals(listOf("btn_env0"), fallbackPath.map { it.targetElementId })
    }

    @Test
    fun `terminal failed tap on input element preserves input type and input text in generated manifest`() {
        val inputElem = element(id = "txt_query", className = "ComposeSemanticsNode(TextField)", testTag = "txt_query")
        val btnElem = element(id = "btn_plain", className = "Button", testTag = "btn_plain")
        val graph = CrawlStateGraph(
            nodes = linkedMapOf("h0" to node("state_0", "h0", listOf(inputElem, btnElem)))
        )

        val inputCrashPayload = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "devserver.app",
            targetStateHash = "h0",
            terminalStep = CrawlTransition(
                fromHash = "h0",
                toHash = "h0",
                actionType = AutonomousCrawlerEngine.ACTION_TAP_FAILED,
                targetElementId = "txt_query",
                inputValue = "FlowDebuggerTest",
                targetElementKey = inputElem.uniqueKey()
            )
        )
        val inputStep = SafeJson.parseObjectOrNull(inputCrashPayload.manifestJson)!!["flows"]!!
            .jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject
        assertEquals("input", SafeJson.strOrNull(inputStep["type"]))
        assertEquals("FlowDebuggerTest", SafeJson.strOrNull(inputStep["input_text"]))
        assertEquals("Step_1_input_txt_query", SafeJson.strOrNull(inputStep["name"]))

        val plainTapCrashPayload = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "devserver.app",
            targetStateHash = "h0",
            terminalStep = CrawlTransition(
                fromHash = "h0",
                toHash = "h0",
                actionType = AutonomousCrawlerEngine.ACTION_TAP_FAILED,
                targetElementId = "btn_plain",
                inputValue = null,
                targetElementKey = btnElem.uniqueKey()
            )
        )
        val tapStep = SafeJson.parseObjectOrNull(plainTapCrashPayload.manifestJson)!!["flows"]!!
            .jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject
        assertEquals("tap", SafeJson.strOrNull(tapStep["type"]))
        assertNull(tapStep["input_text"])
    }

    @Test
    fun `matchesSingleSelector and resolvePrimarySelector handle blank ids unknown ids and class name fallback`() {
        val unknownIdElem = element(id = "unknown", className = "android.widget.FrameLayout", testTag = "")
        val noIdElem = element(id = "no-id", className = "android.widget.LinearLayout", testTag = "")
        val textFirst = element(id = "btn_txt_1", className = "TextView", text = "Continue")
        val textSecond = element(id = "btn_txt_2", className = "TextView", text = "Continue")
        val descFirst = element(id = "btn_d1", className = "ImageView", contentDesc = "Close")
        val descSecond = element(id = "btn_d2", className = "ImageView", contentDesc = "Close")
        val resFirst = element(id = "res_id", className = "android.widget.Button")
        val resSecond = element(id = "res_id", className = "android.widget.Button", leftDp = 80)

        val graph = CrawlStateGraph(
            nodes = linkedMapOf(
                "h0" to node("state_0", "h0", listOf(unknownIdElem, noIdElem, textFirst, textSecond, descFirst, descSecond, resFirst, resSecond)),
                "h1" to node("state_1", "h1", emptyList())
            ),
            transitions = listOf(
                CrawlTransition("h0", "h1", "tap", "btn_txt_2", targetElementKey = textSecond.uniqueKey())
            )
        )

        val pText = FlowPathGenerator.generateManifestJson(graph, "com.example.app", "h1")
        val sText = SafeJson.parseObjectOrNull(pText.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject["selector"]!!.jsonObject
        assertEquals("Continue", SafeJson.strOrNull(sText["text"]))
        assertEquals(1, SafeJson.intOrNull(sText["index"]))

        val pClass = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "com.example.app",
            targetStateHash = "h0",
            terminalStep = CrawlTransition("h0", "h0", "tap", "unknown", targetElementKey = unknownIdElem.uniqueKey())
        )
        val sClass = SafeJson.parseObjectOrNull(pClass.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject["selector"]!!.jsonObject
        assertEquals("android.widget.FrameLayout", SafeJson.strOrNull(sClass["class_name"]))

        val pNoId = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "com.example.app",
            targetStateHash = "h0",
            terminalStep = CrawlTransition("h0", "h0", "tap", "no-id", targetElementKey = noIdElem.uniqueKey())
        )
        val sNoId = SafeJson.parseObjectOrNull(pNoId.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject["selector"]!!.jsonObject
        assertEquals("android.widget.LinearLayout", SafeJson.strOrNull(sNoId["class_name"]))

        val pDesc = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "com.example.app",
            targetStateHash = "h0",
            terminalStep = CrawlTransition("h0", "h0", "tap", "btn_d2", targetElementKey = descSecond.uniqueKey())
        )
        val sDesc = SafeJson.parseObjectOrNull(pDesc.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject["selector"]!!.jsonObject
        assertEquals("Close", SafeJson.strOrNull(sDesc["content_desc"]))
        assertEquals(1, SafeJson.intOrNull(sDesc["index"]))

        val pRes = FlowPathGenerator.generateManifestJson(
            graph = graph,
            targetPackage = "com.example.app",
            targetStateHash = "h0",
            terminalStep = CrawlTransition("h0", "h0", "tap", "res_id", targetElementKey = resSecond.uniqueKey())
        )
        val sRes = SafeJson.parseObjectOrNull(pRes.manifestJson)!!["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray[0].jsonObject["selector"]!!.jsonObject
        assertEquals("res_id", SafeJson.strOrNull(sRes["resource_id"]))
        assertEquals(1, SafeJson.intOrNull(sRes["index"]))
    }
}
