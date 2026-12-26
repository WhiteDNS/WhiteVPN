package com.whitedns.vpn

import android.content.Context
import java.util.Locale

sealed interface AdaptiveFragmentDecision {
    data object KeepUserSetting : AdaptiveFragmentDecision
    data object SuppressFragmentTrap : AdaptiveFragmentDecision
    data class EnablePreset(val presetIndex: Int, val safe: Boolean = true) : AdaptiveFragmentDecision
}

internal data class AdaptiveSessionTuning(
    val dnsOverride: DnsRuntimeSettings? = null,
    val fragmentDecision: AdaptiveFragmentDecision = AdaptiveFragmentDecision.KeepUserSetting,
    val autoEchOverride: Boolean? = null,
    val deprioritizeUdpProxies: Boolean = false,
    val preferPort443Only: Boolean = false,
    val preferCloudflareCleanIpRescue: Boolean = false,
) {
    fun applyTo(base: SessionPlanPreferences): SessionPlanPreferences {
        val nextDns = if (base.dns.mode == DnsPrivacyMode.Automatic && dnsOverride != null) {
            dnsOverride
        } else {
            base.dns
        }
        val nextFragments = when (val decision = fragmentDecision) {
            AdaptiveFragmentDecision.KeepUserSetting -> base.connectionOptions.fragments
            AdaptiveFragmentDecision.SuppressFragmentTrap -> base.connectionOptions.fragments.copy(enabled = false)
            is AdaptiveFragmentDecision.EnablePreset -> {
                if (base.connectionOptions.fragments.enabled) {
                    base.connectionOptions.fragments
                } else {
                    val preset = MihomoConnectionOptionsPolicy.FRAGMENT_SUGGESTIONS
                        .getOrElse(decision.presetIndex) { MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_JSON }
                    base.connectionOptions.fragments.copy(
                        enabled = true,
                        safe = decision.safe,
                        rawJson = preset,
                        alpn = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_ALPN,
                        cipherSuites = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_CIPHER_SUITES,
                    )
                }
            }
        }
        val nextAutoEch = autoEchOverride ?: base.connectionOptions.autoEch
        return base.copy(
            dns = nextDns,
            connectionOptions = base.connectionOptions.copy(
                fragments = nextFragments,
                autoEch = nextAutoEch,
            ),
            deprioritizeUdpProxies = deprioritizeUdpProxies || base.deprioritizeUdpProxies,
            preferPort443Only = preferPort443Only || base.preferPort443Only,
        )
    }
}

enum class AdaptiveEscalationKind(val wireName: String) {
    PrimaryFilterNetTuned("primary_tuned"),
    AggressiveFragmentRescue("aggressive_fragment"),
    Tcp443DirectNoFragmentRescue("tcp443_no_fragment"),
    CleanIpFrontingRescue("clean_ip_fronting"),
}

internal data class AdaptiveEscalationStage(
    val kind: AdaptiveEscalationKind,
    val preferences: SessionPlanPreferences,
    val deprioritizeUdpProxies: Boolean = false,
    val preferPort443Only: Boolean = false,
    val useCleanIpFrontingRescue: Boolean = false,
)

data class EmergencyEngineRecommendation(
    val engineId: String,
    val titleFa: String,
    val titleEn: String,
    val reasonFa: String,
    val reasonEn: String,
) {
    fun title(isPersian: Boolean): String = if (isPersian) titleFa else titleEn
    fun reason(isPersian: Boolean): String = if (isPersian) reasonFa else reasonEn
}

data class AppliedRecommendationSummary(
    val changesFa: List<String>,
    val changesEn: List<String>,
) {
    fun lines(isPersian: Boolean): List<String> = if (isPersian) changesFa else changesEn
}

