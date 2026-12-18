package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import kotlin.time.TimeSource

/**
 * Pure Compose Multiplatform UI action executor supporting [StepType.TAP], [StepType.INPUT],
 * [StepType.SCROLL], [StepType.WAIT_FOR], and [StepType.ASSERT] over [SemanticsOwner] trees.
 */
internal object ComposeUiActionExecutor {

    private const val DEFAULT_SCROLL_PX = 400f
    private const val MAX_COLLECTED_NODES = 2048
    internal const val DEFAULT_WAIT_TIMEOUT_MS = 5_000L
    internal const val MAX_WAIT_TIMEOUT_MS = 30_000L
    internal const val WAIT_POLL_MS = 50L
    private val SUPPORTED_ACTIONS: List<SemanticsPropertyKey<*>> = listOf(
        SemanticsActions.ScrollBy,
        SemanticsActions.Dismiss,
        SemanticsActions.OnClick,
        SemanticsActions.OnLongClick,
        SemanticsActions.SetText,
        SemanticsActions.InsertTextAtCursor
    )

    private data class IndexedComposeNode(
        val node: SemanticsNode,
        val id: String,
        val className: String,
        val testTag: String?,
        val contentDesc: String?,
        val text: String?
    )

    fun execute(
        owners: List<SemanticsOwner>,
        step: FlowStep,
        capabilities: PlatformCapabilities
    ): PlatformDispatchOutcome {
        val nodes = collectIndexedNodes(owners)
        return when (step.type) {
            StepType.TAP -> executeTap(nodes, step)
            StepType.LONG_PRESS -> executeLongPress(nodes, step)
            StepType.INPUT -> executeInput(nodes, step)
            StepType.SCROLL -> executeScroll(nodes, step)
            StepType.SWIPE -> executeSwipe(nodes, step)
            StepType.BACK -> executeBack(nodes)
            StepType.DISMISS_KEYBOARD -> PlatformDispatchOutcome.Unsupported(
                stepType = StepType.DISMISS_KEYBOARD,
                capabilities = capabilities,
                reason = "ComposeUiActionExecutor cannot dismiss a system soft keyboard on ${capabilities.platformName}"
            )
            StepType.WAIT_FOR, StepType.ASSERT -> evaluateAssertion(nodes, step, step.type)
            else -> PlatformDispatchOutcome.Unsupported(
                stepType = step.type,
                capabilities = capabilities,
                reason = "ComposeUiActionExecutor does not handle ${step.type}"
            )
        }
    }

    internal fun pollWaitFor(
        step: FlowStep,
        platformName: String,
        isOnUiThread: () -> Boolean,
        probeOnce: () -> PlatformDispatchOutcome,
        sleepMs: (Long) -> Unit
    ): PlatformDispatchOutcome {
        if (isOnUiThread()) {
            val singleProbe = probeOnce()
            if (singleProbe == PlatformDispatchOutcome.Dispatched) return singleProbe
            return PlatformDispatchOutcome.Failed(
                StepType.WAIT_FOR,
                "WAIT_FOR polling cannot block the $platformName UI thread for '${describeSelector(step)}'"
            )
        }
        val timeout = (step.timeoutMs ?: DEFAULT_WAIT_TIMEOUT_MS).coerceIn(WAIT_POLL_MS, MAX_WAIT_TIMEOUT_MS)
        val mark = TimeSource.Monotonic.markNow()
        while (true) {
            val outcome = probeOnce()
            if (outcome == PlatformDispatchOutcome.Dispatched || mark.elapsedNow().inWholeMilliseconds >= timeout) {
                return outcome
            }
            sleepMs(WAIT_POLL_MS)
        }
    }

