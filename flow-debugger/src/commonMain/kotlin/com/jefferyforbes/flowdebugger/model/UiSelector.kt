package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Selector criteria used to locate an on-screen UI element across Views, Compose Semantics,
 * and UIAutomator dumps.
 */
@Serializable
data class UiSelector(
    @SerialName("test_tag") val testTag: String? = null,
    @SerialName("resource_id") val resourceId: String? = null,
    @SerialName("content_desc") val contentDesc: String? = null,
    @SerialName("text") val text: String? = null,
    @SerialName("class_name") val className: String? = null,
    @SerialName("exact_text") val exactText: Boolean = true,
    @SerialName("index") val index: Int = 0
)