object FilterNetAdaptationPolicy {
    private val UDP_PROXY_TYPES = setOf("hysteria", "hysteria2", "tuic", "wireguard")
    private val FRAGMENT_HINT_TOKENS = listOf("frag", "split", "desync", "chunk", "record")
    private val TIGHT_FRAGMENT_TOKENS = listOf("aggressive", "tiny", "1-3", "2-5", "8-14", "10-15", "multi")

    const val DOT_CLOUDFLARE = "tls://1.1.1.1:853"
    const val DOT_ADGUARD = "tls://94.140.14.14:853"

    val MICRO_SPLIT_FRAGMENT_JSON: String = """
        {
          "tcp": [
            {
              "type": "fragment",
              "settings": {
                "packets": "tlshello",
                "lengths": ["1-5"],
                "delays": ["5-15"],
                "maxSplit": "256"
              }
            }
          ]
        }
    """.trimIndent()

    internal fun computeTuning(report: FilterNetReport?): AdaptiveSessionTuning {
        if (report == null) return AdaptiveSessionTuning()
        val s = report.summary
        val p = report.protocols

        val dnsOverride = pickBestDns(s, p)
        val fragmentDecision = pickFragmentDecision(s)
        val autoEchOverride = when {
            s.httpsRrStripped -> false
            s.sniResetConfirmed && s.blockedEvasions.any { it.contains("ech", ignoreCase = true) } -> false
            else -> null
        }
        val deprioritizeUdp = s.quicBlocked
        val prefer443 = s.altPortsBlocked && (p.port443Ok || !s.sniResetConfirmed)
        val preferCleanIp = s.isSevere && (report.cloudflareHttpsOk || s.bareIpDohWorks || s.cloudBlockedCount > 0)

        return AdaptiveSessionTuning(
            dnsOverride = dnsOverride,
            fragmentDecision = fragmentDecision,
            autoEchOverride = autoEchOverride,
            deprioritizeUdpProxies = deprioritizeUdp,
            preferPort443Only = prefer443,
            preferCloudflareCleanIpRescue = preferCleanIp,
        )
    }

