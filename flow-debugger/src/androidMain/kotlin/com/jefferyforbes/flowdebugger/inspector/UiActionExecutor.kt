package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException

/**
 * Executes in-process [FlowStep] UI actions (`TAP`, `INPUT`, `SCROLL`, `WAIT_FOR`, `ASSERT`)
 * against the active Android View and Jetpack Compose semantics hierarchies.
 */
internal object UiActionExecutor {

    private const val WAIT_POLL_MS = 50L
    private const val DEFAULT_WAIT_TIMEOUT_MS = 5_000L
    private const val MAX_WAIT_TIMEOUT_MS = 15_000L
    private const val DEFAULT_SCROLL_PX = 400

    @Volatile
    internal var sleepFn: (Long) -> Unit = { ms -> Thread.sleep(ms) }

    internal data class ResolvedElement(
        val id: String,
        val className: String,
        val text: String?,
        val contentDesc: String?,
        val testTag: String?,
        val centerXPx: Float,
        val centerYPx: Float,
        val view: View? = null,
        val composeHostView: View? = null,
        val composeNode: Any? = null
    )

    fun execute(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        return try {
            if (step.type == StepType.WAIT_FOR) {
                return executeWaitFor(activity, step)
            }
            runOnMainThread(activity, step.type) {
                when (step.type) {
                    StepType.TAP -> executeTap(activity, step)
                    StepType.LONG_PRESS -> executeLongPress(activity, step)
                    StepType.INPUT -> executeInput(activity, step)
                    StepType.SCROLL -> executeScroll(activity, step)
                    StepType.SWIPE -> executeSwipe(activity, step)
                    StepType.DISMISS_KEYBOARD -> executeDismissKeyboard(activity)
                    StepType.ASSERT -> executeAssert(activity, step)
                    else -> PlatformDispatchOutcome.Dispatched
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PlatformDispatchOutcome.Failed(step.type, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun executeWaitFor(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() == mainLooper) {
            return executeMainThreadWaitProbe(activity, step)
        }
        return pollUntilAssertionSettled(activity, step)
    }

    private fun executeMainThreadWaitProbe(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val singleProbe = evaluateAssertionOnce(activity, step, StepType.WAIT_FOR)
        if (singleProbe == PlatformDispatchOutcome.Dispatched) return singleProbe
        return PlatformDispatchOutcome.Failed(
            StepType.WAIT_FOR,
            "WAIT_FOR polling cannot block the Android main thread for '${describeSelector(step)}'"
        )
    }

    private fun pollUntilAssertionSettled(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val timeout = (step.timeoutMs ?: DEFAULT_WAIT_TIMEOUT_MS).coerceIn(WAIT_POLL_MS, MAX_WAIT_TIMEOUT_MS)
        val deadline = System.nanoTime() + timeout * 1_000_000L
        while (true) {
            val outcome = runOnMainThread(activity, StepType.WAIT_FOR) {
                evaluateAssertionOnce(activity, step, StepType.WAIT_FOR)
            }
            if (outcome == PlatformDispatchOutcome.Dispatched || System.nanoTime() >= deadline) return outcome
            sleepFn(WAIT_POLL_MS)
        }
    }

    private fun executeAssert(activity: Activity, step: FlowStep): PlatformDispatchOutcome =
        evaluateAssertionOnce(activity, step, StepType.ASSERT)

    private fun evaluateAssertionOnce(
        activity: Activity,
        step: FlowStep,
        outcomeType: StepType
    ): PlatformDispatchOutcome {
        val wantVisible = step.expectedVisible ?: true
        val match = findMatchingElement(activity, step)
        if (!wantVisible) {
            return if (match == null) PlatformDispatchOutcome.Dispatched
            else PlatformDispatchOutcome.Failed(outcomeType, "Expected element '${describeSelector(step)}' to be absent")
        }
        if (match == null) {
            return PlatformDispatchOutcome.Failed(outcomeType, "Element '${describeSelector(step)}' not found")
        }
        return verifyMatchedElementText(match, step, outcomeType)
    }

    private fun verifyMatchedElementText(
        match: ResolvedElement,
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
            PlatformDispatchOutcome.Failed(outcomeType, "Expected text '$expectedText' on '${match.id}', found '$actualText'")
        }
    }

    private fun executeTap(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val target = findMatchingElement(activity, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.TAP, "TAP target '${describeSelector(step)}' not found")
        target.view?.let { view ->
            if (!view.isEnabled || !view.isShown) {
                return PlatformDispatchOutcome.Failed(StepType.TAP, "TAP target '${target.id}' is disabled or hidden")
            }
            if (view.performClick()) return PlatformDispatchOutcome.Dispatched
            dispatchTapMotionEvent(view, view.width / 2f, view.height / 2f)
            return PlatformDispatchOutcome.Dispatched
        }
        if (invokeComposeSemanticsAction(target.composeNode, "OnClick")) {
            return PlatformDispatchOutcome.Dispatched
        }
        val host = target.composeHostView
            ?: return PlatformDispatchOutcome.Failed(StepType.TAP, "No View or Compose host to tap '${target.id}'")
        dispatchTapMotionEvent(host, target.centerXPx, target.centerYPx)
        return PlatformDispatchOutcome.Dispatched
    }

    private fun executeInput(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val target = findMatchingElement(activity, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.INPUT, "INPUT target '${describeSelector(step)}' not found")
        val text = step.inputText ?: step.extras["text"] ?: ""
        val editText = target.view as? EditText
        if (editText != null) {
            editText.requestFocus()
            editText.setText(text)
            return PlatformDispatchOutcome.Dispatched
        }
        if (target.composeNode != null && setComposeSemanticsText(target.composeNode, text)) {
            return PlatformDispatchOutcome.Dispatched
        }
        return PlatformDispatchOutcome.Failed(StepType.INPUT, "Target '${target.id}' does not accept text input")
    }

    private fun executeScroll(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val target = findScrollTarget(activity, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.SCROLL, "SCROLL target '${describeSelector(step)}' not found")
        val (dx, dy) = resolveScrollDelta(step.direction)
        target.view?.let { view ->
            if (!canScrollViewOrContainer(view, dx, dy)) {
                return PlatformDispatchOutcome.Failed(StepType.SCROLL, "Target '${target.id}' is not scrollable")
            }
            view.scrollBy(dx, dy)
            return PlatformDispatchOutcome.Dispatched
        }
        if (invokeComposeScrollAction(target.composeNode, dx.toFloat(), dy.toFloat())) {
            return PlatformDispatchOutcome.Dispatched
        }
        return PlatformDispatchOutcome.Failed(StepType.SCROLL, "Target '${target.id}' is not scrollable")
    }

    private fun executeLongPress(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val target = findMatchingElement(activity, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "LONG_PRESS target '${describeSelector(step)}' not found")
        target.view?.let { view ->
            if (!view.isEnabled || !view.isShown) {
                return PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "LONG_PRESS target '${target.id}' is disabled or hidden")
            }
            return if (view.performLongClick()) {
                PlatformDispatchOutcome.Dispatched
            } else {
                PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "View '${target.id}' did not consume performLongClick")
            }
        }
        if (invokeComposeSemanticsAction(target.composeNode, "OnLongClick")) {
            return PlatformDispatchOutcome.Dispatched
        }
        return PlatformDispatchOutcome.Failed(StepType.LONG_PRESS, "Target '${target.id}' does not expose OnLongClick")
    }

    private fun executeSwipe(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        val target = findScrollTarget(activity, step)
            ?: return PlatformDispatchOutcome.Failed(StepType.SWIPE, "SWIPE target '${describeSelector(step)}' not found")
        val fraction = (step.swipeDistanceFraction ?: 0.7f).coerceIn(0.1f, 0.95f)
        val scale = (fraction / 0.5f).coerceIn(0.2f, 2.0f)
        val (baseDx, baseDy) = resolveScrollDelta(step.direction)
        val dx = (baseDx * scale).toInt()
        val dy = (baseDy * scale).toInt()
        target.view?.let { view ->
            if (!canScrollViewOrContainer(view, dx, dy)) {
                return PlatformDispatchOutcome.Failed(StepType.SWIPE, "Target '${target.id}' is not swipeable")
            }
            view.scrollBy(dx, dy)
            return PlatformDispatchOutcome.Dispatched
        }
        if (invokeComposeScrollAction(target.composeNode, dx.toFloat(), dy.toFloat())) {
            return PlatformDispatchOutcome.Dispatched
        }
        return PlatformDispatchOutcome.Failed(StepType.SWIPE, "Target '${target.id}' is not swipeable")
    }

    private fun executeDismissKeyboard(activity: Activity): PlatformDispatchOutcome {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val token = activity.currentFocus?.windowToken ?: activity.window?.decorView?.windowToken
            if (token != null) imm?.hideSoftInputFromWindow(token, 0)
            activity.currentFocus?.clearFocus()
        }
        return PlatformDispatchOutcome.Dispatched
    }

