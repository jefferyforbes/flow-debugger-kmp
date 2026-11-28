@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import kotlin.math.roundToInt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.Foundation.NSBundle
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSThread
import platform.Foundation.valueForKey
import platform.UIKit.UIAccessibilityIdentificationProtocol
import platform.UIKit.UIApplication
import platform.UIKit.UIControl
import platform.UIKit.UIGestureRecognizer
import platform.UIKit.UIScreen
import platform.UIKit.UITextField
import platform.UIKit.UITextView
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.accessibilityLabel

/**
 * Inspects UIKit [UIView] hierarchies on iOS and evaluates interactive hit targets against
 * the Apple Human Interface Guidelines minimum target size (default 44pt).
 */
object IosLayoutAuditor {

    internal const val DEFAULT_MIN_TOUCH_TARGET_DP = 44
    private const val MAX_INSPECTION_DEPTH = 48
    private const val MAX_INSPECTED_NODES = 1500

    private data class TraversalStats(
        val views: MutableList<ViewInspection> = mutableListOf(),
        val interactive: MutableList<TouchTargetViolation> = mutableListOf(),
        var violationsCount: Int = 0
    )

    fun audit(
        rootView: UIView? = null,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP
    ): LayoutAuditReport {
        val threshold = minTouchTargetDp.coerceAtLeast(1)
        val scale = resolveScreenScale()
        val resolvedRoot = rootView ?: findKeyWindow()
            ?: return emptyNoRootReport(scale, threshold)
        val rootBounds = resolvedRoot.bounds.useContents {
            size.width.roundToInt().coerceAtLeast(0) to size.height.roundToInt().coerceAtLeast(0)
        }
        val stats = TraversalStats()
        traverse(resolvedRoot, root = resolvedRoot, depth = 0, threshold = threshold, stats = stats)
        return LayoutAuditReport(
            activityName = resolveRootName(resolvedRoot),
            density = scale,
            screenWidthDp = rootBounds.first,
            screenHeightDp = rootBounds.second,
            targetThresholdDp = threshold,
            touchTargetViolationsCount = stats.violationsCount,
            totalInteractiveElements = stats.interactive.size,
            totalViewsInspected = stats.views.size,
            interactiveElements = stats.interactive,
            views = stats.views
        )
    }

    internal fun findKeyWindow(): UIWindow? {
        // Standalone Kotlin/Native test binaries have no CFBundleIdentifier or UIApplicationMain loop;
        // touching UIApplication.sharedApplication outside an app bundle segfaults UIKit.
        if (NSBundle.mainBundle.bundleIdentifier == null || !NSThread.isMainThread) return null
        return runCatching {
            val windows = UIApplication.sharedApplication.connectedScenes
                .mapNotNull { it as? UIWindowScene }
                .flatMap { it.windows }
                .mapNotNull { it as? UIWindow }
            windows.firstOrNull { it.keyWindow && !it.hidden }
                ?: windows.firstOrNull { !it.hidden }
        }.getOrNull()
    }

    private fun emptyNoRootReport(scale: Float, threshold: Int): LayoutAuditReport = LayoutAuditReport(
        activityName = "IosNoRootView",
        density = scale,
        screenWidthDp = 0,
        screenHeightDp = 0,
        targetThresholdDp = threshold,
        touchTargetViolationsCount = 0,
        totalInteractiveElements = 0,
        totalViewsInspected = 0
    )

    private fun traverse(
        view: UIView,
        root: UIView,
        depth: Int,
        threshold: Int,
        stats: TraversalStats
    ) {
        if (view.hidden || view.alpha <= 0.0 || depth > MAX_INSPECTION_DEPTH || stats.views.size >= MAX_INSPECTED_NODES) {
            return
        }
        val bounds = extractBounds(view, root)
        val id = resolveViewId(view)
        val className = view::class.simpleName ?: "UIView"
        val padding = extractLayoutMargins(view)

        stats.views.add(ViewInspection(id = id, className = className, boundsDp = bounds, paddingDp = padding))
        recordInteractiveIfApplicable(view, id, className, bounds, threshold, stats)

        for (child in view.subviews) {
            val childView = child as? UIView ?: continue
            traverse(childView, root, depth + 1, threshold, stats)
        }
    }

