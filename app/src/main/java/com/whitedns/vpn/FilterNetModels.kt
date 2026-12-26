package com.whitedns.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class FilterNetProgress(
    val scanId: String,
    val stage: String,
    val percent: Int,
    val detail: String,
)

data class FilterNetSummary(
    val rootCauseVerdict: String,
    val healthScore: Int,
    val censorshipSeverity: String,
    val dnsSpoofed: Boolean,
    val httpsRrStripped: Boolean,
    val dotBlocked: Boolean,
    val quicBlocked: Boolean,
    val domainDohBlocked: Boolean,
    val bareIpDohWorks: Boolean,
    val cloudflare1111H1Broken: Boolean,
    val workingBareIpDoh: List<String>,
    val sniResetConfirmed: Boolean,
    val inlineHttp302Injected: Boolean,
    val antiFragTrapDetected: Boolean,
    val caseSensitiveSniFilter: Boolean,
    val tcp53CleanFallback: Boolean,
    val cleanTcp53Servers: List<String>,
    val altPortsBlocked: Boolean,
    val bestEvasionMethod: String,
    val dpiFingerprint: List<String>,
    val workingEvasions: List<String>,
    val blockedEvasions: List<String>,
    val fastlyStalledCount: Int,
    val fastlyAllStalled: Boolean,
    val fastlyHealthyPop: String,
    val cloudBlockedCount: Int,
    val cloudTotalCount: Int,
    val recommendedProtocols: List<String>,
    val recommendedFragment: String,
    val recommendedDns: String,
    val headlineFa: String,
    val headlineEn: String,
    val findingsFa: List<String>,
    val findingsEn: List<String>,
    val aggressivePlaybookFa: List<String>,
    val aggressivePlaybookEn: List<String>,
) {
    fun headline(isPersian: Boolean): String =
        if (isPersian) headlineFa.ifBlank { headlineEn } else headlineEn.ifBlank { headlineFa }

    fun findings(isPersian: Boolean): List<String> =
        if (isPersian) findingsFa.ifEmpty { findingsEn } else findingsEn.ifEmpty { findingsFa }

    fun aggressivePlaybook(isPersian: Boolean): List<String> =
        if (isPersian) aggressivePlaybookFa.ifEmpty { aggressivePlaybookEn } else aggressivePlaybookEn.ifEmpty { aggressivePlaybookFa }

    val isSevere: Boolean
        get() = censorshipSeverity.equals("HIGH", ignoreCase = true) ||
            censorshipSeverity.equals("EXTREME", ignoreCase = true) ||
            censorshipSeverity.equals("CRITICAL", ignoreCase = true)

    val isCritical: Boolean
        get() = censorshipSeverity.equals("EXTREME", ignoreCase = true) ||
            censorshipSeverity.equals("CRITICAL", ignoreCase = true)

    val isClean: Boolean
        get() = rootCauseVerdict == "CLEAN_UNFILTERED_CONNECTION" ||
            (healthScore >= 85 && !dnsSpoofed && !sniResetConfirmed && !quicBlocked && !antiFragTrapDetected)
}

data class FilterNetProtocolMetrics(
    val port443Ok: Boolean,
    val port853Ok: Boolean,
    val port2083Ok: Boolean,
    val port8443Ok: Boolean,
    val port51820Ok: Boolean,
    val dot1111Ok: Boolean,
    val dotAdguardOk: Boolean,
    val quicCf443Ok: Boolean,
    val doqAdguardOk: Boolean,
    val dohIp1111Ok: Boolean,
    val dohIp1111H2Ok: Boolean,
    val dohIp8888Ok: Boolean,
    val dohIp9999Ok: Boolean,
    val dohIpAdguardOk: Boolean,
    val dohDomainCfOk: Boolean,
    val dohDomainGoogleOk: Boolean,
) {
    val anyDotWorks: Boolean get() = dot1111Ok || dotAdguardOk
    val anyBareIpDohWorks: Boolean get() = dohIp1111Ok || dohIp1111H2Ok || dohIp8888Ok || dohIp9999Ok || dohIpAdguardOk
}