    private fun findScrollTarget(activity: Activity, step: FlowStep): ResolvedElement? {
        if (step.selector != null || step.target.isNotBlank()) {
            return findMatchingElement(activity, step)
        }
        return collectElements(activity).firstOrNull { elem ->
            val props = (elem.composeNode?.let { readVisibleSemanticsProps(it) } ?: emptyMap())
            "ScrollBy" in props || elem.view?.let { canScrollViewOrContainer(it, 0, DEFAULT_SCROLL_PX) } == true
        }
    }

    private fun canScrollViewOrContainer(view: View, dx: Int, dy: Int): Boolean {
        val name = view.javaClass.simpleName
        return view.canScrollVertically(dy) ||
            view.canScrollHorizontally(dx) ||
            name.contains("ScrollView", ignoreCase = true) ||
            name.contains("RecyclerView", ignoreCase = true) ||
            view.tag == "scroll_root"
    }

    private fun resolveScrollDelta(direction: String?): Pair<Int, Int> = when (direction?.trim()?.lowercase()) {
        "up" -> 0 to -DEFAULT_SCROLL_PX
        "left" -> -DEFAULT_SCROLL_PX to 0
        "right" -> DEFAULT_SCROLL_PX to 0
        else -> 0 to DEFAULT_SCROLL_PX
    }

