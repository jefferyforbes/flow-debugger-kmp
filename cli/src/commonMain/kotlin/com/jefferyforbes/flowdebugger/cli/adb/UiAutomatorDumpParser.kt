package com.jefferyforbes.flowdebugger.cli.adb

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * Pure-Kotlin, XXE-immune streaming XML state-machine parser that converts Android `uiautomator dump`
 * hierarchies into the canonical v2 `LayoutAuditReport` JSON schema for zero-SDK auditing.
 */
internal object UiAutomatorDumpParser {

    private const val MAX_PAYLOAD_CHARS = 4 * 1024 * 1024
    private const val MAX_DEPTH = 128
    private const val MAX_NODES = 5_000
    private const val MAX_BREADCRUMB_SEGMENTS = 6
    private const val MAX_TEXT_CHARS = 128
    private const val MIN_SIBLING_GAP_DP = 8
    private const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"

    private val prettyJson = Json { prettyPrint = true }

    internal data class ParsedXmlNode(
        val id: String,
        val className: String,
        val packageName: String,
        val text: String,
        val contentDesc: String,
        val resourceId: String,
        val parentIndex: Int,
        val enterOrder: Int,
        val exitOrder: Int,
        val leftDp: Int,
        val topDp: Int,
        val rightDp: Int,
        val bottomDp: Int,
        val isClickable: Boolean,
        val isLongClickable: Boolean,
        val isFocusable: Boolean,
        val isScrollable: Boolean,
        val isEditable: Boolean,
        val isEnabled: Boolean,
        val isPassword: Boolean,
        val insideScrollable: Boolean,
        val breadcrumb: String
    ) {
        val widthDp: Int get() = (rightDp - leftDp).coerceAtLeast(0)
        val heightDp: Int get() = (bottomDp - topDp).coerceAtLeast(0)
        val isInteractive: Boolean get() = isEnabled && (isClickable || isLongClickable || isFocusable || isEditable)
    }

    internal sealed interface ParseResult {
        data class Success(val json: String, val nodeCount: Int, val violationsCount: Int) : ParseResult
        data class Failure(val error: AdbTransportError) : ParseResult
    }

    fun parseToAuditJson(
        rawOutput: String,
        activityName: String,
        density: Float,
        screenWidthDp: Int,
        screenHeightDp: Int,
        minTouchTargetDp: Int = 48
    ): ParseResult {
        val xmlSlice = extractValidatedHierarchyXml(rawOutput)
            ?: return ParseResult.Failure(classifyXmlFailure(rawOutput))
        val safeDensity = if (density.isFinite() && density > 0f) density else 1.0f
        val nodes = extractNodes(xmlSlice, safeDensity)
            ?: return ParseResult.Failure(AdbTransportError.MalformedPayload("Invalid or overly deep UIAutomator XML"))

        val resolvedScreenW = resolveDimension(screenWidthDp, nodes.maxOfOrNull { it.rightDp }, 412)
        val resolvedScreenH = resolveDimension(screenHeightDp, nodes.maxOfOrNull { it.bottomDp }, 915)
        val rootPkg = nodes.firstOrNull { it.packageName.isNotBlank() }?.packageName ?: activityName

        val report = buildAuditReportJson(
            activity = activityName.ifBlank { rootPkg },
            density = safeDensity,
            screenWidthDp = resolvedScreenW,
            screenHeightDp = resolvedScreenH,
            minTouchTargetDp = minTouchTargetDp,
            nodes = nodes
        )
        val violations = nodes.count { it.isInteractive && (it.widthDp < minTouchTargetDp || it.heightDp < minTouchTargetDp) }
        return ParseResult.Success(prettyJson.encodeToString(JsonObject.serializer(), report), nodes.size, violations)
    }

    private fun resolveDimension(explicitDp: Int, maxNodeDp: Int?, fallbackDp: Int): Int =
        if (explicitDp > 0) explicitDp else maxNodeDp ?: fallbackDp

