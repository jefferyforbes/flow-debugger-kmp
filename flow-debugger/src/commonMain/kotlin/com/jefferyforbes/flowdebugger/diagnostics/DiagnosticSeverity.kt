package com.jefferyforbes.flowdebugger.diagnostics

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@Serializable
@OptIn(ExperimentalSerializationApi::class)
enum class DiagnosticSeverity {
    @JsonNames("INFO")
    @SerialName("info")
    Info,

    @JsonNames("WARNING")
    @SerialName("warning")
    Warning,

    @JsonNames("ERROR")
    @SerialName("error")
    Error
}
