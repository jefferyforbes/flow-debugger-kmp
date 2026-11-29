package com.jefferyforbes.flowdebugger.fixtures

/** Shared Compose semantics reflection test fixtures for host unit tests. */
object ComposeSemanticsFixtures {
    class FakeKeyWithField(@JvmField val name: String)

    class FakeKeyToString(private val text: String) {
        override fun toString(): String = text
    }

    class FakeCustomEntry(
        private val entryKey: Any,
        private val entryValue: Any?
    ) {
        @Suppress("unused")
        fun getKey(): Any = entryKey

        @Suppress("unused")
        fun getValue(): Any? = entryValue
    }

    class FakeRect(
        private val l: Float,
        private val t: Float,
        private val r: Float,
        private val b: Float
    ) {
        @Suppress("unused")
        fun getLeft(): Float = l

        @Suppress("unused")
        fun getTop(): Float = t

        @Suppress("unused")
        fun getRight(): Float = r

        @Suppress("unused")
        fun getBottom(): Float = b
    }

    class FakeSemanticsNode(
        private val nodeId: Int,
        private val nodeConfig: Map<Any, Any?> = emptyMap(),
        private val rootBounds: FakeRect? = FakeRect(0f, 0f, 100f, 100f),
        private val windowBounds: FakeRect? = null,
        private val touchBounds: FakeRect? = null,
        private val nodeChildren: List<FakeSemanticsNode> = emptyList(),
        private val replacedChildren: List<FakeSemanticsNode>? = null
    ) {
        @Suppress("unused")
        fun getId(): Int = nodeId

        @Suppress("unused")
        fun getConfig(): Any = nodeConfig.entries

        @Suppress("unused")
        fun getBoundsInRoot(): Any? = rootBounds

        @Suppress("unused")
        fun getBoundsInWindow(): Any? = windowBounds

        @Suppress("unused")
        fun getTouchBoundsInRoot(): Any? = touchBounds

        @Suppress("unused")
        fun getChildren(): List<FakeSemanticsNode> = nodeChildren

        @Suppress("unused")
        fun getReplacedChildren(): List<FakeSemanticsNode>? = replacedChildren
    }

    class FakeOwner(private val root: FakeSemanticsNode) {
        @Suppress("unused")
        fun getUnmergedRootSemanticsNode(): Any = root
    }

    class FakeComposeHostView(
        private val owner: Any
    ) : FakeComposeBaseView(null) {
        @Suppress("unused")
        fun getSemanticsOwner(): Any = owner
    }
}