    private fun extractValidatedHierarchyXml(rawOutput: String): String? {
        if (rawOutput.length > MAX_PAYLOAD_CHARS) return null
        if (rawOutput.contains("<!DOCTYPE", ignoreCase = true) || rawOutput.contains("<!ENTITY", ignoreCase = true)) {
            return null
        }
        val hierarchyStart = rawOutput.indexOf("<hierarchy")
        val hierarchyEnd = rawOutput.lastIndexOf("</hierarchy>")
        if (hierarchyStart < 0 || hierarchyEnd <= hierarchyStart) return null
        return rawOutput.substring(hierarchyStart, hierarchyEnd + "</hierarchy>".length)
    }

    private fun classifyXmlFailure(rawOutput: String): AdbTransportError = when {
        rawOutput.length > MAX_PAYLOAD_CHARS -> AdbTransportError.MalformedPayload("UIAutomator XML exceeds 4 MB limit")
        rawOutput.contains("<!DOCTYPE", ignoreCase = true) || rawOutput.contains("<!ENTITY", ignoreCase = true) ->
            AdbTransportError.MalformedPayload("Rejected disallowed DOCTYPE/ENTITY XML")
        else -> AdbTransportError.MalformedPayload("Missing balanced <hierarchy> root in XML")
    }

    private data class StackFrame(
        val nodeIndex: Int,
        val label: String,
        val isScrollable: Boolean,
        val skipSubtree: Boolean = false,
        var childCounter: Int = 0
    )

    private fun extractNodes(xml: String, density: Float): List<ParsedXmlNode>? {
        val out = mutableListOf<ParsedXmlNode>()
        val stack = ArrayDeque<StackFrame>()
        var orderCounter = 0
        var pos = 0
        while (pos < xml.length) {
            val lt = xml.indexOf('<', pos)
            if (lt < 0) break
            val gt = findTagEnd(xml, lt + 1) ?: return null
            val tagBody = xml.substring(lt + 1, gt).trim()
            pos = gt + 1
            if (!dispatchXmlTag(tagBody, density, stack, out) { ++orderCounter }) return null
        }
        return out
    }

    private inline fun dispatchXmlTag(
        tagBody: String,
        density: Float,
        stack: ArrayDeque<StackFrame>,
        out: MutableList<ParsedXmlNode>,
        nextOrder: () -> Int
    ): Boolean {
        if (tagBody.isEmpty() || tagBody[0] == '?' || tagBody[0] == '!') return true
        if (tagBody[0] == '/') {
            popFrame(stack, out, nextOrder())
            return true
        }
        return processOpeningTag(tagBody, density, stack, out, nextOrder)
    }

    private inline fun processOpeningTag(
        tagBody: String,
        density: Float,
        stack: ArrayDeque<StackFrame>,
        out: MutableList<ParsedXmlNode>,
        nextOrder: () -> Int
    ): Boolean {
        val selfClosing = tagBody.endsWith("/")
        val cleanBody = if (selfClosing) tagBody.dropLast(1).trimEnd() else tagBody
        if (extractTagName(cleanBody) != "node") return true
        if (stack.size >= MAX_DEPTH) return false
        val parent = stack.lastOrNull()
        val attrs = resolveOpeningAttributes(cleanBody, parent, out.size)
        val isSubtreeSkipped = shouldSkipSubtree(parent, attrs)
        val nodeIdx = if (isSubtreeSkipped || out.size >= MAX_NODES) {
            -1
        } else {
            appendParsedNode(attrs, density, stack, out, nextOrder())
        }
        recordOpeningFrame(selfClosing, nodeIdx, isSubtreeSkipped, stack, out, nextOrder)
        return true
    }

    private fun resolveOpeningAttributes(cleanBody: String, parent: StackFrame?, parsedCount: Int): Map<String, String> =
        if (parsedCount >= MAX_NODES || parent?.skipSubtree == true) emptyMap() else parseAttributes(cleanBody)

    private fun shouldSkipSubtree(parent: StackFrame?, attrs: Map<String, String>): Boolean =
        parent?.skipSubtree == true || attrs["resource-id"].orEmpty().contains("flow_debugger_")

