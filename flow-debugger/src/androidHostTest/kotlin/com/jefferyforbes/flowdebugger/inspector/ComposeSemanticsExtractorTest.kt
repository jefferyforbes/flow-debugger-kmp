package com.jefferyforbes.flowdebugger.inspector

import android.view.View
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeComposeHostView
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeCustomEntry
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeKeyToString
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeKeyWithField
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeOwner
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeRect
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeSemanticsNode
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.util.IdentityHashMap
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test

class ComposeSemanticsExtractorTest {

    @After
    fun tearDown() {
        ReflectionMemberCache.clear()
    }

    @Test
    fun `extractSemanticsProperties handles Map Entry custom getter entries and key prefix stripping`() {
        val customIterable = listOf<Any?>(
            null,
            FakeCustomEntry(FakeKeyWithField("SemanticsPropertyKey: Text"), listOf("Hello")),
            FakeCustomEntry(FakeKeyToString("SemanticsPropertyKey:   Role "), "Button")
        )
        val parsed = ComposeSemanticsExtractor.extractSemanticsProperties(customIterable)
        assertThat(parsed["Text"]).isEqualTo(listOf("Hello"))
        assertThat(parsed["Role"]).isEqualTo("Button")
        assertThat(ComposeSemanticsExtractor.extractSemanticsProperties("not_iterable")).isEmpty()
    }

    @Test
    fun `extractComposeNodes enforces exclusion redaction clipping breadcrumbs descendant labels and window space`() {
        assertThat(
            ComposeSemanticsExtractor.extractComposeNodes(mockk<View>(relaxed = true), intArrayOf(0, 0))
        ).isEmpty()

        val labelChildA = FakeSemanticsNode(20, mapOf("Text" to listOf("Confirm")))
        val labelChildB = FakeSemanticsNode(21, mapOf("ContentDescription" to listOf("Order")))
        val barrierChild = FakeSemanticsNode(22, mapOf("OnClick" to true, "Text" to listOf("ShouldStop")))
        val cyclicChild = FakeSemanticsNode(23, mapOf("Text" to listOf("Loop")))
        val btnNoDirectLabel = FakeSemanticsNode(
            nodeId = 10,
            nodeConfig = mapOf("OnClick" to true),
            rootBounds = FakeRect(10f, 10f, 110f, 60f),
            touchBounds = FakeRect(10f, 10f, 40f, 30f),
            replacedChildren = listOf(labelChildA, labelChildB, barrierChild, cyclicChild)
        )

        val passwordNode = FakeSemanticsNode(
            nodeId = 11,
            nodeConfig = mapOf("Password" to true, "SetText" to true, "EditableText" to "hunter2", "ContentDescription" to "PIN"),
            rootBounds = FakeRect(0f, 0f, 220f, 50f)
        )

        val hiddenNode = FakeSemanticsNode(12, mapOf("InvisibleToUser" to true, "OnClick" to true))
        val debuggerNode = FakeSemanticsNode(13, mapOf("TestTag" to "flow_debugger_pull_tab", "OnClick" to true))
        val nonEditableOverride = FakeSemanticsNode(
            nodeId = 14,
            nodeConfig = mapOf("IsEditable" to false, "SetText" to true, "TestTag" to "readonly_chip"),
            rootBounds = null,
            windowBounds = FakeRect(30f, 40f, 130f, 90f)
        )

        val scrollChildOut = FakeSemanticsNode(
            nodeId = 15,
            nodeConfig = mapOf("TestTag" to "scroll_child", "OnClick" to true),
            rootBounds = FakeRect(0f, 400f, 100f, 500f)
        )
        val scrollContainer = FakeSemanticsNode(
            nodeId = 16,
            nodeConfig = mapOf("ScrollBy" to true),
            rootBounds = FakeRect(0f, 0f, 200f, 200f),
            nodeChildren = listOf(scrollChildOut)
        )

        var deep = FakeSemanticsNode(
            nodeId = 30,
            nodeConfig = mapOf("TestTag" to "deep_leaf", "OnClick" to true),
            rootBounds = FakeRect(0f, 0f, 50f, 50f)
        )
        for (lvl in 7 downTo 1) {
            deep = FakeSemanticsNode(
                nodeId = 30 + lvl,
                nodeConfig = mapOf("TestTag" to "Hop$lvl"),
                rootBounds = FakeRect(0f, 0f, 200f, 200f),
                nodeChildren = listOf(deep)
            )
        }

        val rootNode = FakeSemanticsNode(
            nodeId = 1,
            nodeChildren = listOf(btnNoDirectLabel, passwordNode, hiddenNode, debuggerNode, nonEditableOverride, scrollContainer, deep)
        )
        val owner = FakeOwner(rootNode)
        val host = spyk(FakeComposeHostView(owner))
        every { host.width } returns 200
        every { host.height } returns 200
        every { host.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 20
            arr[1] = 10
        }
        val seenOwners = IdentityHashMap<Any, Boolean>()

        val nodes = ComposeSemanticsExtractor.extractComposeNodes(
            view = host,
            rootLocation = intArrayOf(5, 5),
            seenOwners = seenOwners,
            windowOffsetX = 100f,
            windowOffsetY = 200f
        )

        assertThat(ComposeSemanticsExtractor.extractComposeNodes(host, intArrayOf(5, 5), seenOwners)).isEmpty()
        assertThat(nodes.map { it.id }).doesNotContain("flow_debugger_pull_tab")

        val btnSnap = nodes.first { it.parentNodeId == 1 && it.touchWidthPx == 30f }
        assertThat(btnSnap.id).contains("Confirm").contains("Order").contains("Loop").doesNotContain("ShouldStop")
        assertThat(btnSnap.leftPx).isEqualTo(125f)

        val pwSnap = nodes.first { it.id == "password_field_11" }
        assertThat(pwSnap.text).isEqualTo("[REDACTED]")
        assertThat(pwSnap.contentDesc).isEqualTo("[REDACTED]")
        assertThat(pwSnap.isEditable).isTrue()
        assertThat(pwSnap.isClipped).isTrue()

        val readonlySnap = nodes.first { it.id == "readonly_chip" }
        assertThat(readonlySnap.isEditable).isFalse()
        assertThat(readonlySnap.leftPx).isEqualTo(125f)

        val scrollSnap = nodes.first { it.id == "scroll_child" }
        assertThat(scrollSnap.insideScrollable).isTrue()
        assertThat(scrollSnap.isClipped).isFalse()

        val deepLeaf = nodes.first { it.id == "deep_leaf" }
        assertThat(deepLeaf.nodePath).isEqualTo("Hop3 > Hop4 > Hop5 > Hop6 > Hop7 > deep_leaf")
        assertThat(deepLeaf.exitOrder).isGreaterThan(deepLeaf.entryOrder)
    }

