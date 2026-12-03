package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Classification of the failure condition that triggered emission of a self-contained reproducer bundle.
 */
@Serializable
enum class ReproducerReason {
    @SerialName("crash")
    Crash,

    @SerialName("anr")
    Anr,

    @SerialName("touch_violation")
    TouchViolation;

    fun wireName(): String = when (this) {
        Crash -> "crash"
        Anr -> "anr"
        TouchViolation -> "touch_violation"
    }
}