    private inline fun recordOpeningFrame(
        selfClosing: Boolean,
        nodeIdx: Int,
        isSubtreeSkipped: Boolean,
        stack: ArrayDeque<StackFrame>,
        out: MutableList<ParsedXmlNode>,
        nextOrder: () -> Int
    ) {
        if (nodeIdx < 0) {
            if (!selfClosing) {
                val parent = stack.lastOrNull()
                stack.addLast(StackFrame(-1, "", parent?.isScrollable == true, skipSubtree = isSubtreeSkipped))
            }
            return
        }
        if (selfClosing) {
            out[nodeIdx] = out[nodeIdx].copy(exitOrder = nextOrder())
            return
        }
        val parsed = out[nodeIdx]
        stack.addLast(StackFrame(nodeIdx, resolveFrameLabel(parsed), parsed.isScrollable, skipSubtree = false))
    }

    private fun resolveFrameLabel(parsed: ParsedXmlNode): String =
        parsed.resourceId.substringAfterLast('/')
            .ifBlank { parsed.contentDesc }
            .ifBlank { parsed.text }
            .ifBlank { parsed.breadcrumb.substringAfterLast(" > ") }

    private fun popFrame(stack: ArrayDeque<StackFrame>, out: MutableList<ParsedXmlNode>, exitOrder: Int) {
        val frame = stack.removeLastOrNull() ?: return
        if (frame.nodeIndex in out.indices) {
            out[frame.nodeIndex] = out[frame.nodeIndex].copy(exitOrder = exitOrder)
        }
    }

    private fun appendParsedNode(
        attrs: Map<String, String>,
        density: Float,
        stack: ArrayDeque<StackFrame>,
        out: MutableList<ParsedXmlNode>,
        enterOrder: Int
    ): Int {
        val resId = attrs["resource-id"].orEmpty()
        if (resId.contains("flow_debugger_")) return -1
        val bounds = parseBoundsPx(attrs["bounds"].orEmpty()) ?: return -1
        val leftDp = (bounds[0] / density).roundToInt()
        val topDp = (bounds[1] / density).roundToInt()
        val rightDp = (bounds[2] / density).roundToInt()
        val bottomDp = (bounds[3] / density).roundToInt()
        if (rightDp <= leftDp || bottomDp <= topDp) return -1

        val rawClass = attrs["class"].orEmpty().substringAfterLast('.').ifEmpty { "View" }
        val isPassword = attrs["password"] == "true"
        val rawText = decodeXmlEntities(attrs["text"].orEmpty()).take(MAX_TEXT_CHARS)
        val safeText = if (isPassword && rawText.isNotEmpty()) REDACTED_PASSWORD else rawText
        val contentDesc = decodeXmlEntities(attrs["content-desc"].orEmpty()).take(MAX_TEXT_CHARS)
        val shortResId = resId.substringAfterLast('/')
        val parent = stack.lastOrNull { it.nodeIndex >= 0 }
        val ordinal = parent?.let { it.childCounter++ } ?: 0
        val baseLabel = shortResId.ifBlank { contentDesc }.ifBlank { safeText }.ifBlank { "$rawClass#$ordinal" }
        val breadcrumb = buildBreadcrumb(stack, baseLabel)
        val isEditable = rawClass.contains("EditText", ignoreCase = true) || rawClass.contains("TextField", ignoreCase = true)
        val node = ParsedXmlNode(
            id = shortResId.ifBlank { contentDesc }.ifBlank { safeText }.ifBlank { "node_${out.size}" },
            className = rawClass,
            packageName = attrs["package"].orEmpty(),
            text = safeText,
            contentDesc = contentDesc,
            resourceId = resId,
            parentIndex = parent?.nodeIndex ?: -1,
            enterOrder = enterOrder,
            exitOrder = enterOrder,
            leftDp = leftDp,
            topDp = topDp,
            rightDp = rightDp,
            bottomDp = bottomDp,
            isClickable = attrs["clickable"] == "true",
            isLongClickable = attrs["long-clickable"] == "true",
            isFocusable = attrs["focusable"] == "true",
            isScrollable = attrs["scrollable"] == "true",
            isEditable = isEditable,
            isEnabled = attrs["enabled"] != "false",
            isPassword = isPassword,
            insideScrollable = stack.any { it.isScrollable },
            breadcrumb = breadcrumb
        )
        out.add(node)
        return out.lastIndex
    }

