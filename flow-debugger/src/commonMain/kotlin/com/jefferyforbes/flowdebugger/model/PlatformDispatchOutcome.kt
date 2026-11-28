package com.jefferyforbes.flowdebugger.model

/**
 * Typed outcome of dispatching a [FlowStep] to a platform runtime.
 */
sealed interface PlatformDispatchOutcome {
    /** Step was successfully handed off or executed. */
    data object Dispatched : PlatformDispatchOutcome

    /** Step type is not supported on this platform without a custom host handler. */
    data class Unsupported(
        val stepType: StepType,
        val capabilities: PlatformCapabilities,
        val reason: String
    ) : PlatformDispatchOutcome

    /** Step dispatch failed at runtime. */
    data class Failed(
        val stepType: StepType,
        val reason: String
    ) : PlatformDispatchOutcome
}
