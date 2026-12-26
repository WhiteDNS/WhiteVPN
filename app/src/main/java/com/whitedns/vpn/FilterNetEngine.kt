package com.whitedns.vpn

import android.content.Context
import com.follow.clash.core.Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object FilterNetEngine {
    const val DEFAULT_PREFLIGHT_TIMEOUT_MS = 4_500L
    const val QUICK_SCAN_TIMEOUT_MS = 30_000L
    const val FULL_SCAN_TIMEOUT_MS = 75_000L

    suspend fun listRegions(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val response = invokeCoreAction("filternetRegions", "", timeoutMs = 3_000L)
            val data = response.optString("data")
            val array = JSONArray(data)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val code = array.optString(i).trim()
                    if (code.isNotEmpty()) add(code)
                }
            }.ifEmpty { FilterNetJsonParser.DEFAULT_REGIONS }
        }.getOrDefault(FilterNetJsonParser.DEFAULT_REGIONS)
    }

    suspend fun runPreflight(
        context: Context,
        networkFingerprint: String,
        interfaceName: String = "",
        localDns: String = "",
        region: String = "ir",
        lang: String = "fa",
        timeoutMs: Long = DEFAULT_PREFLIGHT_TIMEOUT_MS,
    ): FilterNetReport? = withContext(Dispatchers.IO) {
        val scanId = "pf-${UUID.randomUUID()}"
        val payload = JSONObject()
            .put("scanId", scanId)
            .put("preflight", true)
            .put("quick", true)
            .put("skipSpeedtest", true)
            .put("region", region)
            .put("lang", normalizeLang(lang))
            .put("redactIp", true)
            .put("timeoutMs", timeoutMs)
            // Always leave interfaceName empty on Android: SELinux blocks netlink/SO_BINDTODEVICE.
            .put("interfaceName", "")
            .put("localDns", localDns)
            .put("cacheDir", File(context.cacheDir, "filternet_regions").absolutePath)

        val result = withTimeoutOrNull(timeoutMs + 1_500L) {
            runCatching {
                val response = invokeCoreAction("filternetScan", payload.toString(), timeoutMs + 1_200L)
                val envelopeJson = response.optString("data")
                FilterNetJsonParser.parseEnvelope(
                    envelopeJson = envelopeJson,
                    networkFingerprint = networkFingerprint,
                )
            }.onFailure { error ->
                DiagnosticLogger.warn(context, "filternet.preflight.error", "scanId=$scanId", error)
            }.getOrNull()
        }
        if (result == null) {
            cancelScan(scanId)
        }
        result
    }

    suspend fun runDiagnosis(
        context: Context,
        networkFingerprint: String,
        quick: Boolean,
        skipSpeedtest: Boolean = quick,
        interfaceName: String = "",
        localDns: String = "",
        region: String = "ir",
        lang: String = "fa",
        onProgress: ((FilterNetProgress) -> Unit)? = null,
    ): FilterNetReport = withContext(Dispatchers.IO) {
        val scanId = "diag-${UUID.randomUUID()}"
        val timeoutMs = if (quick) QUICK_SCAN_TIMEOUT_MS else FULL_SCAN_TIMEOUT_MS
        val progressListener: ((FilterNetProgress) -> Unit)? = onProgress?.let { callback ->
            { progress: FilterNetProgress ->
                if (progress.scanId == scanId) callback(progress)
            }
        }
        progressListener?.let(CoreEventDispatcher::addProgressListener)
        try {
            val payload = JSONObject()
                .put("scanId", scanId)
                .put("preflight", false)
                .put("quick", quick)
                .put("skipSpeedtest", skipSpeedtest)
                .put("region", region)
                .put("lang", normalizeLang(lang))
                .put("redactIp", true)
                .put("timeoutMs", timeoutMs)
                // Always leave interfaceName empty on Android: SELinux blocks netlink/SO_BINDTODEVICE.
                .put("interfaceName", "")
                .put("localDns", localDns)
                .put("cacheDir", File(context.cacheDir, "filternet_regions").absolutePath)

            val response = invokeCoreAction("filternetScan", payload.toString(), timeoutMs + 15_000L)
            val envelopeJson = response.optString("data")
            val report = FilterNetJsonParser.parseEnvelope(
                envelopeJson = envelopeJson,
                networkFingerprint = networkFingerprint,
            )
            if (networkFingerprint.isNotBlank()) {
                FilterNetNetworkCache.put(context, networkFingerprint, report)
            } else {
                FilterNetNetworkCache.setLatestForUi(report)
            }
            report
        } finally {
            progressListener?.let(CoreEventDispatcher::removeProgressListener)
        }
    }

    suspend fun renderHtmlReport(context: Context, report: FilterNetReport): File = withContext(Dispatchers.IO) {
        val outDir = File(context.cacheDir, "filternet_reports").apply { mkdirs() }
        val safeId = report.reportId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val outFile = File(outDir, "filternet-$safeId.html")
        val payload = JSONObject()
            .put("reportJson", report.rawReportJson)
            .put("outputPath", outFile.absolutePath)
        val response = invokeCoreAction("filternetRenderHtml", payload.toString(), timeoutMs = 10_000L)
        val writtenPath = response.optString("data").ifBlank { outFile.absolutePath }
        val resultFile = File(writtenPath)
        if (!resultFile.isFile || resultFile.length() == 0L) {
            throw IOException("FilterNet HTML report was not written")
        }
        resultFile
    }

    fun cancelScan(scanId: String = "") {
        runCatching {
            val action = JSONObject()
                .put("id", "filternetCancel-${System.nanoTime()}")
                .put("method", "filternetCancel")
                .put("data", scanId)
            Core.invokeAction(action.toString()) { _ -> }
        }
    }

    private suspend fun invokeCoreAction(
        method: String,
        data: String,
        timeoutMs: Long,
    ): JSONObject = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val resumed = AtomicBoolean(false)
            val action = JSONObject()
                .put("id", "$method-${System.nanoTime()}")
                .put("method", method)
                .put("data", data)
            cont.invokeOnCancellation {
                if (method == "filternetScan") {
                    runCatching {
                        val scanId = JSONObject(data).optString("scanId")
                        if (scanId.isNotBlank()) cancelScan(scanId)
                    }
                }
            }
            runCatching {
                Core.invokeAction(action.toString()) { raw ->
                    if (!resumed.compareAndSet(false, true)) return@invokeAction
                    val root = runCatching { JSONObject(raw.orEmpty()) }.getOrNull()
                    if (root == null) {
                        cont.resumeWithException(IOException("FilterNet action $method returned invalid JSON"))
                    } else if (root.optInt("code", -1) != 0) {
                        cont.resumeWithException(IOException("FilterNet action $method failed: ${root.opt("data")}"))
                    } else {
                        cont.resume(root)
                    }
                }
            }.onFailure { error ->
                if (resumed.compareAndSet(false, true)) {
                    cont.resumeWithException(error)
                }
            }
        }
    } ?: throw IOException("FilterNet action $method timed out")

    private fun normalizeLang(lang: String): String =
        if (lang.startsWith("en", ignoreCase = true)) "en" else "fa"
}
