package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import kotlin.math.roundToInt

/**
 * Translates audited view/Compose node snapshots and [SweepLineLayoutAnalyzer] geometry results
 * into prioritized [LayoutDefect] records, gated on active [HierarchyCapability] signals.
 */
internal object LayoutDefectDetector {

    private const val MIN_CROWDING_GAP_DP = 8
    private const val MAX_REPORTED_DEFECTS = 200

    data class AuditedNodeRecord(
        val id: String,
        val className: String,
        val boundsDp: ComponentBounds,
        val parentKey: Int,
        val windowId: Int,
        val windowLayer: WindowLayerInfo.WindowLayer,
        val entryOrder: Int,
        val exitOrder: Int,
        val isInteractive: Boolean,
        val isEditable: Boolean,
        val isClipped: Boolean,
        val isLeafOrInteractive: Boolean,
        val insideScrollable: Boolean,
        val text: String?,
        val contentDesc: String?,
        val nodePath: String?,
        val hasTextOverflow: Boolean = false,
        val hasNestedClickableTrap: Boolean = false,
        val isMissingRoleOrState: Boolean = false
    )

    fun detect(
        nodes: List<AuditedNodeRecord>,
        screenWidthDp: Int,
        screenHeightDp: Int,
        capabilities: Set<HierarchyCapability>
    ): List<LayoutDefect> {
        if (nodes.isEmpty()) return emptyList()
        val defects = ArrayList<LayoutDefect>()
        val table = buildBoundsTable(nodes)

        appendOverlapDefects(nodes, table, defects)
        appendCrowdingDefects(nodes, table, defects)
        appendNodePropertyDefects(nodes, screenWidthDp, screenHeightDp, capabilities, defects)

        return if (defects.size > MAX_REPORTED_DEFECTS) defects.subList(0, MAX_REPORTED_DEFECTS) else defects
    }

    private fun buildBoundsTable(nodes: List<AuditedNodeRecord>): PrimitiveBoundsTable {
        val table = PrimitiveBoundsTable(nodes.size)
        for (node in nodes) {
            var flags = 0
            if (node.isInteractive) flags = flags or PrimitiveBoundsTable.FLAG_INTERACTIVE
            if (node.isLeafOrInteractive) flags = flags or PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE
            val idx = table.addRect(
                leftPx = node.boundsDp.left.toFloat(),
                topPx = node.boundsDp.top.toFloat(),
                rightPx = node.boundsDp.right.toFloat(),
                bottomPx = node.boundsDp.bottom.toFloat()
            )
            table.attachMetadata(
                index = idx,
                parentKeyValue = node.parentKey,
                windowIdValue = node.windowId,
                entryOrderValue = node.entryOrder,
                exitOrderValue = node.exitOrder,
                nodeFlags = flags
            )
        }
        return table
    }

    private fun appendOverlapDefects(
        nodes: List<AuditedNodeRecord>,
        table: PrimitiveBoundsTable,
        out: MutableList<LayoutDefect>
    ) {
        val overlaps = SweepLineLayoutAnalyzer.findNonAncestorOverlaps(table, minOverlapSpan = 2f)
        for (pair in overlaps) {
            val a = nodes[pair.indexA]
            val b = nodes[pair.indexB]
            if (!a.isInteractive && !b.isInteractive) continue
            val iLeft = pair.intersectionLeft.roundToInt()
            val iTop = pair.intersectionTop.roundToInt()
            val iRight = pair.intersectionRight.roundToInt()
            val iBottom = pair.intersectionBottom.roundToInt()
            out.add(
                LayoutDefect(
                    type = LayoutDefectType.OVERLAP,
                    severity = if (a.isInteractive || b.isInteractive) LayoutDefect.Severity.ERROR else LayoutDefect.Severity.WARNING,
                    elementId = a.id,
                    nodePath = a.nodePath,
                    boundsDp = ComponentBounds(iLeft, iTop, iRight, iBottom, iRight - iLeft, iBottom - iTop),
                    relatedElementId = b.id,
                    windowLayer = a.windowLayer.name.lowercase(),
                    message = "Element '${a.id}' overlaps '${b.id}' by ${(iRight - iLeft)}x${(iBottom - iTop)}dp",
                    suggestedRemediation = "Separate layout bounds or remove overlapping positioning constraints"
                )
            )
        }
    }

    private fun appendCrowdingDefects(
        nodes: List<AuditedNodeRecord>,
        table: PrimitiveBoundsTable,
        out: MutableList<LayoutDefect>
    ) {
        val gaps = SweepLineLayoutAnalyzer.findNearestSiblingGaps(
            table = table,
            minGap = 0f,
            maxGap = (MIN_CROWDING_GAP_DP - 0.5f)
        )
        for (gap in gaps) {
            val first = nodes[gap.firstIndex]
            val second = nodes[gap.secondIndex]
            if (!first.isInteractive || !second.isInteractive) continue
            val roundedGap = gap.gap.roundToInt()
            if (roundedGap >= MIN_CROWDING_GAP_DP) continue
            out.add(
                LayoutDefect(
                    type = LayoutDefectType.SIBLING_CROWDING,
                    severity = LayoutDefect.Severity.WARNING,
                    elementId = first.id,
                    nodePath = first.nodePath,
                    boundsDp = first.boundsDp,
                    relatedElementId = second.id,
                    windowLayer = first.windowLayer.name.lowercase(),
                    message = "Interactive siblings '${first.id}' and '${second.id}' are separated by only ${roundedGap}dp (< ${MIN_CROWDING_GAP_DP}dp)",
                    suggestedRemediation = "Add at least ${MIN_CROWDING_GAP_DP}dp spacing between adjacent interactive controls"
                )
            )
        }
    }