    private fun buildBreadcrumb(stack: ArrayDeque<StackFrame>, leaf: String): String {
        val tail = stack.filter { it.nodeIndex >= 0 }.takeLast(MAX_BREADCRUMB_SEGMENTS - 1).map { it.label }
        return (tail + leaf).joinToString(" > ")
    }

    private fun buildAuditReportJson(
        activity: String,
        density: Float,
        screenWidthDp: Int,
        screenHeightDp: Int,
        minTouchTargetDp: Int,
        nodes: List<ParsedXmlNode>
    ): JsonObject {
        val interactive = nodes.filter { it.isInteractive }
        val violationsCount = interactive.count { it.widthDp < minTouchTargetDp || it.heightDp < minTouchTargetDp }
        val defects = detectDefects(nodes, screenWidthDp, screenHeightDp)

        return buildJsonObject {
            put("activity", activity)
            put("density", density)
            put("screen_width_dp", screenWidthDp)
            put("screen_height_dp", screenHeightDp)
            put("target_threshold_dp", minTouchTargetDp)
            put("touch_target_violations_count", violationsCount)
            put("total_interactive_elements", interactive.size)
            put("total_views_inspected", nodes.size)
            put("schema_version", 2)
            put("audit_source", "uiautomator")
            put("capabilities", buildJsonArray { })
            put("layout_issues_count", defects.size)
            put("defects", defects)
            put("interactive_elements", buildInteractiveArray(interactive, minTouchTargetDp))
            put("views", buildViewsArray(nodes))
        }
    }

    private fun buildInteractiveArray(interactive: List<ParsedXmlNode>, minTouchTargetDp: Int): JsonArray =
        buildJsonArray {
            for (n in interactive) {
                val passes = n.widthDp >= minTouchTargetDp && n.heightDp >= minTouchTargetDp
                add(buildJsonObject {
                    put("id", n.id)
                    put("class", n.className)
                    put("width_dp", n.widthDp)
                    put("height_dp", n.heightDp)
                    put("passes_48dp", passes)
                    put("target_threshold_dp", minTouchTargetDp)
                    if (!passes) {
                        put("deficit_dp", buildJsonObject {
                            put("width_deficit", (minTouchTargetDp - n.widthDp).coerceAtLeast(0))
                            put("height_deficit", (minTouchTargetDp - n.heightDp).coerceAtLeast(0))
                        })
                        put("suggested_remediation", "Ensure touch target >= ${minTouchTargetDp}dp")
                    }
                    put("bounds_dp", boundsJson(n))
                    put("is_editable", n.isEditable)
                    put("actions", buildActionsArray(n))
                    put("node_path", n.breadcrumb)
                    if (n.contentDesc.isNotBlank()) put("content_desc", n.contentDesc)
                    if (n.text.isNotBlank()) put("text", n.text)
                })
            }
        }

    private fun buildViewsArray(nodes: List<ParsedXmlNode>): JsonArray =
        buildJsonArray {
            for (n in nodes) {
                add(buildJsonObject {
                    put("id", n.id)
                    put("class", n.className)
                    put("bounds_dp", boundsJson(n))
                    put("padding_dp", buildJsonObject {
                        put("left", 0); put("top", 0); put("right", 0); put("bottom", 0)
                    })
                    put("node_path", n.breadcrumb)
                    if (n.text.isNotBlank()) put("text", n.text)
                    if (n.contentDesc.isNotBlank()) put("content_desc", n.contentDesc)
                    put("is_clickable", n.isClickable)
                    if (n.parentIndex >= 0) put("parent_id", nodes[n.parentIndex].id)
                })
            }
        }

    private fun buildActionsArray(n: ParsedXmlNode): JsonArray = buildJsonArray {
        if (n.isClickable) add(kotlinx.serialization.json.JsonPrimitive("OnClick"))
        if (n.isScrollable) add(kotlinx.serialization.json.JsonPrimitive("ScrollBy"))
        if (n.isEditable) add(kotlinx.serialization.json.JsonPrimitive("SetText"))
    }

    private fun boundsJson(n: ParsedXmlNode): JsonObject = buildJsonObject {
        put("left", n.leftDp)
        put("top", n.topDp)
        put("right", n.rightDp)
        put("bottom", n.bottomDp)
        put("width", n.widthDp)
        put("height", n.heightDp)
    }