data class FilterNetReport(
    val reportId: String,
    val generatedAtUtc: String,
    val region: String,
    val regionLabelEn: String,
    val regionLabelFa: String,
    val lang: String,
    val sourceIp: String,
    val cloudflareHttpsOk: Boolean,
    val cloudflareHttpsStatus: Int,
    val summary: FilterNetSummary,
    val protocols: FilterNetProtocolMetrics,
    val rawReportJson: String,
    val htmlPath: String = "",
    val isPartial: Boolean = false,
    val capturedAtEpochMs: Long = 0L,
    val networkFingerprint: String = "",
    val domesticDownloadMbps: Double = 0.0,
    val internationalDownloadMbps: Double = 0.0,
    val domesticPingMs: Double = 0.0,
    val internationalPingMs: Double = 0.0,
) {
    fun shortDiagnosticLine(): String {
        val flags = buildList {
            if (summary.dnsSpoofed) add("dns-spoof")
            if (summary.sniResetConfirmed) add("sni-rst")
            if (summary.antiFragTrapDetected) add("anti-frag-trap")
            if (summary.httpsRrStripped) add("https-rr-strip")
            if (summary.quicBlocked) add("quic-blk")
            if (summary.dotBlocked) add("dot-blk")
            if (summary.altPortsBlocked) add("alt-ports-blk")
            if (isPartial) add("partial")
        }.joinToString(",")
        return "FilterNet v2.5.1 region=$region score=${summary.healthScore} " +
            "severity=${summary.censorshipSeverity} verdict=${summary.rootCauseVerdict} " +
            "evasion=${summary.bestEvasionMethod} flags=[$flags]"
    }
}

object FilterNetJsonParser {
    val DEFAULT_REGIONS = listOf("ir", "global", "ru", "cn", "tr", "af", "br", "id")

    fun parseEnvelope(
        envelopeJson: String,
        networkFingerprint: String = "",
        capturedAtEpochMs: Long = System.currentTimeMillis(),
    ): FilterNetReport {
        val envelope = JSONObject(envelopeJson)
        val reportObj = envelope.optJSONObject("report")
            ?: throw IllegalArgumentException("FilterNet envelope missing report")
        return parseReport(
            reportObj = reportObj,
            isPartial = envelope.optBoolean("partial", false),
            networkFingerprint = networkFingerprint,
            capturedAtEpochMs = capturedAtEpochMs,
        )
    }

    fun parseReportJson(
        reportJson: String,
        isPartial: Boolean = false,
        networkFingerprint: String = "",
        capturedAtEpochMs: Long = System.currentTimeMillis(),
    ): FilterNetReport = parseReport(
        reportObj = JSONObject(reportJson),
        isPartial = isPartial,
        networkFingerprint = networkFingerprint,
        capturedAtEpochMs = capturedAtEpochMs,
    )