    @Test
    fun `extractComposeNodes tests 4-edge clip tolerances zero-sized host views Role-ScrollBy breadcrumbs and long label cap`() {
        // Parent clips child container via intersectRects and 4-edge checks
        val clipToleranceExact = FakeSemanticsNode(
            nodeId = 101,
            nodeConfig = mapOf("TestTag" to "tol_ok", "OnClick" to true),
            rootBounds = FakeRect(-2f, -2f, 102f, 102f)
        )
        val clipLeft = FakeSemanticsNode(
            nodeId = 102,
            nodeConfig = mapOf("TestTag" to "clip_left", "OnClick" to true),
            rootBounds = FakeRect(-3f, 5f, 50f, 50f)
        )
        val clipTop = FakeSemanticsNode(
            nodeId = 103,
            nodeConfig = mapOf("TestTag" to "clip_top", "OnClick" to true),
            rootBounds = FakeRect(5f, -3f, 50f, 50f)
        )
        val clipRight = FakeSemanticsNode(
            nodeId = 104,
            nodeConfig = mapOf("TestTag" to "clip_right", "OnClick" to true),
            rootBounds = FakeRect(50f, 5f, 103f, 50f)
        )
        val clipBottom = FakeSemanticsNode(
            nodeId = 105,
            nodeConfig = mapOf("TestTag" to "clip_bottom", "OnClick" to true),
            rootBounds = FakeRect(5f, 50f, 50f, 103f)
        )
        val explicitClip = FakeSemanticsNode(
            nodeId = 106,
            nodeConfig = mapOf("TestTag" to "explicit_clip", "IsClipped" to true),
            rootBounds = FakeRect(10f, 10f, 40f, 40f)
        )
        val clipInnerBox = FakeSemanticsNode(
            nodeId = 100,
            nodeConfig = mapOf("Role" to "Tab", "IsClipped" to true),
            rootBounds = FakeRect(0f, 0f, 100f, 100f),
            nodeChildren = listOf(clipToleranceExact, clipLeft, clipTop, clipRight, clipBottom, explicitClip)
        )
        val scrollWrapper = FakeSemanticsNode(
            nodeId = 107,
            nodeConfig = mapOf("ScrollBy" to true),
            rootBounds = FakeRect(0f, 0f, 100f, 100f),
            nodeChildren = listOf(
                FakeSemanticsNode(108, mapOf("TestTag" to "scroll_inner_btn", "OnClick" to true), rootBounds = FakeRect(-50f, 0f, 50f, 50f))
            )
        )

        val longWord = "LongLabelChunk".repeat(12)
        val cappedParentBtn = FakeSemanticsNode(
            nodeId = 109,
            nodeConfig = mapOf("OnClick" to true),
            rootBounds = FakeRect(10f, 10f, 80f, 60f),
            nodeChildren = listOf(FakeSemanticsNode(110, mapOf("Text" to listOf("   ", longWord, "Tail"))))
        )

        val owner = FakeOwner(
            FakeSemanticsNode(1, nodeChildren = listOf(clipInnerBox, scrollWrapper, cappedParentBtn))
        )
        val host = spyk(FakeComposeHostView(owner))
        every { host.width } returns 200
        every { host.height } returns 200
        every { host.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        val out = ComposeSemanticsExtractor.extractComposeNodes(host, intArrayOf(0, 0))
        assertThat(out.first { it.id == "tol_ok" }.isClipped).isFalse()
        assertThat(out.first { it.id == "clip_left" }.isClipped).isTrue()
        assertThat(out.first { it.id == "clip_top" }.isClipped).isTrue()
        assertThat(out.first { it.id == "clip_right" }.isClipped).isTrue()
        assertThat(out.first { it.id == "clip_bottom" }.isClipped).isTrue()
        assertThat(out.first { it.id == "explicit_clip" }.isClipped).isTrue()
        assertThat(out.first { it.id == "scroll_inner_btn" }.nodePath).isEqualTo("Scrollable > scroll_inner_btn")
        assertThat(out.first { it.id == "clip_left" }.nodePath).isEqualTo("Tab > clip_left")

        val longBtn = out.first { it.parentNodeId == 1 && it.id.startsWith("LongLabel") }
        assertThat(longBtn.id.length).isLessThanOrEqualTo(128)

        // Zero-width view produces null resolveViewBoundsInWindow -> tol_ok not clipped by host bounds
        val zeroWidthHost = spyk(FakeComposeHostView(FakeOwner(FakeSemanticsNode(1, nodeChildren = listOf(clipLeft)))))
        every { zeroWidthHost.width } returns 0
        every { zeroWidthHost.height } returns 200
        val outZero = ComposeSemanticsExtractor.extractComposeNodes(zeroWidthHost, intArrayOf(0, 0))
        assertThat(outZero.first { it.id == "clip_left" }.isClipped).isFalse()

        // Duplicate raw nodeId skipped on second sibling, and > 32 descendant label children bounded cleanly
        val labelKids = (0 until 36).map { i -> FakeSemanticsNode(500 + i, mapOf("Text" to listOf("W$i"))) }
        val dupA = FakeSemanticsNode(900, mapOf("TestTag" to "first_900", "OnClick" to true), rootBounds = FakeRect(0f, 0f, 60f, 60f))
        val dupB = FakeSemanticsNode(900, mapOf("TestTag" to "second_900", "OnClick" to true), rootBounds = FakeRect(0f, 0f, 60f, 60f))
        val manyKidsBtn = FakeSemanticsNode(901, mapOf("OnClick" to true), rootBounds = FakeRect(0f, 70f, 80f, 120f), nodeChildren = labelKids)
        val dedupHost = spyk(FakeComposeHostView(FakeOwner(FakeSemanticsNode(1, nodeChildren = listOf(dupA, dupB, manyKidsBtn)))))
        every { dedupHost.width } returns 200
        every { dedupHost.height } returns 200
        val dedupOut = ComposeSemanticsExtractor.extractComposeNodes(dedupHost, intArrayOf(0, 0))
        assertThat(dedupOut.map { it.id }).contains("first_900").doesNotContain("second_900")
        assertThat(dedupOut.first { it.id.startsWith("W0") }.id).doesNotContain("W35")
    }
}
