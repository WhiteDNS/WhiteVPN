package com.whitedns.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FilterNetNetworkCacheTest {
    private fun fakeReport(id: String, partial: Boolean, capturedAt: Long): FilterNetReport {
        val raw = """
        {
          "report_id": "$id",
          "region": "ir",
          "summary": { "root_cause_verdict": "CLEAN_UNFILTERED_CONNECTION", "health_score": 95, "censorship_severity": "LOW" }
        }
        """.trimIndent()
        return FilterNetJsonParser.parseReportJson(raw, isPartial = partial, capturedAtEpochMs = capturedAt)
    }

    @Test
    fun isolatesPerNetworkAndExpiresByTtl() {
        val disk = mutableMapOf<String, String>()
        val cache = FilterNetCacheStore(
            persistGet = { disk[it] },
            persistPut = { k, v -> disk[k] = v },
            persistRemove = { disk.remove(it) },
            persistClear = { disk.clear() },
        )

        cache.put("wifi-a", fakeReport("FN-A", partial = false, capturedAt = 1_000L))
        cache.put("cell-b", fakeReport("FN-B", partial = true, capturedAt = 1_000L))

        assertEquals("FN-A", cache.getValid("wifi-a", nowEpochMs = 1_000L + 20 * 60_000L)?.reportId)
        assertNull(cache.getValid("cell-b", nowEpochMs = 1_000L + 11 * 60_000L))
        assertNotNull(cache.getValid("wifi-a", nowEpochMs = 1_000L + 29 * 60_000L))
        assertNull(cache.getValid("wifi-a", nowEpochMs = 1_000L + 31 * 60_000L))

        cache.put("wifi-c", fakeReport("FN-C", partial = false, capturedAt = 5_000L))
        cache.invalidate("wifi-c")
        assertNull(cache.getValid("wifi-c", nowEpochMs = 5_500L))

        cache.put("cell-d", fakeReport("FN-D", partial = true, capturedAt = 2_000L))
        val reloaded = FilterNetCacheStore(
            persistGet = { disk[it] },
            persistPut = { k, v -> disk[k] = v },
            persistRemove = { disk.remove(it) },
            persistClear = { disk.clear() },
        )
        val partialReloaded = reloaded.getValid("cell-d", nowEpochMs = 2_000L + 5 * 60_000L)
        assertNotNull(partialReloaded)
        assertEquals("FN-D", partialReloaded?.reportId)
        assertEquals(true, partialReloaded?.isPartial)
        assertEquals(2_000L, partialReloaded?.capturedAtEpochMs)
    }
}
