package com.appactor.android.managers

import com.appactor.android.models.AppActorAttributeValue
import com.appactor.android.models.AppActorAttribution
import java.net.URLDecoder

internal object AttributionUrl {
    private val clicks = listOf("ttclid", "gclid", "gbraid", "wbraid", "fbclid")
    private val utms = setOf("utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id")
    private val clickPattern = Regex("[A-Za-z0-9._~-]+")
    private val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    fun parse(url: String): Map<String, String> {
        if (url.length > 8192 || !scheme.containsMatchIn(url)) return emptyMap()
        val query = url.substringBefore('#').substringAfter('?', "")
        return parseQuery(query)
    }

    fun parseQuery(query: String): Map<String, String> {
        if (query.length > 8192) return emptyMap()
        val fields = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=')
            if (key in fields || (key !in clicks && key !in utms)) continue
            val decoded = try {
                URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            } catch (_: IllegalArgumentException) {
                continue
            }
            // Reject malformed UTF-16 without dropping valid supplementary characters.
            if (decoded.any { it.isISOControl() || it == '\uFFFD' || it == '\u200B' || it == '\uFEFF' } ||
                decoded.codePoints().anyMatch { it in 0xD800..0xDFFF }
            ) continue
            val value = decoded.trim()
            val limit = when (key) {
                "utm_source" -> 64
                "utm_id" -> 120
                else -> 255
            }
            if (value.isEmpty() || value.length > limit || (key in clicks && !clickPattern.matches(value))) continue
            fields[key] = value
        }
        return fields
    }

    fun identifiers(fields: Map<String, String>, timestampMs: Long = System.currentTimeMillis()): Map<String, String> =
        buildMap {
            putAll(fields.filterKeys { it in clicks && it != "fbclid" })
            fields["fbclid"]?.let { put("fbc", "fb.1.$timestampMs.$it") }
        }

    fun attribution(fields: Map<String, String>) = AppActorAttribution(
        provider = "deep_link",
        network = fields["utm_source"] ?: "deep_link",
        providerName = fields["utm_source"] ?: "deep_link",
        source = fields["utm_source"] ?: "deep_link",
        medium = fields["utm_medium"],
        campaignId = fields["utm_id"],
        campaign = fields["utm_campaign"],
        keyword = fields["utm_term"],
        creative = fields["utm_content"],
        clickId = clicks.firstNotNullOfOrNull { fields[it] },
        metadata = fields["fbclid"]?.let { mapOf("fbclid" to AppActorAttributeValue.string(it)) }.orEmpty(),
    )
}
