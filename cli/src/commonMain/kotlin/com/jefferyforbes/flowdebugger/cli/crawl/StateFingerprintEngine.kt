package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Two-tier state fingerprinting engine combining 4dp-quantized structural geometry with
 * volatile-digit/clock-scrubbed text content hashes to avoid spurious state explosions.
 */
internal object StateFingerprintEngine {

    private const val GRID_QUANTUM_DP = 4
    private const val FNV_OFFSET_BASIS = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L

    private val TIME_REGEX = Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b""")
    private val STEP_PAGE_REGEX = Regex("""\b(?:step|page)\s+\d+(?:\s+of\s+\d+)?\b""", RegexOption.IGNORE_CASE)
    private val NUMBER_REGEX = Regex("""\d+""")

    data class Fingerprint(
        val structuralHash: String,
        val contentHash: String,
        val combinedHash: String
    )

    fun fingerprint(
        activityName: String,
        screenWidthDp: Int,
        screenHeightDp: Int,
        elements: List<CrawlElement>,
        environment: Map<String, String> = emptyMap()
    ): Fingerprint {
        val structural = computeStructuralHash(activityName, screenWidthDp, screenHeightDp, elements, environment)
        val content = computeContentHash(elements)
        val combined = fnv1a64Hex("$structural|$content")
        return Fingerprint(structuralHash = structural, contentHash = content, combinedHash = combined)
    }

    fun computeStructuralHash(
        activityName: String,
        screenWidthDp: Int,
        screenHeightDp: Int,
        elements: List<CrawlElement>,
        environment: Map<String, String> = emptyMap()
    ): String {
        val sortedSigs = elements
            .map { elem ->
                val ql = quantizeDp(elem.leftDp)
                val qt = quantizeDp(elem.topDp)
                val qw = quantizeDp(elem.widthDp)
                val qh = quantizeDp(elem.heightDp)
                "${elem.id}|${elem.className}|$ql,$qt,$qw,$qh"
            }
            .sorted()
            .joinToString(";")
        val base = "$activityName|$screenWidthDp|$screenHeightDp|$sortedSigs"
        val raw = if (environment.isEmpty()) {
            base
        } else {
            val envSuffix = environment.entries
                .sortedBy { it.key }
                .joinToString("|") { (k, v) -> "env:$k=$v" }
            "$base|$envSuffix"
        }
        return fnv1a64Hex(raw)
    }

    fun computeContentHash(elements: List<CrawlElement>): String {
        val sortedContent = elements
            .map { elem ->
                val normText = scrubVolatileTokens(elem.text)
                val normDesc = scrubVolatileTokens(elem.contentDesc)
                "${elem.id}|$normText|$normDesc"
            }
            .sorted()
            .joinToString(";")
        return fnv1a64Hex(sortedContent)
    }

    internal fun quantizeDp(valueDp: Int): Int {
        val half = GRID_QUANTUM_DP / 2
        val adjusted = if (valueDp >= 0) valueDp + half else valueDp - half
        return (adjusted / GRID_QUANTUM_DP) * GRID_QUANTUM_DP
    }

    internal fun scrubVolatileTokens(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val withoutTimes = TIME_REGEX.replace(raw.trim(), "<TIME>")
        val protectedSteps = ArrayList<String>()
        val maskedSteps = STEP_PAGE_REGEX.replace(withoutTimes) { match ->
            val idx = protectedSteps.size
            protectedSteps.add(match.value)
            "\u0001STEP_${alphaTag(idx)}\u0001"
        }
        val scrubbedNumbers = NUMBER_REGEX.replace(maskedSteps, "<N>")
        var restored = scrubbedNumbers
        for (idx in protectedSteps.indices) {
            restored = restored.replace("\u0001STEP_${alphaTag(idx)}\u0001", protectedSteps[idx])
        }
        return restored
    }

    private fun alphaTag(index: Int): String =
        index.toString(16).map { ch -> 'A' + ch.digitToInt(16) }.joinToString("")

    internal fun fnv1a64Hex(input: String): String {
        var hash = FNV_OFFSET_BASIS
        for (ch in input) {
            hash = hash xor ch.code.toLong()
            hash *= FNV_PRIME
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }
}