    internal fun buildEscalationPlan(
        report: FilterNetReport?,
        basePreferences: SessionPlanPreferences,
        allowCleanIpRescue: Boolean = true,
    ): List<AdaptiveEscalationStage> {
        val tuning = computeTuning(report)
        val primaryPrefs = tuning.applyTo(basePreferences)
        val antiFragTrap = report?.summary?.antiFragTrapDetected == true
        val stages = mutableListOf<AdaptiveEscalationStage>()

        stages += AdaptiveEscalationStage(
            kind = AdaptiveEscalationKind.PrimaryFilterNetTuned,
            preferences = primaryPrefs,
            deprioritizeUdpProxies = tuning.deprioritizeUdpProxies,
            preferPort443Only = tuning.preferPort443Only,
        )

        val primaryPreset = MihomoConnectionOptionsPolicy.fragmentSuggestionIndex(
            primaryPrefs.connectionOptions.fragments.rawJson,
        )
        val microSplitConfirmed = report?.summary?.let { sum ->
            sum.bestEvasionMethod.equals("tls_header_micro_split", ignoreCase = true) ||
                sum.workingEvasions.any { ev ->
                    val low = ev.lowercase(Locale.US)
                    low == "split_5b" || low == "rec_hdr_split" || low == "split_2b"
                }
        } == true
        if (antiFragTrap && microSplitConfirmed) {
            val microPrefs = primaryPrefs.copy(
                connectionOptions = primaryPrefs.connectionOptions.copy(
                    autoEch = false,
                    fragments = primaryPrefs.connectionOptions.fragments.copy(
                        enabled = true,
                        safe = true,
                        rawJson = MICRO_SPLIT_FRAGMENT_JSON,
                        alpn = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_ALPN,
                        cipherSuites = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_CIPHER_SUITES,
                    ),
                ),
                deprioritizeUdpProxies = true,
                preferPort443Only = tuning.preferPort443Only,
            )
            stages += AdaptiveEscalationStage(
                kind = AdaptiveEscalationKind.AggressiveFragmentRescue,
                preferences = microPrefs,
                deprioritizeUdpProxies = true,
                preferPort443Only = tuning.preferPort443Only,
            )
        } else if (!antiFragTrap && (!primaryPrefs.connectionOptions.fragments.enabled || primaryPreset != 4)) {
            val tightPreset = MihomoConnectionOptionsPolicy.FRAGMENT_SUGGESTIONS[4]
            val aggressivePrefs = primaryPrefs.copy(
                connectionOptions = primaryPrefs.connectionOptions.copy(
                    autoEch = false,
                    fragments = primaryPrefs.connectionOptions.fragments.copy(
                        enabled = true,
                        safe = true,
                        rawJson = tightPreset,
                        alpn = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_ALPN,
                        cipherSuites = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_CIPHER_SUITES,
                    ),
                ),
                deprioritizeUdpProxies = true,
                preferPort443Only = tuning.preferPort443Only,
            )
            stages += AdaptiveEscalationStage(
                kind = AdaptiveEscalationKind.AggressiveFragmentRescue,
                preferences = aggressivePrefs,
                deprioritizeUdpProxies = true,
                preferPort443Only = tuning.preferPort443Only,
            )
        }

        val secondaryDns = if (basePreferences.dns.mode == DnsPrivacyMode.Automatic) {
            pickSecondaryDns(report, primaryPrefs.dns)
        } else {
            basePreferences.dns
        }
        val directPrefs = basePreferences.copy(
            dns = secondaryDns,
            connectionOptions = basePreferences.connectionOptions.copy(
                autoEch = false,
                fragments = basePreferences.connectionOptions.fragments.copy(enabled = false),
            ),
            deprioritizeUdpProxies = true,
            preferPort443Only = true,
        )
        stages += AdaptiveEscalationStage(
            kind = AdaptiveEscalationKind.Tcp443DirectNoFragmentRescue,
            preferences = directPrefs,
            deprioritizeUdpProxies = true,
            preferPort443Only = true,
        )

        if (allowCleanIpRescue && basePreferences.frontingIps.isEmpty()) {
            val cleanIpPrefs = if (!antiFragTrap && (report?.summary?.sniResetConfirmed == true)) {
                primaryPrefs.copy(
                    connectionOptions = primaryPrefs.connectionOptions.copy(
                        autoEch = false,
                        fragments = primaryPrefs.connectionOptions.fragments.copy(
                            enabled = true,
                            safe = true,
                            rawJson = MihomoConnectionOptionsPolicy.FRAGMENT_SUGGESTIONS[1],
                        ),
                    ),
                    deprioritizeUdpProxies = true,
                    preferPort443Only = true,
                )
            } else {
                directPrefs
            }
            stages += AdaptiveEscalationStage(
                kind = AdaptiveEscalationKind.CleanIpFrontingRescue,
                preferences = cleanIpPrefs,
                deprioritizeUdpProxies = true,
                preferPort443Only = true,
                useCleanIpFrontingRescue = true,
            )
        }

        return stages.distinctBy {
            Triple(
                it.useCleanIpFrontingRescue,
                Triple(
                    it.preferences.connectionOptions.fragments.enabled,
                    it.preferences.connectionOptions.fragments.rawJson,
                    it.preferences.connectionOptions.autoEch,
                ),
                Triple(
                    it.preferences.dns,
                    it.deprioritizeUdpProxies,
                    it.preferPort443Only,
                ),
            )
        }
    }

