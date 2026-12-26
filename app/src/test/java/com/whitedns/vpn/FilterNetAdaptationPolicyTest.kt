package com.whitedns.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterNetAdaptationPolicyTest {
    private fun basePrefs(
        dnsMode: DnsPrivacyMode = DnsPrivacyMode.Automatic,
        frontingIps: List<String> = emptyList(),
        fragmentsEnabled: Boolean = false,
        autoEch: Boolean = true,
    ) = SessionPlanPreferences(
        frontingIps = frontingIps,
        connectionOptions = MihomoConnectionOptions(
            fragments = FragmentSettings(enabled = fragmentsEnabled),
            autoEch = autoEch,
        ),
        selectedSubscriptionId = SubscriptionStore.DEFAULT_SUBSCRIPTION_ID,
        explicitProfile = null,
        selectedAutomaticTypes = emptySet(),
        lanSharing = LanSharingSettings(),
        routingMode = RoutingMode.Subscription,
        dns = DnsRuntimeSettings(
            mode = dnsMode,
            dohUrl = DnsPrivacyPolicy.DEFAULT_DOH_URL,
            dotEndpoint = DnsPrivacyPolicy.DEFAULT_DOT_ENDPOINT,
        ),
        connectionMode = ConnectionMode.Vpn,
        dpiBypassEnabled = false,
        alwaysOn = false,
        lockdown = false,
        tlsIntegrityEnabled = false,
    )

    private fun reportOf(
        severity: String = "HIGH",
        dnsSpoofed: Boolean = false,
        httpsRrStripped: Boolean = false,
        dotBlocked: Boolean = false,
        quicBlocked: Boolean = false,
        sniReset: Boolean = false,
        antiFragTrap: Boolean = false,
        altPortsBlocked: Boolean = false,
        workingDoh: List<String> = emptyList(),
        bestEvasion: String = "none_needed",
        recommendedFragment: String = "none",
        port443Ok: Boolean = true,
        cfOk: Boolean = true,
    ) = FilterNetReport(
        reportId = "FN-1",
        generatedAtUtc = "",
        region = "ir",
        regionLabelEn = "Iran",
        regionLabelFa = "ایران",
        lang = "fa",
        sourceIp = "default",
        cloudflareHttpsOk = cfOk,
        cloudflareHttpsStatus = if (cfOk) 200 else 0,
        summary = FilterNetSummary(
            rootCauseVerdict = "TEST",
            healthScore = if (severity == "CRITICAL") 15 else 40,
            censorshipSeverity = severity,
            dnsSpoofed = dnsSpoofed,
            httpsRrStripped = httpsRrStripped,
            dotBlocked = dotBlocked,
            quicBlocked = quicBlocked,
            domainDohBlocked = dnsSpoofed,
            bareIpDohWorks = workingDoh.isNotEmpty(),
            cloudflare1111H1Broken = false,
            workingBareIpDoh = workingDoh,
            sniResetConfirmed = sniReset,
            inlineHttp302Injected = false,
            antiFragTrapDetected = antiFragTrap,
            caseSensitiveSniFilter = false,
            tcp53CleanFallback = false,
            cleanTcp53Servers = emptyList(),
            altPortsBlocked = altPortsBlocked,
            bestEvasionMethod = bestEvasion,
            dpiFingerprint = emptyList(),
            workingEvasions = emptyList(),
            blockedEvasions = emptyList(),
            fastlyStalledCount = 0,
            fastlyAllStalled = false,
            fastlyHealthyPop = "",
            cloudBlockedCount = if (severity == "CRITICAL") 3 else 0,
            cloudTotalCount = 3,
            recommendedProtocols = emptyList(),
            recommendedFragment = recommendedFragment,
            recommendedDns = workingDoh.firstOrNull().orEmpty(),
            headlineFa = "",
            headlineEn = "",
            findingsFa = emptyList(),
            findingsEn = emptyList(),
            aggressivePlaybookFa = emptyList(),
            aggressivePlaybookEn = emptyList(),
        ),
        protocols = FilterNetProtocolMetrics(
            port443Ok = port443Ok,
            port853Ok = !dotBlocked,
            port2083Ok = !altPortsBlocked,
            port8443Ok = !altPortsBlocked,
            port51820Ok = !quicBlocked,
            dot1111Ok = !dotBlocked,
            dotAdguardOk = !dotBlocked,
            quicCf443Ok = !quicBlocked,
            doqAdguardOk = !quicBlocked,
            dohIp1111Ok = "https://1.1.1.1/dns-query" in workingDoh,
            dohIp1111H2Ok = false,
            dohIp8888Ok = "https://8.8.8.8/dns-query" in workingDoh,
            dohIp9999Ok = "https://9.9.9.9/dns-query" in workingDoh,
            dohIpAdguardOk = false,
            dohDomainCfOk = !dnsSpoofed,
            dohDomainGoogleOk = !dnsSpoofed,
        ),
        rawReportJson = "{}",
    )

    @Test
    fun antiFragTrapNeverEnablesFragmentInEscalationPlan() {
        val rep = reportOf(
            severity = "EXTREME",
            sniReset = true,
            antiFragTrap = true,
            dnsSpoofed = true,
            workingDoh = listOf("https://9.9.9.9/dns-query"),
        )
        assertTrue(rep.summary.isCritical)
        assertTrue(rep.summary.isSevere)
        val plan = FilterNetAdaptationPolicy.buildEscalationPlan(rep, basePrefs(fragmentsEnabled = true))
        assertTrue(plan.isNotEmpty())
        assertTrue(plan.none { it.preferences.connectionOptions.fragments.enabled })
        assertEquals(
            "tor_snowflake",
            FilterNetAdaptationPolicy.recommendEmergencyEngine(rep)?.engineId,
        )
    }

    @Test
    fun antiFragTrapWithConfirmedMicroSplitAddsMicroSplitAsStageTwo() {
        val validated = MihomoConnectionOptionsPolicy.parseFragmentJson(
            FilterNetAdaptationPolicy.MICRO_SPLIT_FRAGMENT_JSON,
        )
        assertEquals(1, validated.stages.size)

        val rep = reportOf(
            severity = "EXTREME",
            sniReset = true,
            antiFragTrap = true,
            bestEvasion = "tls_header_micro_split",
        )
        val plan = FilterNetAdaptationPolicy.buildEscalationPlan(rep, basePrefs(fragmentsEnabled = true))
        assertFalse(plan[0].preferences.connectionOptions.fragments.enabled)
        assertEquals(AdaptiveEscalationKind.AggressiveFragmentRescue, plan[1].kind)
        assertTrue(plan[1].preferences.connectionOptions.fragments.enabled)
        assertEquals(
            FilterNetAdaptationPolicy.MICRO_SPLIT_FRAGMENT_JSON,
            plan[1].preferences.connectionOptions.fragments.rawJson,
        )
    }

    @Test
    fun sniDpiEnablesFragmentDisablesStrippedEchAndRespectsManualDns() {
        val rep = reportOf(
            severity = "HIGH",
            dnsSpoofed = true,
            httpsRrStripped = true,
            quicBlocked = true,
            sniReset = true,
            workingDoh = listOf("https://9.9.9.9/dns-query"),
            bestEvasion = "tls_fragment",
        )
        val autoApplied = FilterNetAdaptationPolicy.computeTuning(rep).applyTo(basePrefs())
        assertTrue(autoApplied.connectionOptions.fragments.enabled)
        assertFalse(autoApplied.connectionOptions.autoEch)
        assertEquals(DnsPrivacyMode.DoH, autoApplied.dns.mode)
        assertEquals("https://9.9.9.9/dns-query", autoApplied.dns.dohUrl)

        val manualDnsPrefs = basePrefs(dnsMode = DnsPrivacyMode.DoT)
        val manualApplied = FilterNetAdaptationPolicy.computeTuning(rep).applyTo(manualDnsPrefs)
        assertEquals(DnsPrivacyMode.DoT, manualApplied.dns.mode)
        assertEquals(DnsPrivacyPolicy.DEFAULT_DOT_ENDPOINT, manualApplied.dns.dotEndpoint)
    }

    @Test
    fun explicitFrontingSkipsCleanIpRescueStage() {
        val rep = reportOf(severity = "HIGH", sniReset = true)
        val plan = FilterNetAdaptationPolicy.buildEscalationPlan(
            report = rep,
            basePreferences = basePrefs(frontingIps = listOf("1.1.1.1")),
            allowCleanIpRescue = true,
        )
        assertTrue(plan.none { it.useCleanIpFrontingRescue })
    }

    @Test
    fun reordersUdpAndNon443ProxiesLastWhenBlocked() {
        val yaml = """
        proxies:
          - name: Hy2-443
            type: hysteria2
            server: a.example.com
            port: 443
          - name: Vless-8443
            type: vless
            server: b.example.com
            port: 8443
          - name: Vless-443
            type: vless
            server: c.example.com
            port: 443
        proxy-groups:
          - name: Auto Select
            type: url-test
            proxies:
              - Hy2-443
              - Vless-8443
              - Vless-443
        """.trimIndent()

        val reordered = FilterNetAdaptationPolicy.reorderYamlForConditions(
            rawYaml = yaml,
            deprioritizeUdpProxies = true,
            preferPort443Only = true,
        )
        val order = reordered.lines()
            .filter { it.trimStart().startsWith("- ") && it.indexOfFirst { c -> !c.isWhitespace() } >= 6 }
            .map { it.trim().removePrefix("- ") }
        assertEquals(listOf("Vless-443", "Vless-8443", "Hy2-443"), order)
    }

    @Test
    fun cleanUnfilteredNetworkWithPassingEvasionProbesDoesNotEnableFragment() {
        val rep = reportOf(
            severity = "LOW",
            dnsSpoofed = false,
            sniReset = false,
            antiFragTrap = false,
            bestEvasion = "none_needed",
            recommendedFragment = "none",
        ).let { base ->
            base.copy(
                summary = base.summary.copy(
                    rootCauseVerdict = "CLEAN_UNFILTERED_CONNECTION",
                    healthScore = 100,
                    workingEvasions = listOf("clean_sni_reality", "split_5b", "rec_hdr_split", "rec_split_2"),
                ),
            )
        }

        val tuning = FilterNetAdaptationPolicy.computeTuning(rep)
        assertEquals(AdaptiveFragmentDecision.KeepUserSetting, tuning.fragmentDecision)

        val plan = FilterNetAdaptationPolicy.buildEscalationPlan(rep, basePrefs(fragmentsEnabled = false))
        assertTrue(plan.isNotEmpty())
        assertFalse(plan[0].preferences.connectionOptions.fragments.enabled)
    }
}
