package com.jefferyforbes.flowdebugger.telemetry

/**
 * Shared key and value sanitizer preventing tokens, credentials, JWTs, URL userinfo,
 * and sensitive query parameters from leaking through telemetry or diagnostics endpoints.
 */
internal object TelemetrySanitizer {

    const val MAX_ATTRIBUTE_VALUE_LEN: Int = 512

    private val SENSITIVE_KEY_TOKENS = setOf(
        "authorization",
        "cookie",
        "set-cookie",
        "token",
        "password",
        "passwd",
        "secret",
        "api_key",
        "api-key",
        "apikey",
        "x-api-key",
        "x-flowdebugger-token",
        "jwt",
        "bearer",
        "credential",
        "private_key",
        "private-key",
        "session",
        "email",
        "phone",
        "ssn"
    )

    private val BEARER_REGEX = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+")
    private val JWT_REGEX = Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b")
    private val URL_USERINFO_REGEX = Regex("(?i)(https?://)[^/\\s@]+@")
    private val QUERY_SECRET_REGEX = Regex("(?i)([?&](?:access_token|token|api_key|api-key|apikey|secret|password|session_token|key)=)[^&\\s]+")

    fun sanitizeText(raw: String, maxLen: Int = MAX_ATTRIBUTE_VALUE_LEN): String {
        if (raw.isEmpty()) return raw
        val redacted = raw
            .replace(BEARER_REGEX, "Bearer [REDACTED]")
            .replace(JWT_REGEX, "[REDACTED_JWT]")
            .replace(URL_USERINFO_REGEX, "$1[REDACTED]@")
            .replace(QUERY_SECRET_REGEX, "$1[REDACTED]")
        return redacted.take(maxLen)
    }

    fun sanitizeAttributes(attributes: Map<String, String>): Map<String, String> {
        if (attributes.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>(attributes.size)
        for ((k, v) in attributes) {
            val lower = k.lowercase()
            val isSensitive = SENSITIVE_KEY_TOKENS.any { token -> lower.contains(token) }
            result[k] = if (isSensitive) "[REDACTED]" else sanitizeText(v)
        }
        return result
    }
}