    fun recommendEmergencyEngine(
        report: FilterNetReport?,
        hasPsiphon: Boolean = true,
        hasTor: Boolean = true,
    ): EmergencyEngineRecommendation? {
        if (report == null) {
            return if (hasPsiphon) {
                EmergencyEngineRecommendation(
                    engineId = "psiphon",
                    titleFa = "پیشنهاد جایگزین: Psiphon",
                    titleEn = "Suggested fallback: Psiphon",
                    reasonFa = "کانفیگ‌های Mihomo متصل نشدند. موتور Psiphon یا Tor (Snowflake) را امتحان کنید.",
                    reasonEn = "Mihomo profiles failed to connect. Try Psiphon or Tor (Snowflake).",
                )
            } else null
        }
        val s = report.summary
        return when {
            (s.antiFragTrapDetected || s.isCritical || (s.cloudBlockedCount >= 2 && s.sniResetConfirmed)) && hasTor -> {
                EmergencyEngineRecommendation(
                    engineId = "tor_snowflake",
                    titleFa = "پیشنهاد جایگزین: Tor با پل Snowflake",
                    titleEn = "Suggested fallback: Tor (Snowflake)",
                    reasonFa = "فیلترینگ بسیار سنگین/DPI پیشرفته شناسایی شد. Snowflake یا Psiphon شانس اتصال بالاتری دارند.",
                    reasonEn = "Heavy censorship/DPI detected. Tor with Snowflake or Psiphon is recommended.",
                )
            }
            hasPsiphon && (report.cloudflareHttpsOk || s.bareIpDohWorks || !s.altPortsBlocked) -> {
                EmergencyEngineRecommendation(
                    engineId = "psiphon",
                    titleFa = "پیشنهاد جایگزین: Psiphon",
                    titleEn = "Suggested fallback: Psiphon",
                    reasonFa = "شبکه هنوز به CDN یا پورت‌های استاندارد راه دارد؛ Psiphon معمولاً در این وضعیت متصل می‌شود.",
                    reasonEn = "CDN or standard ports remain reachable; Psiphon is a strong fallback here.",
                )
            }
            hasTor -> {
                EmergencyEngineRecommendation(
                    engineId = "tor_obfs4",
                    titleFa = "پیشنهاد جایگزین: Tor با پل obfs4",
                    titleEn = "Suggested fallback: Tor (obfs4)",
                    reasonFa = "مسیرهای معمول بسته به نظر می‌رسند؛ اتصال با Tor و پل obfs4 یا Snowflake توصیه می‌شود.",
                    reasonEn = "Standard routes appear blocked; try Tor with obfs4 or Snowflake bridges.",
                )
            }
            else -> null
        }
    }

    fun isUdpProxyType(type: String): Boolean =
        type.lowercase(Locale.US) in UDP_PROXY_TYPES