    private fun appendNodePropertyDefects(
        nodes: List<AuditedNodeRecord>,
        screenWidthDp: Int,
        screenHeightDp: Int,
        capabilities: Set<HierarchyCapability>,
        out: MutableList<LayoutDefect>
    ) {
        val checkClip = HierarchyCapability.CLIP_BOUNDS in capabilities
        for (node in nodes) {
            collectSingleNodeDefects(node, screenWidthDp, screenHeightDp, checkClip, out)
        }
    }

    private fun collectSingleNodeDefects(
        node: AuditedNodeRecord,
        screenWidthDp: Int,
        screenHeightDp: Int,
        checkClip: Boolean,
        out: MutableList<LayoutDefect>
    ) {
        if (checkClip && node.isClipped) out.add(buildClippedDefect(node))
        if (isOffScreenInteractive(node, screenWidthDp, screenHeightDp)) {
            out.add(buildOffScreenDefect(node, screenWidthDp, screenHeightDp))
        }
        if (isMissingAccessibilityLabel(node)) out.add(buildMissingLabelDefect(node))
        if (node.hasTextOverflow) out.add(buildTextOverflowDefect(node))
        if (node.hasNestedClickableTrap) out.add(buildNestedClickableDefect(node))
        if (node.isMissingRoleOrState) out.add(buildMissingRoleOrStateDefect(node))
        SemanticOracleDetector.detectLeakedPlaceholderDefect(node)?.let { out.add(it) }
    }

    private fun buildClippedDefect(node: AuditedNodeRecord): LayoutDefect = LayoutDefect(
        type = LayoutDefectType.CLIPPED,
        severity = LayoutDefect.Severity.WARNING,
        elementId = node.id,
        nodePath = node.nodePath,
        boundsDp = node.boundsDp,
        windowLayer = node.windowLayer.name.lowercase(),
        message = "Element '${node.id}' extends past its clipping parent container",
        suggestedRemediation = "Allow content wrapping, expand container bounds, or wrap in a scrollable container"
    )

    private fun isOffScreenInteractive(node: AuditedNodeRecord, screenWidthDp: Int, screenHeightDp: Int): Boolean {
        if (!node.isInteractive || node.insideScrollable) return false
        if (node.windowLayer != WindowLayerInfo.WindowLayer.PRIMARY) return false
        val b = node.boundsDp
        return b.right <= 0 || b.left >= screenWidthDp || b.bottom <= 0 || b.top >= screenHeightDp
    }

    private fun buildOffScreenDefect(node: AuditedNodeRecord, screenWidthDp: Int, screenHeightDp: Int): LayoutDefect =
        LayoutDefect(
            type = LayoutDefectType.OFF_SCREEN,
            severity = LayoutDefect.Severity.WARNING,
            elementId = node.id,
            nodePath = node.nodePath,
            boundsDp = node.boundsDp,
            windowLayer = node.windowLayer.name.lowercase(),
            message = "Interactive element '${node.id}' lies outside viewport (${screenWidthDp}x${screenHeightDp}dp)",
            suggestedRemediation = "Constrain element within viewport or place inside a scrollable container"
        )

    private fun isMissingAccessibilityLabel(node: AuditedNodeRecord): Boolean {
        if (!node.isInteractive || node.isEditable) return false
        return node.contentDesc.isNullOrBlank() && node.text.isNullOrBlank()
    }

    private fun buildMissingLabelDefect(node: AuditedNodeRecord): LayoutDefect = LayoutDefect(
        type = LayoutDefectType.MISSING_CONTENT_DESCRIPTION,
        severity = LayoutDefect.Severity.WARNING,
        elementId = node.id,
        nodePath = node.nodePath,
        boundsDp = node.boundsDp,
        windowLayer = node.windowLayer.name.lowercase(),
        message = "Interactive element '${node.id}' has no accessible text or content description",
        suggestedRemediation = "Provide a descriptive contentDescription or visible label"
    )

    private fun buildTextOverflowDefect(node: AuditedNodeRecord): LayoutDefect = LayoutDefect(
        type = LayoutDefectType.TEXT_OVERFLOW,
        severity = LayoutDefect.Severity.WARNING,
        elementId = node.id,
        nodePath = node.nodePath,
        boundsDp = node.boundsDp,
        windowLayer = node.windowLayer.name.lowercase(),
        message = "Text element '${node.id}' reports visual overflow or truncation",
        suggestedRemediation = "Allow extra lines, shorten copy, or scale layout cleanly for large font sizes"
    )

    private fun buildNestedClickableDefect(node: AuditedNodeRecord): LayoutDefect = LayoutDefect(
        type = LayoutDefectType.NESTED_CLICKABLE_TRAP,
        severity = LayoutDefect.Severity.WARNING,
        elementId = node.id,
        nodePath = node.nodePath,
        boundsDp = node.boundsDp,
        windowLayer = node.windowLayer.name.lowercase(),
        message = "Interactive element '${node.id}' is nested inside another clickable ancestor",
        suggestedRemediation = "Flatten click handlers onto a single container or separate sibling hit regions"
    )

    private fun buildMissingRoleOrStateDefect(node: AuditedNodeRecord): LayoutDefect = LayoutDefect(
        type = LayoutDefectType.MISSING_SEMANTIC_ROLE_OR_STATE,
        severity = LayoutDefect.Severity.WARNING,
        elementId = node.id,
        nodePath = node.nodePath,
        boundsDp = node.boundsDp,
        windowLayer = node.windowLayer.name.lowercase(),
        message = "Stateful control '${node.id}' is missing an explicit semantic Role",
        suggestedRemediation = "Specify Role.Switch, Role.Checkbox, Role.RadioButton, or Role.Tab in Modifier.semantics"
    )
}
