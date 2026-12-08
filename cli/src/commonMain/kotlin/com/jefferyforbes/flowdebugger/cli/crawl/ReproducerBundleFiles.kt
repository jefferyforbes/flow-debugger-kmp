package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Relative artifact file names contained inside a reproducer bundle directory.
 */
@Serializable
data class ReproducerBundleFiles(
    @SerialName("flow") val flow: String = "flow.json",
    @SerialName("semantics") val semantics: String = "semantics.json",
    @SerialName("capture") val capture: String? = null,
    @SerialName("logs") val logs: String = "logs.txt",
    @SerialName("manifest") val manifest: String = "bundle.json",
    @SerialName("test") val test: String? = null
)
