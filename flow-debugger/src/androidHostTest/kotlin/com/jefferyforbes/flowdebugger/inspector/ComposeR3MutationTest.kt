package com.jefferyforbes.flowdebugger.inspector

import android.view.View
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeComposeHostView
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

class ComposeR3MutationTest {

    @After
    fun tearDown() {
        ReflectionMemberCache.clear()
    }

    @Test
    fun `ComposeSemanticsExtractor handles null owners, duplicate seenOwners, hidden nodes, password barriers, and label budget`() {
        // Non-Compose view returns empty
        val plainView = mockk<View>(relaxed = true)
        assertThat(ComposeSemanticsExtractor.extractComposeNodes(plainView, intArrayOf(0, 0))).isEmpty()

        // Host with non-owner returns empty
        val nullOwnerHost = spyk(FakeComposeHostView(Any()))
        assertThat(ComposeSemanticsExtractor.extractComposeNodes(nullOwnerHost, intArrayOf(0, 0))).isEmpty()

        // Duplicate seenOwners skips re-extraction
        val hideA11yNode = FakeSemanticsNode(10, mapOf("TestTag" to "hide_a11y_btn", "HideFromAccessibility" to Unit, "OnClick" to true), rootBounds = FakeRect(0f, 0f, 50f, 50f))
        val invisNode = FakeSemanticsNode(11, mapOf("TestTag" to "invis_btn", "InvisibleToUser" to Unit, "OnClick" to true), rootBounds = FakeRect(0f, 60f, 50f, 110f))
        val pwNode = FakeSemanticsNode(
            12,
            mapOf("TestTag" to "pw_field", "Password" to Unit, "Text" to "secret123", "ContentDescription" to listOf("pw desc")),
            rootBounds = FakeRect(0f, 120f, 100f, 170f)
        )
        val barrierChild = FakeSemanticsNode(13, mapOf("Text" to "inner_secret", "Password" to Unit))
        val parentBtn = FakeSemanticsNode(
            14,
            mapOf("OnClick" to true),
            rootBounds = FakeRect(0f, 180f, 100f, 230f),
            nodeChildren = listOf(barrierChild)
        )
        // Non-overlapping clipped child inside IsClipped container
        val disjointChild = FakeSemanticsNode(15, mapOf("TestTag" to "disjoint", "Text" to "Far"), rootBounds = FakeRect(150f, 150f, 190f, 190f))
        val clipParent = FakeSemanticsNode(
            16,
            mapOf("IsClipped" to true),
            rootBounds = FakeRect(0f, 0f, 100f, 100f),
            nodeChildren = listOf(disjointChild)
        )
        // Deep nested descendant label (> MAX_LABEL_DEPTH)
        var deepNode = FakeSemanticsNode(50, mapOf("Text" to "TooDeep"))
        for (d in 49 downTo 40) {
            deepNode = FakeSemanticsNode(d, emptyMap(), nodeChildren = listOf(deepNode))
        }
        val shallowBtn = FakeSemanticsNode(17, mapOf("OnClick" to true), rootBounds = FakeRect(10f, 10f, 60f, 60f), nodeChildren = listOf(deepNode))

        val owner = FakeOwner(FakeSemanticsNode(1, nodeChildren = listOf(hideA11yNode, invisNode, pwNode, parentBtn, clipParent, shallowBtn)))
        val host = spyk(FakeComposeHostView(owner))
        every { host.width } returns 200
        every { host.height } returns 300
        every { host.getLocationInWindow(any()) } answers {
            firstArg<IntArray>().also { it[0] = 0; it[1] = 0 }
        }

        val seen = IdentityHashMap<Any, Boolean>()
        val firstPass = ComposeSemanticsExtractor.extractComposeNodes(host, intArrayOf(0, 0), seenOwners = seen)
        assertThat(ComposeSemanticsExtractor.extractComposeNodes(host, intArrayOf(0, 0), seenOwners = seen)).isEmpty()

        val ids = firstPass.map { it.id }.toSet()
        assertThat(ids).doesNotContain("invis_btn")
        assertThat(ids).contains("pw_field", "compose_node_14", "disjoint", "compose_node_17")

        val pwSnap = firstPass.first { it.id == "pw_field" }
        assertThat(pwSnap.text).isEqualTo("[REDACTED]")
        assertThat(pwSnap.contentDesc).isEqualTo("[REDACTED]")

        val parentSnap = firstPass.first { it.id == "compose_node_14" }
        assertThat(parentSnap.text).isNull()

        val disjointSnap = firstPass.first { it.id == "disjoint" }
        assertThat(disjointSnap.isClipped).isTrue()

        val shallowSnap = firstPass.first { it.id == "compose_node_17" }
        assertThat(shallowSnap.text).isNull()
    }
}