    fun reorderYamlForConditions(
        rawYaml: String,
        deprioritizeUdpProxies: Boolean,
        preferPort443Only: Boolean,
    ): String {
        if (!deprioritizeUdpProxies && !preferPort443Only) return rawYaml
        val summary = MihomoConfigParser.parseSummary(rawYaml)
        if (summary.proxies.size < 2) return rawYaml

        val scores = summary.proxies.associate { proxy ->
            var penalty = 0
            if (deprioritizeUdpProxies && isUdpProxyType(proxy.type)) penalty += 10
            if (preferPort443Only && proxy.port != 443) penalty += 3
            proxy.name to penalty
        }
        if (scores.values.distinct().size <= 1) return rawYaml

        val lines = rawYaml.lines()
        val output = mutableListOf<String>()
        var section = ""
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val indent = line.indexOfFirst { !it.isWhitespace() }
            if (indent == 0 && line.contains(':')) {
                section = line.substringBefore(':').trim()
                output += line
                index++
                continue
            }
            if (section == "proxy-groups" && line.trimStart() == "proxies:" && indent in setOf(2, 4)) {
                output += line
                index++
                val items = mutableListOf<String>()
                while (index < lines.size) {
                    val item = lines[index]
                    val itemTrim = item.trimStart()
                    val itemIndent = item.indexOfFirst { !it.isWhitespace() }
                    if (itemTrim.startsWith("- ") && itemIndent > indent) {
                        items += item
                        index++
                    } else {
                        break
                    }
                }
                val sorted = items.withIndex().sortedWith(
                    compareBy<IndexedValue<String>> { entry ->
                        val name = MihomoConfigParser.decodeScalar(entry.value.trimStart().removePrefix("- "))
                        scores[name] ?: 0
                    }.thenBy { it.index },
                ).map { it.value }
                output.addAll(sorted)
                continue
            }
            output += line
            index++
        }
        return output.joinToString("\n")
    }

    fun applyRecommendedSettings(context: Context, report: FilterNetReport): AppliedRecommendationSummary {
        val tuning = computeTuning(report)
        val optionsStore = MihomoConnectionOptionsPreferenceStore(context)
        val dnsStore = DnsPrivacyPreferenceStore(context)
        val currentOptions = optionsStore.read()
        val changesFa = mutableListOf<String>()
        val changesEn = mutableListOf<String>()

        when (val decision = tuning.fragmentDecision) {
            AdaptiveFragmentDecision.SuppressFragmentTrap -> {
                optionsStore.saveFragments(currentOptions.fragments.copy(enabled = false))
                changesFa += "Fragment خاموش شد (تشخیص تله‌ی Fragment)"
                changesEn += "Fragment disabled (Fragment trap detected)"
            }
            is AdaptiveFragmentDecision.EnablePreset -> {
                val preset = MihomoConnectionOptionsPolicy.FRAGMENT_SUGGESTIONS
                    .getOrElse(decision.presetIndex) { MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_JSON }
                optionsStore.saveFragments(
                    currentOptions.fragments.copy(
                        enabled = true,
                        safe = decision.safe,
                        rawJson = preset,
                        alpn = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_ALPN,
                        cipherSuites = MihomoConnectionOptionsPolicy.DEFAULT_FRAGMENT_CIPHER_SUITES,
                    ),
                )
                changesFa += "Fragment هوشمند فعال شد (پریست ${decision.presetIndex + 1})"
                changesEn += "Smart Fragment enabled (preset ${decision.presetIndex + 1})"
            }
            AdaptiveFragmentDecision.KeepUserSetting -> Unit
        }

        tuning.autoEchOverride?.let { ech ->
            optionsStore.saveAutoEch(ech)
            if (!ech) {
                changesFa += "Auto-ECH غیرفعال شد (جلوگیری از رد هندشیک)"
                changesEn += "Auto-ECH disabled (avoid handshake rejection)"
            }
        }

        tuning.dnsOverride?.let { dns ->
            when (dns.mode) {
                DnsPrivacyMode.DoH -> {
                    runCatching { dnsStore.saveDohUrl(dns.dohUrl) }
                    dnsStore.saveMode(DnsPrivacyMode.DoH)
                    changesFa += "DNS روی DoH فعال تنظیم شد: ${dns.dohUrl}"
                    changesEn += "DNS set to working DoH: ${dns.dohUrl}"
                }
                DnsPrivacyMode.DoT -> {
                    runCatching { dnsStore.saveDotEndpoint(dns.dotEndpoint) }
                    dnsStore.saveMode(DnsPrivacyMode.DoT)
                    changesFa += "DNS روی DoT فعال تنظیم شد: ${dns.dotEndpoint}"
                    changesEn += "DNS set to working DoT: ${dns.dotEndpoint}"
                }
                DnsPrivacyMode.Automatic -> {
                    dnsStore.saveMode(DnsPrivacyMode.Automatic)
                }
            }
        }

        if (changesEn.isEmpty()) {
            changesFa += "تنظیمات فعلی با شرایط این شبکه سازگار است"
            changesEn += "Current settings already match this network"
        }
        return AppliedRecommendationSummary(changesFa, changesEn)
    }

    private fun pickBestDns(s: FilterNetSummary, p: FilterNetProtocolMetrics): DnsRuntimeSettings? {
        val workingDoh = s.workingBareIpDoh.firstOrNull { url ->
            url.startsWith("https://", ignoreCase = true)
        }
        if (workingDoh != null && (s.dnsSpoofed || s.domainDohBlocked || s.dotBlocked || s.cloudflare1111H1Broken)) {
            return DnsRuntimeSettings(
                mode = DnsPrivacyMode.DoH,
                dohUrl = workingDoh,
                dotEndpoint = DnsPrivacyPolicy.DEFAULT_DOT_ENDPOINT,
            )
        }
        if ((s.dnsSpoofed || s.domainDohBlocked) && !s.dotBlocked) {
            val dot = when {
                p.dot1111Ok -> DOT_CLOUDFLARE
                p.dotAdguardOk -> DOT_ADGUARD
                else -> DnsPrivacyPolicy.DEFAULT_DOT_ENDPOINT
            }
            return DnsRuntimeSettings(
                mode = DnsPrivacyMode.DoT,
                dohUrl = DnsPrivacyPolicy.DEFAULT_DOH_URL,
                dotEndpoint = dot,
            )
        }
        return null
    }

    private fun pickSecondaryDns(report: FilterNetReport?, current: DnsRuntimeSettings): DnsRuntimeSettings {
        if (report == null) return current
        val alternateDoh = report.summary.workingBareIpDoh.firstOrNull { it != current.dohUrl }
        if (alternateDoh != null) {
            return DnsRuntimeSettings(
                mode = DnsPrivacyMode.DoH,
                dohUrl = alternateDoh,
                dotEndpoint = current.dotEndpoint,
            )
        }
        if (!report.summary.dotBlocked) {
            val dot = if (report.protocols.dotAdguardOk) DOT_ADGUARD else DOT_CLOUDFLARE
            if (current.mode != DnsPrivacyMode.DoT || current.dotEndpoint != dot) {
                return DnsRuntimeSettings(
                    mode = DnsPrivacyMode.DoT,
                    dohUrl = current.dohUrl,
                    dotEndpoint = dot,
                )
            }
        }
        return DnsRuntimeSettings(
            mode = DnsPrivacyMode.Automatic,
            dohUrl = current.dohUrl,
            dotEndpoint = current.dotEndpoint,
        )
    }

    private fun pickFragmentDecision(s: FilterNetSummary): AdaptiveFragmentDecision {
        if (s.antiFragTrapDetected) {
            return AdaptiveFragmentDecision.SuppressFragmentTrap
        }
        val recLower = s.recommendedFragment.lowercase(Locale.US)
        val bestLower = s.bestEvasionMethod.lowercase(Locale.US)
        val recIsEmptyOrNone = recLower.isBlank() || recLower == "none" || recLower == "off"
        val noDpiConfirmed = !s.sniResetConfirmed && !s.inlineHttp302Injected
        if (s.isClean || (noDpiConfirmed && bestLower == "none_needed" && recIsEmptyOrNone)) {
            return AdaptiveFragmentDecision.KeepUserSetting
        }
        val fragWorked = (s.sniResetConfirmed || s.inlineHttp302Injected) && s.workingEvasions.any { ev ->
            val low = ev.lowercase(Locale.US)
            FRAGMENT_HINT_TOKENS.any { token -> token in low }
        }
        val fragRecommended = !recIsEmptyOrNone ||
            FRAGMENT_HINT_TOKENS.any { token -> token in bestLower } ||
            fragWorked

        if (!s.sniResetConfirmed && !s.inlineHttp302Injected && !fragRecommended) {
            return AdaptiveFragmentDecision.KeepUserSetting
        }
        val wantsTight = s.isSevere ||
            TIGHT_FRAGMENT_TOKENS.any { token -> token in recLower || token in bestLower }
        val presetIndex = when {
            s.isCritical -> 4
            wantsTight -> 1
            else -> 0
        }
        return AdaptiveFragmentDecision.EnablePreset(presetIndex = presetIndex, safe = true)
    }
}
