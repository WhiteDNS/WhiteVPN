package com.whitedns.vpn

import com.follow.clash.core.Core
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

internal object CoreEventDispatcher {
    private val installed = AtomicBoolean(false)
    private val progressListeners = CopyOnWriteArraySet<(FilterNetProgress) -> Unit>()
    private val rawListeners = CopyOnWriteArraySet<(String) -> Unit>()

    fun ensureInstalled() {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            Core.callSetEventListener { payload ->
                if (payload.isNullOrBlank()) return@callSetEventListener
                dispatch(payload)
            }
        }.onFailure {
            installed.set(false)
        }
    }

    fun addProgressListener(listener: (FilterNetProgress) -> Unit) {
        ensureInstalled()
        progressListeners.add(listener)
    }

    fun removeProgressListener(listener: (FilterNetProgress) -> Unit) {
        progressListeners.remove(listener)
    }

    fun addRawListener(listener: (String) -> Unit) {
        ensureInstalled()
        rawListeners.add(listener)
    }

    fun removeRawListener(listener: (String) -> Unit) {
        rawListeners.remove(listener)
    }

    internal fun dispatch(payload: String) {
        parseProgressMessage(payload)?.let { progress ->
            progressListeners.forEach { listener ->
                runCatching { listener(progress) }
            }
        }
        rawListeners.forEach { listener ->
            runCatching { listener(payload) }
        }
    }

    internal fun parseProgressMessage(payload: String): FilterNetProgress? {
        val root = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        if (root.optString("method") != "message") return null
        val message = root.optJSONObject("data") ?: return null
        if (message.optString("type") != "filternetProgress") return null
        val data = message.optJSONObject("data") ?: return null
        val scanId = data.optString("scanId")
        val stage = data.optString("stage")
        val percent = data.optInt("percent", 0).coerceIn(0, 100)
        val detail = data.optString("detail")
        if (stage.isBlank()) return null
        return FilterNetProgress(
            scanId = scanId,
            stage = stage,
            percent = percent,
            detail = detail,
        )
    }
}
