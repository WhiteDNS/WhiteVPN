package com.whitedns.vpn

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

internal class FilterNetCacheStore(
    private val persistGet: ((String) -> String?)? = null,
    private val persistPut: ((String, String) -> Unit)? = null,
    private val persistRemove: ((String) -> Unit)? = null,
    private val persistClear: (() -> Unit)? = null,
) {
    private val memory = ConcurrentHashMap<String, FilterNetReport>()

    fun getValid(networkFingerprint: String, nowEpochMs: Long = System.currentTimeMillis()): FilterNetReport? {
        if (networkFingerprint.isBlank()) return null
        val cached = memory[networkFingerprint] ?: loadPersisted(networkFingerprint)?.also {
            memory[networkFingerprint] = it
        } ?: return null
        val ttlMs = if (cached.isPartial) PARTIAL_TTL_MS else FULL_TTL_MS
        val ageMs = (nowEpochMs - cached.capturedAtEpochMs).coerceAtLeast(0L)
        return if (ageMs <= ttlMs) cached else {
            invalidate(networkFingerprint)
            null
        }
    }

    fun put(networkFingerprint: String, report: FilterNetReport) {
        if (networkFingerprint.isBlank()) return
        val stamped = report.copy(networkFingerprint = networkFingerprint)
        memory[networkFingerprint] = stamped
        runCatching { persistPut?.invoke(networkFingerprint, "${stamped.rawReportJson}\n${if (stamped.isPartial) "1" else "0"}\n${stamped.capturedAtEpochMs}") }
    }

    fun invalidate(networkFingerprint: String) {
        if (networkFingerprint.isBlank()) return
        memory.remove(networkFingerprint)
        runCatching { persistRemove?.invoke(networkFingerprint) }
    }

    fun clearAll() {
        memory.clear()
        runCatching { persistClear?.invoke() }
    }

    private fun loadPersisted(networkFingerprint: String): FilterNetReport? {
        val raw = runCatching { persistGet?.invoke(networkFingerprint) }.getOrNull() ?: return null
        val lines = raw.split('\n')
        if (lines.size < 3) return null
        val reportJson = lines.dropLast(2).joinToString("\n")
        val isPartial = lines[lines.size - 2] == "1"
        val capturedAt = lines.last().toLongOrNull() ?: return null
        return runCatching {
            FilterNetJsonParser.parseReportJson(
                reportJson = reportJson,
                isPartial = isPartial,
                networkFingerprint = networkFingerprint,
                capturedAtEpochMs = capturedAt,
            )
        }.getOrNull()
    }

    companion object {
        const val PARTIAL_TTL_MS = 10L * 60L * 1_000L
        const val FULL_TTL_MS = 30L * 60L * 1_000L
    }
}

object FilterNetNetworkCache {
    private const val PREFS_NAME = "white_dns_filternet_cache"
    private const val MAX_PERSISTED_ENTRIES = 8

    @Volatile
    private var backingStore: FilterNetCacheStore? = null

    private val _latestReport = MutableStateFlow<FilterNetReport?>(null)
    val latestReport: StateFlow<FilterNetReport?> = _latestReport

    private val _lastRecommendation = MutableStateFlow<EmergencyEngineRecommendation?>(null)
    val lastRecommendation: StateFlow<EmergencyEngineRecommendation?> = _lastRecommendation

    fun getValid(
        context: Context,
        networkFingerprint: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): FilterNetReport? = store(context).getValid(networkFingerprint, nowEpochMs)?.also {
        if (_latestReport.value == null) _latestReport.value = it
    }

    fun put(context: Context, networkFingerprint: String, report: FilterNetReport) {
        val stamped = report.copy(networkFingerprint = networkFingerprint)
        store(context).put(networkFingerprint, stamped)
        _latestReport.value = stamped
    }

    fun setLatestForUi(report: FilterNetReport) {
        _latestReport.value = report
    }

    fun setLastRecommendation(recommendation: EmergencyEngineRecommendation?) {
        _lastRecommendation.value = recommendation
    }

    fun invalidate(context: Context, networkFingerprint: String) {
        store(context).invalidate(networkFingerprint)
    }

    fun clearAll(context: Context) {
        store(context).clearAll()
        _latestReport.value = null
        _lastRecommendation.value = null
    }

    private fun store(context: Context): FilterNetCacheStore {
        backingStore?.let { return it }
        synchronized(this) {
            backingStore?.let { return it }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return FilterNetCacheStore(
                persistGet = { key -> prefs.getString("entry_$key", null) },
                persistPut = { key, value ->
                    val editor = prefs.edit().putString("entry_$key", value)
                    val existing = prefs.all.keys.filter { it.startsWith("entry_") }
                    if (existing.size >= MAX_PERSISTED_ENTRIES) {
                        existing.take(existing.size - MAX_PERSISTED_ENTRIES + 1).forEach { old ->
                            if (old != "entry_$key") editor.remove(old)
                        }
                    }
                    editor.apply()
                },
                persistRemove = { key -> prefs.edit().remove("entry_$key").apply() },
                persistClear = { prefs.edit().clear().apply() },
            ).also { backingStore = it }
        }
    }
}