    private fun evaluateAssertion(
        nodes: List<IndexedComposeNode>,
        step: FlowStep,
        outcomeType: StepType
    ): PlatformDispatchOutcome {
        val wantVisible = step.expectedVisible ?: true
        val match = findMatchingNode(nodes, step)
        if (!wantVisible) {
            return if (match == null) {
                PlatformDispatchOutcome.Dispatched
            } else {
                PlatformDispatchOutcome.Failed(
                    outcomeType,
                    "Expected element '${describeSelector(step)}' to be absent"
                )
            }
        }
        if (match == null) {
            return PlatformDispatchOutcome.Failed(
                outcomeType,
                "Element '${describeSelector(step)}' not found"
            )
        }
        return verifyMatchedText(match, step, outcomeType)
    }

    private fun verifyMatchedText(
        match: IndexedComposeNode,
        step: FlowStep,
        outcomeType: StepType
    ): PlatformDispatchOutcome {
        val expectedText = step.expectedText ?: return PlatformDispatchOutcome.Dispatched
        val actualText = match.text ?: match.contentDesc ?: ""
        val exact = step.selector?.exactText != false
        val matches = if (exact) actualText == expectedText else actualText.contains(expectedText)
        return if (matches) {
            PlatformDispatchOutcome.Dispatched
        } else {
            PlatformDispatchOutcome.Failed(
                outcomeType,
                "Expected text '$expectedText' on '${match.id}', found '$actualText'"
            )
        }
    }

    private fun executeTap(nodes: List<IndexedComposeNode>, step: FlowStep): PlatformDispatchOutcome {
        val target = findMatchingNode(nodes, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.TAP, "TAP target '${describeSelector(step)}' not found")
        if (SemanticsProperties.Disabled in target.node.config) {
            return PlatformDispatchOutcome.Failed(StepType.TAP, "TAP target '${target.id}' is disabled")
        }
        val onClick = target.node.config.getOrNull(SemanticsActions.OnClick)?.action
        if (onClick != null) {
            return if (onClick.invoke()) {
                PlatformDispatchOutcome.Dispatched
            } else {
                PlatformDispatchOutcome.Failed(StepType.TAP, "TAP action on '${target.id}' returned false")
            }
        }
        return PlatformDispatchOutcome.Failed(
            StepType.TAP,
            "Target '${target.id}' does not expose an OnClick semantics action"
        )
    }

    private fun executeInput(nodes: List<IndexedComposeNode>, step: FlowStep): PlatformDispatchOutcome {
        val target = findMatchingNode(nodes, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.INPUT, "INPUT target '${describeSelector(step)}' not found")
        if (SemanticsProperties.Disabled in target.node.config) {
            return PlatformDispatchOutcome.Failed(StepType.INPUT, "INPUT target '${target.id}' is disabled")
        }
        val text = step.inputText ?: step.extras["text"] ?: ""
        val setText = target.node.config.getOrNull(SemanticsActions.SetText)?.action
        if (setText != null && setText.invoke(AnnotatedString(text))) {
            return PlatformDispatchOutcome.Dispatched
        }
        val insertText = target.node.config.getOrNull(SemanticsActions.InsertTextAtCursor)?.action
        if (insertText != null && insertText.invoke(AnnotatedString(text))) {
            return PlatformDispatchOutcome.Dispatched
        }
        return PlatformDispatchOutcome.Failed(StepType.INPUT, "Target '${target.id}' does not accept text input")
    }

    private fun executeScroll(nodes: List<IndexedComposeNode>, step: FlowStep): PlatformDispatchOutcome {
        val target = if (step.selector != null || step.target.isNotBlank()) {
            findMatchingNode(nodes, step)
        } else {
            nodes.firstOrNull { SemanticsActions.ScrollBy in it.node.config }
        } ?: return PlatformDispatchOutcome.Failed(StepType.SCROLL, "SCROLL target '${describeSelector(step)}' not found")

        val scrollBy = target.node.config.getOrNull(SemanticsActions.ScrollBy)?.action
            ?: return PlatformDispatchOutcome.Failed(StepType.SCROLL, "Target '${target.id}' is not scrollable")
        val (dx, dy) = resolveScrollDelta(step.direction)
        return if (scrollBy.invoke(dx, dy)) {
            PlatformDispatchOutcome.Dispatched
        } else {
            PlatformDispatchOutcome.Failed(StepType.SCROLL, "ScrollBy on '${target.id}' was not consumed")
        }
    }

