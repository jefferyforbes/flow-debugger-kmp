package com.jefferyforbes.flowdebugger.cli.compare.record

/**
 * Typed failure thrown when executing or verifying a step in a journey specification fails.
 */
internal class JourneyStepFailure(
    val stepName: String,
    val stepIndex: Int,
    val kind: FailureKind,
    message: String
) : IllegalStateException(message) {

    enum class FailureKind {
        NOT_FOUND,
        OCCLUDED,
        UNSETTLED,
        INPUT_REJECTED,
        ASSERTION_FAILED,
        TIMEOUT
    }
}
