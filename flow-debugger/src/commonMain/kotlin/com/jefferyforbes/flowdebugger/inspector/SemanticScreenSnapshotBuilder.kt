package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ActAndSettleResult
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.UiSelector

/**
 * Builds compact [SemanticScreenSnapshot] payloads and [ActAndSettleResult] diffs from
 * [LayoutAuditReport] outputs across Android, iOS, and Desktop.
 */
internal object SemanticScreenSnapshotBuilder {

    private const val FNV_OFFSET_BASIS = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L

    fun fromReport(report: LayoutAuditReport, interactiveOnly: Boolean = false): SemanticScreenSnapshot {
        val viewById = report.views.associateBy { it.id }
        val elements = report.interactiveElements.mapIndexed { index, element ->
            val matchingView = viewById[element.id]
            val text = element.text ?: matchingView?.text
            val contentDesc = element.contentDesc ?: matchingView?.contentDesc
            val testTag = element.testTag ?: matchingView?.testTag
            val nodePath = if (interactiveOnly) null else (element.nodePath ?: matchingView?.nodePath)
            val selector = buildSelector(element, text, contentDesc, testTag)
            val isScrollable = element.actions.any { it.contains("Scroll", ignoreCase = true) }
            SemanticScreenSnapshot.ActionableElement(
                id = element.id,
                className = element.className,
                selector = selector,
                boundsDp = element.boundsDp,
                isEditable = element.isEditable,
                isScrollable = isScrollable,
                passesTouchTarget = element.passes48dp,
                actions = element.actions,
                text = text,
                contentDesc = contentDesc,
                testTag = testTag,
                nodePath = nodePath,
                ref = "e${index + 1}"
            )
        }
        val defects = if (interactiveOnly) {
            emptyList()
        } else {
            report.defects.map { defect ->
                SemanticScreenSnapshot.DefectSummary(
                    type = defect.type,
                    severity = defect.severity,
                    elementId = defect.elementId,
                    message = defect.message
                )
            }
        }
        return SemanticScreenSnapshot(
            screenFingerprint = computeFingerprint(report, elements),
            activityName = report.activityName,
            density = report.density,
            screenWidthDp = report.screenWidthDp,
            screenHeightDp = report.screenHeightDp,
            targetThresholdDp = report.targetThresholdDp,
            touchTargetViolationsCount = report.touchTargetViolationsCount,
            layoutIssuesCount = report.layoutIssuesCount,
            totalInteractiveElements = report.totalInteractiveElements,
            elements = elements,
            defects = defects
        )
    }

    data class ActResultOptions(
        val diffOnly: Boolean = false,
        val screenshotBase64: String? = null,
        val screenshotMimeType: String? = null
    )

    fun buildActResult(
        stepName: String,
        dispatched: Boolean,
        settled: Boolean,
        before: SemanticScreenSnapshot,
        after: SemanticScreenSnapshot,
        options: ActResultOptions = ActResultOptions()
    ): ActAndSettleResult {
        val beforeIds = before.elements.map { it.id }.toSet()
        val afterIds = after.elements.map { it.id }.toSet()
        val added = afterIds.filter { it !in beforeIds }.sorted()
        val removed = beforeIds.filter { it !in afterIds }.sorted()
        val addedSet = if (options.diffOnly) added.toSet() else emptySet()
        val newTouchViolations = (after.touchTargetViolationsCount - before.touchTargetViolationsCount).coerceAtLeast(0)
        val newLayoutIssues = (after.layoutIssuesCount - before.layoutIssuesCount).coerceAtLeast(0)
        val projectedScreen = if (options.diffOnly) {
            after.copy(
                elements = after.elements.filter { it.id in addedSet },
                defects = emptyList()
            )
        } else {
            after
        }
        return ActAndSettleResult(
            dispatched = dispatched,
            stepName = stepName,
            settled = settled,
            screenChanged = before.screenFingerprint != after.screenFingerprint,
            previousFingerprint = before.screenFingerprint,
            currentFingerprint = after.screenFingerprint,
            addedElementIds = added,
            removedElementIds = removed,
            newTouchViolationsCount = newTouchViolations,
            newLayoutIssuesCount = newLayoutIssues,
            screen = projectedScreen,
            screenshotBase64 = options.screenshotBase64,
            screenshotMimeType = options.screenshotMimeType
        )
    }

    private fun buildSelector(
        element: TouchTargetViolation,
        text: String?,
        contentDesc: String?,
        testTag: String?
    ): UiSelector = when {
        !testTag.isNullOrBlank() -> UiSelector(testTag = testTag)
        !element.className.startsWith("ComposeSemanticsNode") &&
            element.id.isNotBlank() &&
            !element.id.startsWith("view_") &&
            !element.id.startsWith("uikit_") &&
            !element.id.startsWith("awt_") -> UiSelector(resourceId = element.id)
        !contentDesc.isNullOrBlank() -> UiSelector(contentDesc = contentDesc)
        !text.isNullOrBlank() -> UiSelector(text = text)
        else -> UiSelector(testTag = element.id.takeIf { it.isNotBlank() })
    }

    private fun computeFingerprint(
        report: LayoutAuditReport,
        elements: List<SemanticScreenSnapshot.ActionableElement>
    ): String {
        var hash = FNV_OFFSET_BASIS
        hash = mixString(hash, report.activityName)
        hash = mixInt(hash, report.screenWidthDp)
        hash = mixInt(hash, report.screenHeightDp)
        hash = mixInt(hash, report.totalViewsInspected)
        hash = mixInt(hash, report.layoutIssuesCount)
        for (element in elements) {
            hash = mixString(hash, element.id)
            hash = mixString(hash, element.className)
            hash = mixString(hash, element.text.orEmpty())
            element.boundsDp?.let { b ->
                hash = mixInt(hash, b.left)
                hash = mixInt(hash, b.top)
                hash = mixInt(hash, b.width)
                hash = mixInt(hash, b.height)
            }
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    private fun mixString(seed: Long, value: String): Long {
        var hash = seed
        for (ch in value) {
            hash = (hash xor ch.code.toLong()) * FNV_PRIME
        }
        return (hash xor 0xFFL) * FNV_PRIME
    }

    private fun mixInt(seed: Long, value: Int): Long =
        ((seed xor value.toLong()) * FNV_PRIME)
}