    private fun executeLongPress(nodes: List<IndexedComposeNode>, step: FlowStep): PlatformDispatchOutcome {
        val target = findMatchingNode(nodes, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "LONG_PRESS target '${describeSelector(step)}' not found")
        if (SemanticsProperties.Disabled in target.node.config) {
            return PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "LONG_PRESS target '${target.id}' is disabled")
        }
        val onLongClick = target.node.config.getOrNull(SemanticsActions.OnLongClick)?.action
            ?: return PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "Target '${target.id}' does not expose OnLongClick")
        return if (onLongClick.invoke()) {
            PlatformDispatchOutcome.Dispatched
        } else {
            PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "OnLongClick on '${target.id}' returned false")
        }
    }

    private fun executeSwipe(nodes: List<IndexedComposeNode>, step: FlowStep): PlatformDispatchOutcome {
        val target = if (step.selector != null || step.target.isNotBlank()) {
            findMatchingNode(nodes, step)
        } else {
            nodes.firstOrNull { SemanticsActions.ScrollBy in it.node.config }
        } ?: return PlatformDispatchOutcome.Failed(StepType.SWIPE, "SWIPE target '${describeSelector(step)}' not found")

        val scrollBy = target.node.config.getOrNull(SemanticsActions.ScrollBy)?.action
            ?: return PlatformDispatchOutcome.Failed(StepType.SWIPE, "Target '${target.id}' is not swipeable")
        val fraction = (step.swipeDistanceFraction ?: 0.7f).coerceIn(0.1f, 0.95f)
        val scale = (fraction / 0.5f).coerceIn(0.2f, 2.0f)
        val (dx, dy) = resolveScrollDelta(step.direction)
        return if (scrollBy.invoke(dx * scale, dy * scale)) {
            PlatformDispatchOutcome.Dispatched
        } else {
            PlatformDispatchOutcome.Failed(StepType.SWIPE, "Swipe on '${target.id}' was not consumed")
        }
    }

    private fun executeBack(nodes: List<IndexedComposeNode>): PlatformDispatchOutcome {
        val dismissible = nodes.lastOrNull { SemanticsActions.Dismiss in it.node.config }
            ?: return PlatformDispatchOutcome.Failed(
                StepType.BACK,
                "BACK failed: no dismissible Compose semantics node found"
            )
        val dismiss = dismissible.node.config.getOrNull(SemanticsActions.Dismiss)?.action
            ?: return PlatformDispatchOutcome.Failed(
                StepType.BACK,
                "BACK failed: target '${dismissible.id}' does not expose Dismiss action"
            )
        return if (dismiss.invoke()) {
            PlatformDispatchOutcome.Dispatched
        } else {
            PlatformDispatchOutcome.Failed(StepType.BACK, "Dismiss on '${dismissible.id}' returned false")
        }
    }

    private fun resolveScrollDelta(direction: String?): Pair<Float, Float> = when (direction?.trim()?.lowercase()) {
        "up" -> 0f to -DEFAULT_SCROLL_PX
        "left" -> -DEFAULT_SCROLL_PX to 0f
        "right" -> DEFAULT_SCROLL_PX to 0f
        else -> 0f to DEFAULT_SCROLL_PX
    }

    private fun findMatchingNode(nodes: List<IndexedComposeNode>, step: FlowStep): IndexedComposeNode? {
        val selector = step.selector ?: UiSelector(
            testTag = step.target.takeIf { it.isNotBlank() },
            resourceId = step.target.takeIf { it.isNotBlank() },
            text = step.target.takeIf { it.isNotBlank() },
            contentDesc = step.target.takeIf { it.isNotBlank() }
        )
        val allowAnyField = step.selector == null
        val matches = nodes.filter { matchesSelector(it, selector, allowAnyField) }
        return matches.getOrNull(selector.index.coerceAtLeast(0))
    }

    private fun matchesSelector(
        item: IndexedComposeNode,
        selector: UiSelector,
        allowAnyField: Boolean
    ): Boolean {
        if (allowAnyField) {
            val token = selector.text ?: return false
            return matchString(item.testTag, token, exact = true) ||
                matchString(item.id, token, exact = true) ||
                matchString(item.text, token, exact = true) ||
                matchString(item.contentDesc, token, exact = true)
        }
        return checkField(item.testTag, selector.testTag, exact = true) &&
            checkField(item.id, selector.resourceId, exact = true) &&
            checkField(item.contentDesc, selector.contentDesc, exact = selector.exactText) &&
            checkField(item.text, selector.text, exact = selector.exactText) &&
            checkField(item.className, selector.className, exact = false)
    }

    private fun checkField(actual: String?, expected: String?, exact: Boolean): Boolean {
        if (expected == null) return true
        return matchString(actual, expected, exact)
    }

    private fun matchString(actual: String?, expected: String, exact: Boolean): Boolean {
        if (actual == null) return false
        return if (exact) actual == expected else actual.contains(expected)
    }

    private fun collectIndexedNodes(owners: List<SemanticsOwner>): List<IndexedComposeNode> {
        val out = ArrayList<IndexedComposeNode>()
        val seenIds = HashSet<Int>()
        val queue = ArrayDeque<SemanticsNode>()
        for (owner in owners) {
            queue.addLast(owner.unmergedRootSemanticsNode)
        }
        while (queue.isNotEmpty() && out.size < MAX_COLLECTED_NODES) {
            val node = queue.removeFirst()
            if (!shouldInspectNode(node, seenIds)) continue
            toIndexedComposeNode(node)?.let(out::add)
            node.children.forEach(queue::addLast)
        }
        return out
    }

    private fun shouldInspectNode(node: SemanticsNode, seenIds: MutableSet<Int>): Boolean {
        if (!seenIds.add(node.id)) return false
        if (!node.layoutInfo.isAttached || !node.layoutInfo.isPlaced) return false
        return !ComposeSemanticsTreeAuditor.isExcludedNode(node.config)
    }

    private fun toIndexedComposeNode(node: SemanticsNode): IndexedComposeNode? {
        val config = node.config
        val tag = config.getOrNull(SemanticsProperties.TestTag)?.trim()?.takeIf { it.isNotEmpty() }
        val desc = ComposeSemanticsTreeAuditor.extractContentDesc(config)
        val text = ComposeSemanticsTreeAuditor.extractText(config)
            ?: ComposeSemanticsTreeAuditor.resolveDescendantLabel(node)
        val role = config.getOrNull(SemanticsProperties.Role)?.toString()?.takeIf { it.isNotBlank() }
        if (tag == null && desc == null && text == null && role == null && !hasSupportedAction(config)) return null
        return IndexedComposeNode(
            node = node,
            id = tag ?: desc ?: text ?: "compose_node_${node.id}",
            className = if (role != null) "ComposeSemanticsNode($role)" else "ComposeSemanticsNode",
            testTag = tag,
            contentDesc = desc,
            text = text
        )
    }

    private fun hasSupportedAction(config: SemanticsConfiguration): Boolean =
        SUPPORTED_ACTIONS.any { it in config }

    private fun describeSelector(step: FlowStep): String {
        val s = step.selector ?: return step.target.ifBlank { step.name }
        return listOfNotNull(s.testTag, s.resourceId, s.contentDesc, s.text, s.className)
            .firstOrNull()
            ?: step.target.ifBlank { step.name }
    }
}
