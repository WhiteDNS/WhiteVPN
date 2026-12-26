package com.whitedns.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterNetModelsTest {
    @Test
    fun parsesIranCensoredEnvelope() {
        val json = """
        {
          "scanId": "pf-1",
          "partial": false,
          "report": {
            "report_id": "FN-PF-123",
            "generated_at_utc": "2026-12-26T10:00:00Z",
            "region": "ir",
            "region_label_en": "Iran",
            "region_label_fa": "ایران",
            "lang": "fa",
            "source_ip": "1.2.x.x",
            "cloudflare_https": { "ok": true, "status": 200 },
            "protocols": {
              "portquiz_443": { "ok": true },
              "portquiz_8443": { "ok": false },
              "dot_1111": { "tls_ok": false },
              "quic_cf_443": { "ok": false },
              "doh_ip_9999": { "ok": true }
            },
            "summary": {
              "root_cause_verdict": "SNI_DPI_AND_DNS_POISON",
              "health_score": 28,
              "censorship_severity": "HIGH",
              "dns_spoofed": true,
              "https_rr_stripped": true,
              "dot_blocked": true,
              "quic_blocked": true,
              "domain_doh_blocked": true,
              "bare_ip_doh_works": true,
              "working_bare_ip_doh": ["https://9.9.9.9/dns-query"],
              "sni_reset_confirmed": true,
              "anti_frag_trap_detected": false,
              "alt_ports_blocked": true,
              "best_evasion_method": "tls_fragment_aggressive",
              "working_evasions": ["tls_split_2"],
              "recommended_protocols": ["vless-reality-vision"],
              "recommended_fragment": "10-15",
              "recommended_dns": "https://9.9.9.9/dns-query",
              "headline_fa": "اختلال شدید SNI و DNS",
              "headline_en": "Severe SNI and DNS interference",
              "findings_fa": ["پورت QUIC بسته است"],
              "findings_en": ["QUIC port is blocked"]
            }
          }
        }
        """.trimIndent()

        val report = FilterNetJsonParser.parseEnvelope(json, networkFingerprint = "wifi-1", capturedAtEpochMs = 1000L)
        assertEquals("FN-PF-123", report.reportId)
        assertEquals("ir", report.region)
        assertEquals("wifi-1", report.networkFingerprint)
        assertFalse(report.isPartial)
        assertTrue(report.cloudflareHttpsOk)
        assertEquals(200, report.cloudflareHttpsStatus)
        assertTrue(report.summary.dnsSpoofed)
        assertTrue(report.summary.sniResetConfirmed)
        assertTrue(report.summary.quicBlocked)
        assertTrue(report.summary.httpsRrStripped)
        assertTrue(report.summary.altPortsBlocked)
        assertEquals(listOf("https://9.9.9.9/dns-query"), report.summary.workingBareIpDoh)
        assertTrue(report.protocols.port443Ok)
        assertFalse(report.protocols.quicCf443Ok)
        assertTrue(report.protocols.dohIp9999Ok)
        assertTrue(report.shortDiagnosticLine().contains("sni-rst"))
        assertTrue(report.shortDiagnosticLine().contains("quic-blk"))
    }

    @Test
    fun parsesHttpCodeSpeedtestAndExtremeSeverity() {
        val json = """
        {
          "scanId": "diag-2",
          "partial": false,
          "report": {
            "report_id": "FN-2",
            "region": "ir",
            "cloudflare_https": { "ok": true, "http_code": 403 },
            "speedtest": {
              "domestic": { "download_mbps": 45.2 },
              "international": { "download_mbps": 3.8 },
              "domestic_tier": { "median_ms": 18.4 },
              "foreign_tier": { "median_ms": 112.6 }
            },
            "summary": {
              "root_cause_verdict": "ISP_CORE_FILTERING_CONFIRMED",
              "health_score": 12,
              "censorship_severity": "EXTREME"
            }
          }
        }
        """.trimIndent()

        val report = FilterNetJsonParser.parseEnvelope(json)
        assertEquals(403, report.cloudflareHttpsStatus)
        assertEquals(45.2, report.domesticDownloadMbps, 0.01)
        assertEquals(3.8, report.internationalDownloadMbps, 0.01)
        assertEquals(18.4, report.domesticPingMs, 0.01)
        assertEquals(112.6, report.internationalPingMs, 0.01)
        assertTrue(report.summary.isCritical)
        assertTrue(report.summary.isSevere)

        val candidate = DefaultNetworkCandidate(
            name = "wlan0",
            index = 1,
            hasInternet = true,
            isVpn = false,
            isValidated = true,
            isWifi = true,
            isEthernet = false,
            isCellular = false,
            isExpensive = false,
            isConstrained = false,
            hasIpv6 = false,
            dnsServers = listOf("[fe80::1]:53", "127.0.0.1:53", "192.168.1.1:53"),
        )
        assertEquals("192.168.1.1", candidate.primaryIpv4DnsOrEmpty())
    }

    @Test
    fun parsesCoreProgressMessage() {
        val payload = """
        {
          "method": "message",
          "data": {
            "type": "filternetProgress",
            "data": {
              "scanId": "diag-99",
              "stage": "dpi",
              "percent": 42,
              "detail": "Testing SNI"
            }
          }
        }
        """.trimIndent()

        val progress = CoreEventDispatcher.parseProgressMessage(payload)
        assertNotNull(progress)
        assertEquals("diag-99", progress!!.scanId)
        assertEquals("dpi", progress.stage)
        assertEquals(42, progress.percent)
    }
}