    private fun detectDefects(nodes: List<ParsedXmlNode>, screenW: Int, screenH: Int): JsonArray =
        buildJsonArray {
            for (n in nodes) {
                if (n.isInteractive && n.text.isBlank() && n.contentDesc.isBlank()) {
                    add(defectJson("missing_content_description", "warning", n, null, "Interactive control has no text or contentDescription", "Add contentDescription or visible label"))
                }
                if (!n.insideScrollable && (n.leftDp < 0 || n.topDp < 0 || n.rightDp > screenW || n.bottomDp > screenH)) {
                    add(defectJson("off_screen", "warning", n, null, "Element extends outside screen bounds (${screenW}x${screenH}dp)", "Constrain layout inside viewport or wrap in scrollable container"))
                }
            }
            addOverlapAndCrowdingDefects(nodes, this)
        }

    private fun addOverlapAndCrowdingDefects(nodes: List<ParsedXmlNode>, out: kotlinx.serialization.json.JsonArrayBuilder) {
        val candidates = nodes.filter { it.isInteractive || it.text.isNotBlank() }.sortedBy { it.leftDp }
        for (i in candidates.indices) {
            val a = candidates[i]
            for (j in i + 1 until candidates.size) {
                val b = candidates[j]
                if (b.leftDp >= a.rightDp + MIN_SIBLING_GAP_DP) break
                evaluateSiblingPairDefect(a, b, out)
            }
        }
    }

    private fun evaluateSiblingPairDefect(
        a: ParsedXmlNode,
        b: ParsedXmlNode,
        out: kotlinx.serialization.json.JsonArrayBuilder
    ) {
        if (isAncestorOrDescendant(a, b)) return
        val yOverlap = minOf(a.bottomDp, b.bottomDp) - maxOf(a.topDp, b.topDp)
        val xOverlap = minOf(a.rightDp, b.rightDp) - maxOf(a.leftDp, b.leftDp)
        if (xOverlap > 2 && yOverlap > 2) {
            out.add(defectJson("overlap", "error", a, b.id, "Overlaps '${b.id}' by ${xOverlap}x${yOverlap}dp", "Adjust layout constraints or spacing"))
            return
        }
        if (!a.isInteractive || !b.isInteractive || a.parentIndex != b.parentIndex) return
        appendCrowdingDefectIfApplicable(a, b, xOverlap, yOverlap, out)
    }

    private fun appendCrowdingDefectIfApplicable(
        a: ParsedXmlNode,
        b: ParsedXmlNode,
        xOverlap: Int,
        yOverlap: Int,
        out: kotlinx.serialization.json.JsonArrayBuilder
    ) {
        val xGap = b.leftDp - a.rightDp
        if (yOverlap > 0 && xGap in 0 until MIN_SIBLING_GAP_DP) {
            out.add(defectJson("sibling_crowding", "warning", a, b.id, "Adjacent interactive siblings separated by ${xGap}dp (< ${MIN_SIBLING_GAP_DP}dp)", "Increase spacing between interactive siblings to >= ${MIN_SIBLING_GAP_DP}dp"))
            return
        }
        if (xOverlap <= 0) return
        val (topNode, bottomNode) = if (a.topDp <= b.topDp) a to b else b to a
        val yGap = bottomNode.topDp - topNode.bottomDp
        if (yGap in 0 until MIN_SIBLING_GAP_DP) {
            out.add(defectJson("sibling_crowding", "warning", topNode, bottomNode.id, "Adjacent vertical interactive siblings separated by ${yGap}dp (< ${MIN_SIBLING_GAP_DP}dp)", "Increase vertical spacing between interactive siblings to >= ${MIN_SIBLING_GAP_DP}dp"))
        }
    }

    private fun isAncestorOrDescendant(a: ParsedXmlNode, b: ParsedXmlNode): Boolean =
        (a.enterOrder < b.enterOrder && b.exitOrder <= a.exitOrder) ||
            (b.enterOrder < a.enterOrder && a.exitOrder <= b.exitOrder)