    private fun recordInteractiveIfApplicable(
        view: UIView,
        id: String,
        className: String,
        bounds: ComponentBounds,
        threshold: Int,
        stats: TraversalStats
    ) {
        if (!isInteractiveView(view)) return
        val passes = bounds.width >= threshold && bounds.height >= threshold
        if (!passes) stats.violationsCount++
        val deficit = if (passes) null else DeficitDp(
            widthDeficit = (threshold - bounds.width).coerceAtLeast(0),
            heightDeficit = (threshold - bounds.height).coerceAtLeast(0)
        )
        val remediation = if (passes) null else "frame(minWidth: $threshold, minHeight: $threshold)"
        stats.interactive.add(
            TouchTargetViolation(
                id = id,
                className = className,
                widthDp = bounds.width,
                heightDp = bounds.height,
                passes48dp = passes,
                targetThresholdDp = threshold,
                deficitDp = deficit,
                suggestedRemediation = remediation,
                boundsDp = bounds,
                isEditable = isEditableText(view),
                actions = resolveActions(view)
            )
        )
    }

    private fun isInteractiveView(view: UIView): Boolean {
        if (view is UIControl) return view.enabled
        if (view is UITextField) return view.enabled
        if (view is UITextView) return view.editable || view.userInteractionEnabled
        return view.userInteractionEnabled && hasEnabledGestureRecognizer(view)
    }

    private fun hasEnabledGestureRecognizer(view: UIView): Boolean =
        view.gestureRecognizers.orEmpty().any { (it as? UIGestureRecognizer)?.enabled == true }

    private fun isEditableText(view: UIView): Boolean = when (view) {
        is UITextField -> view.enabled
        is UITextView -> view.editable
        else -> false
    }

    private fun resolveActions(view: UIView): List<String> = when {
        isEditableText(view) -> listOf("tap", "edit")
        hasEnabledGestureRecognizer(view) && view !is UIControl -> listOf("gesture")
        else -> listOf("tap")
    }

    private fun extractBounds(view: UIView, root: UIView): ComponentBounds =
        view.convertRect(view.bounds, toView = root).useContents {
            val left = origin.x.roundToInt()
            val top = origin.y.roundToInt()
            val width = size.width.roundToInt().coerceAtLeast(0)
            val height = size.height.roundToInt().coerceAtLeast(0)
            ComponentBounds(
                left = left,
                top = top,
                right = left + width,
                bottom = top + height,
                width = width,
                height = height
            )
        }

    private fun extractLayoutMargins(view: UIView): SpacingInsets =
        view.layoutMargins.useContents {
            SpacingInsets(
                left = left.roundToInt().coerceAtLeast(0),
                top = top.roundToInt().coerceAtLeast(0),
                right = right.roundToInt().coerceAtLeast(0),
                bottom = bottom.roundToInt().coerceAtLeast(0)
            )
        }

    private fun readAccessibilityIdentifier(view: UIView): String? {
        val fromProtocol = (view as? UIAccessibilityIdentificationProtocol)?.accessibilityIdentifier
        if (!fromProtocol.isNullOrBlank()) return fromProtocol
        val selector = NSSelectorFromString("accessibilityIdentifier")
        if (!view.respondsToSelector(selector)) return null
        return (view.valueForKey("accessibilityIdentifier") as? String)?.takeIf { it.isNotBlank() }
    }

    private fun resolveViewId(view: UIView): String =
        readAccessibilityIdentifier(view)
            ?: view.accessibilityLabel()?.takeIf { it.isNotBlank() }
            ?: view::class.simpleName
            ?: "UIView"

    private fun resolveRootName(root: UIView): String =
        readAccessibilityIdentifier(root)
            ?: root.accessibilityLabel()?.takeIf { it.isNotBlank() }
            ?: root::class.simpleName
            ?: "UIWindow"

    private fun resolveScreenScale(): Float = runCatching {
        val raw = UIScreen.mainScreen.scale.toFloat()
        if (raw.isFinite() && raw > 0f) raw else 1.0f
    }.getOrElse { 1.0f }
}