    private fun parseReport(
        reportObj: JSONObject,
        isPartial: Boolean,
        networkFingerprint: String,
        capturedAtEpochMs: Long,
    ): FilterNetReport {
        val summaryObj = reportObj.optJSONObject("summary") ?: JSONObject()
        val protocolsObj = reportObj.optJSONObject("protocols") ?: JSONObject()
        val cfObj = reportObj.optJSONObject("cloudflare_https") ?: JSONObject()
        val speedObj = reportObj.optJSONObject("speedtest") ?: JSONObject()
        val domSpeedObj = speedObj.optJSONObject("domestic") ?: JSONObject()
        val intlSpeedObj = speedObj.optJSONObject("international") ?: JSONObject()
        val domTierObj = speedObj.optJSONObject("domestic_tier") ?: JSONObject()
        val extTierObj = speedObj.optJSONObject("foreign_tier") ?: JSONObject()

        val summary = FilterNetSummary(
            rootCauseVerdict = summaryObj.optString("root_cause_verdict", "UNKNOWN"),
            healthScore = summaryObj.optInt("health_score", 0),
            censorshipSeverity = summaryObj.optString("censorship_severity", "UNKNOWN"),
            dnsSpoofed = summaryObj.optBoolean("dns_spoofed", false),
            httpsRrStripped = summaryObj.optBoolean("https_rr_stripped", false),
            dotBlocked = summaryObj.optBoolean("dot_blocked", false),
            quicBlocked = summaryObj.optBoolean("quic_blocked", false),
            domainDohBlocked = summaryObj.optBoolean("domain_doh_blocked", false),
            bareIpDohWorks = summaryObj.optBoolean("bare_ip_doh_works", false),
            cloudflare1111H1Broken = summaryObj.optBoolean("cloudflare_1111_h1_broken", false),
            workingBareIpDoh = summaryObj.optJSONArray("working_bare_ip_doh").toStringList(),
            sniResetConfirmed = summaryObj.optBoolean("sni_reset_confirmed", false),
            inlineHttp302Injected = summaryObj.optBoolean("inline_http302_injected", false),
            antiFragTrapDetected = summaryObj.optBoolean("anti_frag_trap_detected", false),
            caseSensitiveSniFilter = summaryObj.optBoolean("case_sensitive_sni_filter", false),
            tcp53CleanFallback = summaryObj.optBoolean("tcp53_clean_fallback", false),
            cleanTcp53Servers = summaryObj.optJSONArray("clean_tcp53_servers").toStringList(),
            altPortsBlocked = summaryObj.optBoolean("alt_ports_blocked", false),
            bestEvasionMethod = summaryObj.optString("best_evasion_method", "none_needed"),
            dpiFingerprint = summaryObj.optJSONArray("dpi_fingerprint").toStringList(),
            workingEvasions = summaryObj.optJSONArray("working_evasions").toStringList(),
            blockedEvasions = summaryObj.optJSONArray("blocked_evasions").toStringList(),
            fastlyStalledCount = summaryObj.optInt("fastly_stalled_count", 0),
            fastlyAllStalled = summaryObj.optBoolean("fastly_all_stalled", false),
            fastlyHealthyPop = summaryObj.optString("fastly_healthy_pop", ""),
            cloudBlockedCount = summaryObj.optInt("cloud_blocked_count", 0),
            cloudTotalCount = summaryObj.optInt("cloud_total_count", 0),
            recommendedProtocols = summaryObj.optJSONArray("recommended_protocols").toStringList(),
            recommendedFragment = summaryObj.optString("recommended_fragment", "none"),
            recommendedDns = summaryObj.optString("recommended_dns", ""),
            headlineFa = summaryObj.optString("headline_fa", ""),
            headlineEn = summaryObj.optString("headline_en", ""),
            findingsFa = summaryObj.optJSONArray("findings_fa").toStringList(),
            findingsEn = summaryObj.optJSONArray("findings_en").toStringList(),
            aggressivePlaybookFa = summaryObj.optJSONArray("aggressive_playbook_fa").toStringList(),
            aggressivePlaybookEn = summaryObj.optJSONArray("aggressive_playbook_en").toStringList(),
        )

        val protocols = FilterNetProtocolMetrics(
            port443Ok = protocolsObj.optJSONObject("portquiz_443")?.optBoolean("ok", false) == true,
            port853Ok = protocolsObj.optJSONObject("portquiz_853")?.optBoolean("ok", false) == true,
            port2083Ok = protocolsObj.optJSONObject("portquiz_2083")?.optBoolean("ok", false) == true,
            port8443Ok = protocolsObj.optJSONObject("portquiz_8443")?.optBoolean("ok", false) == true,
            port51820Ok = protocolsObj.optJSONObject("portquiz_51820")?.optBoolean("ok", false) == true,
            dot1111Ok = protocolsObj.optJSONObject("dot_1111")?.optBoolean("tls_ok", false) == true,
            dotAdguardOk = protocolsObj.optJSONObject("dot_adguard")?.optBoolean("tls_ok", false) == true,
            quicCf443Ok = protocolsObj.optJSONObject("quic_cf_443")?.optBoolean("ok", false) == true,
            doqAdguardOk = protocolsObj.optJSONObject("doq_adguard_853")?.optBoolean("ok", false) == true,
            dohIp1111Ok = protocolsObj.optJSONObject("doh_ip_1111")?.optBoolean("ok", false) == true,
            dohIp1111H2Ok = protocolsObj.optJSONObject("doh_ip_1111_h2")?.optBoolean("ok", false) == true,
            dohIp8888Ok = protocolsObj.optJSONObject("doh_ip_8888")?.optBoolean("ok", false) == true,
            dohIp9999Ok = protocolsObj.optJSONObject("doh_ip_9999")?.optBoolean("ok", false) == true,
            dohIpAdguardOk = protocolsObj.optJSONObject("doh_ip_adguard")?.optBoolean("ok", false) == true,
            dohDomainCfOk = protocolsObj.optJSONObject("doh_domain_cf")?.optBoolean("ok", false) == true,
            dohDomainGoogleOk = protocolsObj.optJSONObject("doh_domain_google")?.optBoolean("ok", false) == true,
        )

        return FilterNetReport(
            reportId = reportObj.optString("report_id", "FN-${capturedAtEpochMs / 1000}"),
            generatedAtUtc = reportObj.optString("generated_at_utc", ""),
            region = reportObj.optString("region", "global"),
            regionLabelEn = reportObj.optString("region_label_en", ""),
            regionLabelFa = reportObj.optString("region_label_fa", ""),
            lang = reportObj.optString("lang", "fa"),
            sourceIp = reportObj.optString("source_ip", "default"),
            cloudflareHttpsOk = cfObj.optBoolean("ok", false),
            cloudflareHttpsStatus = cfObj.optInt("http_code", cfObj.optInt("status", 0)),
            summary = summary,
            protocols = protocols,
            rawReportJson = reportObj.toString(),
            htmlPath = reportObj.optString("html_path", ""),
            isPartial = isPartial,
            capturedAtEpochMs = capturedAtEpochMs,
            networkFingerprint = networkFingerprint,
            domesticDownloadMbps = domSpeedObj.optDouble("download_mbps", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            internationalDownloadMbps = intlSpeedObj.optDouble("download_mbps", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            domesticPingMs = domTierObj.optDouble("median_ms", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            internationalPingMs = extTierObj.optDouble("median_ms", 0.0).takeIf { !it.isNaN() } ?: 0.0,
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null || length() == 0) return emptyList()
        return buildList(length()) {
            for (i in 0 until length()) {
                val value = optString(i).trim()
                if (value.isNotEmpty()) add(value)
            }
        }
    }
}

data class SmartAdaptiveSettings(
    val enabled: Boolean = true,
    val region: String = "ir",
    val allowCleanIpRescue: Boolean = true,
)

class SmartAdaptivePreferenceStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(): SmartAdaptiveSettings = SmartAdaptiveSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, true),
        region = prefs.getString(KEY_REGION, "ir")?.takeIf(String::isNotBlank) ?: "ir",
        allowCleanIpRescue = prefs.getBoolean(KEY_ALLOW_CLEAN_IP_RESCUE, true),
    )

    fun saveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun saveRegion(region: String) {
        val clean = region.trim().lowercase().ifBlank { "ir" }
        prefs.edit().putString(KEY_REGION, clean).apply()
    }

    fun saveAllowCleanIpRescue(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_CLEAN_IP_RESCUE, enabled).apply()
    }

    companion object {
        const val PREFS_NAME = "white_dns_smart_adaptive"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_REGION = "region"
        private const val KEY_ALLOW_CLEAN_IP_RESCUE = "allow_clean_ip_rescue"
    }
}

internal fun DefaultNetworkCandidate?.primaryIpv4DnsOrEmpty(): String {
    if (this == null) return ""
    val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    return dnsServers
        .asSequence()
        .map { it.trim() }
        .filterNot { it.startsWith("[") }
        .map { it.substringBefore(":") }
        .firstOrNull { ip -> ipv4Regex.matches(ip) && !ip.startsWith("127.") }
        .orEmpty()
}