    private fun defectJson(
        type: String,
        severity: String,
        node: ParsedXmlNode,
        relatedId: String?,
        message: String,
        remediation: String
    ): JsonObject = buildJsonObject {
        put("type", type)
        put("severity", severity)
        put("element_id", node.id)
        put("node_path", node.breadcrumb)
        put("bounds_dp", boundsJson(node))
        if (relatedId != null) put("related_element_id", relatedId)
        put("message", message)
        put("suggested_remediation", remediation)
    }

    private fun findTagEnd(xml: String, start: Int): Int? {
        var quote: Char = '\u0000'
        var i = start
        while (i < xml.length) {
            val c = xml[i]
            if (quote == '\u0000') {
                if (c == '"' || c == '\'') quote = c
                else if (c == '>') return i
            } else if (c == quote) {
                quote = '\u0000'
            }
            i++
        }
        return null
    }

    private fun extractTagName(cleanBody: String): String {
        var i = 0
        while (i < cleanBody.length && !cleanBody[i].isWhitespace()) i++
        return cleanBody.substring(0, i)
    }

    private fun parseAttributes(cleanBody: String): Map<String, String> {
        val attrs = HashMap<String, String>()
        var i = skipWhitespace(cleanBody, extractTagName(cleanBody).length)
        while (i < cleanBody.length) {
            val eqIdx = cleanBody.indexOf('=', i)
            if (eqIdx < 0) break
            val key = cleanBody.substring(i, eqIdx).trim()
            val quoteIdx = skipWhitespace(cleanBody, eqIdx + 1)
            if (quoteIdx >= cleanBody.length) break
            val q = cleanBody[quoteIdx]
            if (q != '"' && q != '\'') break
            val valEnd = cleanBody.indexOf(q, quoteIdx + 1)
            if (valEnd < 0) break
            attrs[key] = cleanBody.substring(quoteIdx + 1, valEnd)
            i = skipWhitespace(cleanBody, valEnd + 1)
        }
        return attrs
    }

    private fun skipWhitespace(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    private fun parseBoundsPx(raw: String): IntArray? {
        if (!raw.startsWith("[")) return null
        val nums = IntArray(4)
        var numIdx = 0
        var i = 0
        while (i < raw.length && numIdx < 4) {
            val ch = raw[i]
            if (ch == '-' || ch in '0'..'9') {
                val end = findNumberEnd(raw, i + 1)
                nums[numIdx++] = raw.substring(i, end).toIntOrNull() ?: return null
                i = end
            } else {
                i++
            }
        }
        return if (numIdx == 4) nums else null
    }

    private fun findNumberEnd(raw: String, start: Int): Int {
        var i = start
        while (i < raw.length && raw[i] in '0'..'9') i++
        return i
    }

    private fun decodeXmlEntities(raw: String): String {
        if (!raw.contains('&')) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val consumed = appendDecodedOrRawChar(raw, i, sb)
            i += consumed
        }
        return sb.toString()
    }

    private fun appendDecodedOrRawChar(raw: String, index: Int, sb: StringBuilder): Int {
        val ch = raw[index]
        if (ch == '&') {
            val semi = raw.indexOf(';', index + 1)
            if (semi in (index + 2)..(index + 12)) {
                val decoded = decodeSingleEntity(raw.substring(index + 1, semi))
                if (decoded != null) {
                    sb.append(decoded)
                    return semi - index + 1
                }
            }
        }
        sb.append(ch)
        return 1
    }

    private fun decodeSingleEntity(entity: String): String? = when {
        entity == "amp" -> "&"
        entity == "lt" -> "<"
        entity == "gt" -> ">"
        entity == "quot" -> "\""
        entity == "apos" -> "'"
        entity.startsWith("#x") || entity.startsWith("#X") ->
            entity.substring(2).toIntOrNull(16)?.let(::codePointToUtf16String)
        entity.startsWith("#") ->
            entity.substring(1).toIntOrNull()?.let(::codePointToUtf16String)
        else -> null
    }

    private fun codePointToUtf16String(cp: Int): String? {
        if (cp <= 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) return null
        if (cp <= 0xFFFF) return Char(cp).toString()
        val offset = cp - 0x10000
        val high = Char(0xD800 + (offset ushr 10))
        val low = Char(0xDC00 + (offset and 0x3FF))
        return "$high$low"
    }
}