    private fun dispatchTapMotionEvent(target: View, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0) ?: return
        val up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, x, y, 0) ?: run {
            down.recycle()
            return
        }
        try {
            runCatching {
                target.dispatchTouchEvent(down)
                target.dispatchTouchEvent(up)
            }
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    internal fun findMatchingElement(activity: Activity, step: FlowStep): ResolvedElement? {
        val selector = step.selector ?: UiSelector(
            testTag = step.target.takeIf { it.isNotBlank() },
            resourceId = step.target.takeIf { it.isNotBlank() },
            text = step.target.takeIf { it.isNotBlank() },
            contentDesc = step.target.takeIf { it.isNotBlank() }
        )
        val matches = collectElements(activity).filter { elem -> matchesSelector(elem, selector, step.selector == null) }
        return matches.getOrNull(selector.index.coerceAtLeast(0))
    }

    private fun matchesSelector(
        element: ResolvedElement,
        selector: UiSelector,
        allowAnyField: Boolean
    ): Boolean {
        if (allowAnyField) {
            val token = selector.text ?: return false
            return matchString(element.testTag, token, true) ||
                matchString(element.id, token, true) ||
                matchString(element.text, token, true) ||
                matchString(element.contentDesc, token, true)
        }
        return checkField(element.testTag ?: element.id, selector.testTag, exact = true) &&
            checkField(element.id, selector.resourceId, exact = true) &&
            checkField(element.contentDesc, selector.contentDesc, exact = selector.exactText) &&
            checkField(element.text, selector.text, exact = selector.exactText) &&
            checkField(element.className, selector.className, exact = false)
    }

    private fun checkField(actual: String?, expected: String?, exact: Boolean): Boolean {
        if (expected == null) return true
        return matchString(actual, expected, exact)
    }

    private fun matchString(actual: String?, expected: String, exact: Boolean): Boolean {
        if (actual == null) return false
        return if (exact) actual == expected else actual.contains(expected, ignoreCase = false)
    }

    private fun collectElements(activity: Activity): List<ResolvedElement> {
        val roots = LayoutAuditor.getActiveRootViews(activity)
        val out = ArrayList<ResolvedElement>()
        val loc = IntArray(2)
        for (root in roots) {
            collectFromViewTree(root, loc, out)
        }
        return out
    }

    private fun collectFromViewTree(view: View, loc: IntArray, out: MutableList<ResolvedElement>) {
        if (!view.isShown || LayoutAuditor.isDebuggerOverlayView(view)) return
        if (ReflectionMemberCache.isComposeView(view.javaClass)) {
            collectFromComposeHost(view, out)
        } else {
            val viewId = resolveViewResourceName(view)
            val text = (view as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }
            val desc = view.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            val tag = view.tag?.toString()?.takeIf { it.isNotBlank() }
            runCatching { view.getLocationInWindow(loc) }
            out.add(
                ResolvedElement(
                    id = viewId,
                    className = view.javaClass.simpleName.ifEmpty { "View" },
                    text = text,
                    contentDesc = desc,
                    testTag = tag,
                    centerXPx = loc[0] + view.width / 2f,
                    centerYPx = loc[1] + view.height / 2f,
                    view = view
                )
            )
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                view.getChildAt(i)?.let { collectFromViewTree(it, loc, out) }
            }
        }
    }

    private fun collectFromComposeHost(hostView: View, out: MutableList<ResolvedElement>) {
        val owner = resolveComposeOwner(hostView) ?: return
        val rootNode = ReflectionMemberCache.invokeNoArg(owner, "getUnmergedRootSemanticsNode")
            ?: ReflectionMemberCache.invokeNoArg(owner, "getRootSemanticsNode")
            ?: return
        val queue = ArrayDeque<Any>()
        queue.addLast(rootNode)
        while (queue.isNotEmpty() && out.size < 2048) {
            val node = queue.removeFirst()
            val props = readVisibleSemanticsProps(node) ?: continue
            val tag = props["TestTag"]?.toString()?.trim().orEmpty()
            if (tag.startsWith("TAG_FLOW_DEBUGGER", ignoreCase = true) ||
                tag.startsWith("flow_debugger_", ignoreCase = true)
            ) {
                continue
            }
            extractComposeResolvedElement(hostView, node, props)?.let(out::add)
            enqueueComposeChildren(node, queue)
        }
    }

    private fun enqueueComposeChildren(node: Any, queue: ArrayDeque<Any>) {
        val children = (ReflectionMemberCache.invokeNoArg(node, "getReplacedChildren") as? Iterable<*>)
            ?: (ReflectionMemberCache.invokeNoArg(node, "getChildren") as? Iterable<*>)
            ?: return
        for (child in children) {
            if (child != null) queue.addLast(child)
        }
    }

    private fun extractComposeResolvedElement(
        hostView: View,
        node: Any,
        props: Map<String, Any?>
    ): ResolvedElement? {
        val testTag = props["TestTag"]?.toString()?.takeIf { it.isNotBlank() }
        val desc = extractFirstText(props["ContentDescription"])
        val text = extractFirstText(props["Text"]) ?: extractFirstText(props["EditableText"])
        if (testTag == null && desc == null && text == null && props.isEmpty()) return null
        val (cx, cy) = readComposeCenterPx(hostView, node) ?: return null
        return ResolvedElement(
            id = testTag ?: desc ?: text ?: "compose_node",
            className = props["Role"]?.toString() ?: "ComposeSemanticsNode",
            text = text,
            contentDesc = desc,
            testTag = testTag,
            centerXPx = cx,
            centerYPx = cy,
            composeHostView = hostView,
            composeNode = node
        )
    }

    private fun readVisibleSemanticsProps(node: Any): Map<String, Any?>? {
        val config = ReflectionMemberCache.invokeNoArg(node, "getConfig")
            ?: ReflectionMemberCache.invokeNoArg(node, "getUnmergedConfig")
        val props = ComposeSemanticsExtractor.extractSemanticsProperties(config)
        return if ("InvisibleToUser" in props || "HideFromAccessibility" in props) null else props
    }

    private fun readComposeCenterPx(hostView: View, node: Any): Pair<Float, Float>? {
        val rootBounds = ReflectionMemberCache.invokeNoArg(node, "getBoundsInRoot")
        val boundsObj = rootBounds ?: ReflectionMemberCache.invokeNoArg(node, "getBoundsInWindow") ?: return null
        val left = ReflectionMemberCache.readFloatProperty(boundsObj, "getLeft", "left")
        val top = ReflectionMemberCache.readFloatProperty(boundsObj, "getTop", "top")
        val right = ReflectionMemberCache.readFloatProperty(boundsObj, "getRight", "right")
        val bottom = ReflectionMemberCache.readFloatProperty(boundsObj, "getBottom", "bottom")
        val allFinite = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()
        if (!allFinite) return null
        var cx = (left + right) / 2f
        var cy = (top + bottom) / 2f
        if (rootBounds == null) {
            val hostLoc = IntArray(2)
            runCatching { hostView.getLocationInWindow(hostLoc) }
            cx -= hostLoc[0]
            cy -= hostLoc[1]
        }
        return cx to cy
    }

    private fun extractFirstText(value: Any?): String? {
        if (value == null) return null
        if (value is Iterable<*>) {
            return value.firstNotNullOfOrNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
        }
        return value.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun resolveComposeOwner(view: View): Any? =
        ReflectionMemberCache.invokeNoArg(view, "getSemanticsOwner")

    private fun resolveViewResourceName(view: View): String {
        if (view.id == View.NO_ID) return "no-id"
        return runCatching { view.resources.getResourceEntryName(view.id) }
            .getOrElse { "0x${Integer.toHexString(view.id)}" }
    }

    private fun invokeComposeSemanticsAction(node: Any?, actionKey: String): Boolean {
        val actionObj = findActionValue(node, actionKey) ?: return false
        val lambda = ReflectionMemberCache.invokeNoArg(actionObj, "getAction") ?: actionObj
        if (lambda is Function0<*>) {
            return runCatching { (lambda.invoke() as? Boolean) ?: true }.getOrDefault(false)
        }
        val invokeNoArg = runCatching { lambda.javaClass.getMethod("invoke") }.getOrNull() ?: return false
        invokeNoArg.isAccessible = true
        return runCatching { (invokeNoArg.invoke(lambda) as? Boolean) ?: true }.getOrDefault(false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setComposeSemanticsText(node: Any, text: String): Boolean {
        val actionObj = findActionValue(node, "SetText") ?: return false
        val lambda = ReflectionMemberCache.invokeNoArg(actionObj, "getAction") ?: actionObj
        val annClass = runCatching { Class.forName("androidx.compose.ui.text.AnnotatedString") }.getOrNull()
        val arg: Any = if (annClass != null) {
            createAnnotatedString(annClass, text) ?: return false
        } else {
            text
        }
        val firstAttempt = invokeSingleArgBooleanAction(lambda, arg)
        if (firstAttempt.isSuccess) return firstAttempt.getOrDefault(false)
        val failure = firstAttempt.exceptionOrNull()
        val isTypeMismatch = failure is ClassCastException || failure?.cause is ClassCastException
        if (arg !== text && isTypeMismatch) {
            return invokeSingleArgBooleanAction(lambda, text).getOrDefault(false)
        }
        return false
    }

    private fun createAnnotatedString(annClass: Class<*>, text: String): Any? {
        return runCatching { annClass.getConstructor(String::class.java).newInstance(text) }.getOrNull()
            ?: runCatching {
                annClass.getConstructor(String::class.java, List::class.java, List::class.java)
                    .newInstance(text, emptyList<Any>(), emptyList<Any>())
            }.getOrNull()
            ?: runCatching {
                annClass.getConstructor(String::class.java, List::class.java)
                    .newInstance(text, emptyList<Any>())
            }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeSingleArgBooleanAction(lambda: Any, arg: Any): Result<Boolean> {
        if (lambda is Function1<*, *>) {
            return runCatching { ((lambda as Function1<Any?, Any?>).invoke(arg) as? Boolean) ?: true }
        }
        val invoke1 = lambda.javaClass.methods.firstOrNull { it.name == "invoke" && it.parameterCount == 1 }
            ?: return Result.success(false)
        invoke1.isAccessible = true
        return runCatching { (invoke1.invoke(lambda, arg) as? Boolean) ?: true }
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeComposeScrollAction(node: Any?, dx: Float, dy: Float): Boolean {
        val actionObj = findActionValue(node, "ScrollBy") ?: return false
        val lambda = ReflectionMemberCache.invokeNoArg(actionObj, "getAction") ?: actionObj
        if (lambda is Function2<*, *, *>) {
            return runCatching { ((lambda as Function2<Float, Float, Any?>).invoke(dx, dy) as? Boolean) ?: true }.getOrDefault(false)
        }
        val invoke2 = lambda.javaClass.methods.firstOrNull { it.name == "invoke" && it.parameterCount == 2 } ?: return false
        invoke2.isAccessible = true
        return runCatching { (invoke2.invoke(lambda, dx, dy) as? Boolean) ?: true }.getOrDefault(false)
    }

    private fun findActionValue(node: Any?, actionKey: String): Any? {
        if (node == null) return null
        val config = ReflectionMemberCache.invokeNoArg(node, "getConfig")
            ?: ReflectionMemberCache.invokeNoArg(node, "getUnmergedConfig")
            ?: return null
        return ComposeSemanticsExtractor.extractSemanticsProperties(config)[actionKey]
    }

    private fun describeSelector(step: FlowStep): String {
        val s = step.selector ?: return step.target
        return s.testTag ?: s.resourceId ?: s.text ?: s.contentDesc ?: step.target
    }

    private fun runOnMainThread(
        activity: Activity,
        stepType: StepType,
        block: () -> PlatformDispatchOutcome
    ): PlatformDispatchOutcome {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) return block()
        val latch = CountDownLatch(1)
        var outcome: PlatformDispatchOutcome? = null
        var failure: Throwable? = null
        val posted = runCatching {
            Handler(mainLooper).post {
                try {
                    outcome = block()
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    latch.countDown()
                }
            }
        }.getOrDefault(false)
        if (!posted) {
            return PlatformDispatchOutcome.Failed(stepType, "Failed to post $stepType action to main thread ($activity)")
        }
        val done = runCatching { latch.await(MAX_WAIT_TIMEOUT_MS + 1_000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        failure?.let {
            if (it is CancellationException) throw it
            if (it is VirtualMachineError) throw it
            return PlatformDispatchOutcome.Failed(stepType, it.message ?: it.javaClass.simpleName)
        }
        return if (done) outcome ?: PlatformDispatchOutcome.Dispatched else PlatformDispatchOutcome.Failed(stepType, "Timed out on main thread ($activity)")
    }

    internal fun resetForTesting() {
        sleepFn = { ms -> Thread.sleep(ms) }
    }
}
