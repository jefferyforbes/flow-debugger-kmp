package com.jefferyforbes.flowdebugger.cli.compare.evidence

/** Touch-target and bounds evidence for one journey step, derived from before/after audit JSON. */
data class StepEvidence(
    val beforeViolations: Int?,
    val afterViolations: Int?,
    val changedBounds: Int,
    val comparedElements: Int,
) {
    /** Human-readable sentence appended to callout text, or null when no layout evidence exists. */
    fun toCalloutText(): String? {
        if (afterViolations == null && beforeViolations == null) return null
        val b = beforeViolations?.toString() ?: "n/a"
        val a = afterViolations?.toString() ?: "n/a"
        return "Touch-target violations: $b -> $a. Bounds changed on $changedBounds of $comparedElements elements."
    }
}
