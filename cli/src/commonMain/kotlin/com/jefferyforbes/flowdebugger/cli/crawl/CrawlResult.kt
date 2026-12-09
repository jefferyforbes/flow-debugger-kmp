package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Summary outcome of an autonomous crawler execution including discovered graph and violation counts.
 */
@Serializable
data class CrawlResult(
    @SerialName("graph") val graph: CrawlStateGraph,
    @SerialName("total_steps_executed") val totalStepsExecuted: Int,
    @SerialName("total_states_discovered") val totalStatesDiscovered: Int,
    @SerialName("total_violations_count") val totalViolationsCount: Int,
    @SerialName("is_success") val isSuccess: Boolean,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("reproducer_bundles") val reproducerBundles: List<ReproducerBundleInfo> = emptyList(),
    @SerialName("quarantined_flakes") val quarantinedFlakes: List<CrawlFlakeRecord> = emptyList(),
    @SerialName("retried_transitions_count") val retriedTransitionsCount: Int = 0,
    @SerialName("fault_matrix_results") val faultMatrixResults: List<FaultMatrixOutcome> = emptyList(),
    @SerialName("config_matrix_results") val configMatrixResults: List<ConfigMatrixOutcome> = emptyList()
)
