package com.whitedns.vpn

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class FilterNetDiagnosticsUi(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val palette: WhiteDnsPalette,
    private val onSettingsApplied: () -> Unit,
) {
    private val adaptiveStore = SmartAdaptivePreferenceStore(activity)
    private val networkMonitor = DefaultNetworkMonitor(activity)
    private var scanJob: Job? = null
    private var currentReport: FilterNetReport? = FilterNetNetworkCache.latestReport.value
    private var activeRegions: List<String> = FilterNetJsonParser.DEFAULT_REGIONS.map { it.uppercase() }

    private lateinit var regionInput: MaterialAutoCompleteTextView
    private lateinit var engineVpnNoticeText: TextView
    private lateinit var quickButton: MaterialButton
    private lateinit var fullButton: MaterialButton
    private lateinit var cancelButton: MaterialButton
    private lateinit var progressContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var resultContainer: LinearLayout

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun isPersian(): Boolean =
        AppLanguagePreferenceStore(activity).read() == AppLanguage.Persian

    private fun panel(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(palette.surface)
            setStroke(dp(1), palette.outline)
        }
    }

    private fun sectionTitle(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        typeface = WhiteDnsBodyBoldTypeface
        setTextColor(palette.textPrimary)
        includeFontPadding = false
    }

    private fun bodyText(text: String, color: Int = palette.textSecondary, size: Float = 13f): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = size
            typeface = WhiteDnsBodyTypeface
            setTextColor(color)
            includeFontPadding = false
            setLineSpacing(dp(4).toFloat(), 1f)
        }

    fun buildView(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        }

        val introPanel = panel()
        introPanel.addView(bodyText(activity.getString(R.string.filternet_intro)))

        engineVpnNoticeText = bodyText(
            activity.getString(R.string.filternet_engine_vpn_notice),
            palette.amber,
            12f,
        ).apply {
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(palette.background)
                setStroke(dp(1), palette.amber)
            }
        }
        introPanel.addView(
            engineVpnNoticeText,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) },
        )

        val selectedRegion = adaptiveStore.read().region.uppercase()
        regionInput = MaterialAutoCompleteTextView(activity).apply {
            inputType = 0
            setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, activeRegions))
            setText(if (selectedRegion in activeRegions) selectedRegion else "IR", false)
            setTextColor(palette.textPrimary)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setOnItemClickListener { parent, _, position, _ ->
                val chosen = parent.getItemAtPosition(position)?.toString()?.trim().orEmpty()
                if (chosen.isNotEmpty()) {
                    adaptiveStore.saveRegion(chosen.lowercase())
                }
            }
            isFocusable = true
        }
        val regionLayout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.filternet_region_label)
            endIconMode = TextInputLayout.END_ICON_DROPDOWN_MENU
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            boxBackgroundColor = palette.background
            boxStrokeColor = palette.teal
            boxStrokeWidth = dp(1)
            boxStrokeWidthFocused = dp(1)
            defaultHintTextColor = ColorStateList.valueOf(palette.textSecondary)
            setBoxCornerRadii(dp(10).toFloat(), dp(10).toFloat(), dp(10).toFloat(), dp(10).toFloat())
            addView(regionInput)
        }
        introPanel.addView(
            regionLayout,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) },
        )

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        }
        quickButton = MaterialButton(activity).apply {
            setText(R.string.filternet_quick_scan)
            setAllCaps(false)
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(palette.teal)
            setTextColor(palette.background)
            isFocusable = true
            setOnClickListener { startScan(quick = true) }
        }
        fullButton = MaterialButton(activity).apply {
            setText(R.string.filternet_full_scan)
            setAllCaps(false)
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(palette.surface)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(palette.teal)
            setTextColor(palette.teal)
            isFocusable = true
            setOnClickListener { startScan(quick = false) }
        }
        actionsRow.addView(quickButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        actionsRow.addView(fullButton, LinearLayout.LayoutParams(0, dp(48), 1f))
        introPanel.addView(actionsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        cancelButton = MaterialButton(activity).apply {
            setText(R.string.filternet_cancel_scan)
            setAllCaps(false)
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(palette.surface)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(palette.red)
            setTextColor(palette.red)
            visibility = View.GONE
            isFocusable = true
            setOnClickListener { cancel() }
        }
        introPanel.addView(cancelButton, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })

        progressContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(palette.teal)
        }
        progressText = bodyText(activity.getString(R.string.filternet_scanning), palette.textPrimary, 12f)
        progressContainer.addView(progressBar, LinearLayout.LayoutParams(-1, -2))
        progressContainer.addView(progressText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        introPanel.addView(progressContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        root.addView(introPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })

        resultContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        }
        root.addView(resultContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        val credit = bodyText(activity.getString(R.string.filternet_credit), palette.textSecondary, 11f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(14), dp(8), dp(12))
            isFocusable = true
            setOnClickListener {
                runCatching {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/v7lthronyx1/filternet")),
                    )
                }
            }
        }
        root.addView(credit, LinearLayout.LayoutParams(-1, -2))

        renderReport(currentReport)
        return root
    }

    fun onOpened() {
        updateEngineVpnNotice()
        val latest = FilterNetNetworkCache.latestReport.value
        if (latest != null) {
            currentReport = latest
            if (::resultContainer.isInitialized) renderReport(latest)
        }
        scope.launch {
            val regions = FilterNetEngine.listRegions().map { it.uppercase() }
            if (::regionInput.isInitialized && regions.isNotEmpty()) {
                activeRegions = regions
                val saved = adaptiveStore.read().region.uppercase()
                regionInput.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, activeRegions))
                regionInput.setText(if (saved in activeRegions) saved else "IR", false)
            }
        }
    }

    private fun updateEngineVpnNotice() {
        if (!::engineVpnNoticeText.isInitialized) return
        val standaloneActive = EngineProfileStore(activity).selectedEngineId() != null &&
            currentVpnServiceState == VpnState.Started
        engineVpnNoticeText.visibility = if (standaloneActive) View.VISIBLE else View.GONE
    }

    fun cancel() {
        scanJob?.cancel()
        scanJob = null
        FilterNetEngine.cancelScan()
        if (::progressContainer.isInitialized) setRunningUi(false)
    }

    private fun startScan(quick: Boolean) {
        if (scanJob?.isActive == true) return
        setRunningUi(true)
        progressBar.progress = 5
        progressText.text = activity.getString(R.string.filternet_scanning)
        val region = adaptiveStore.read().region
        val lang = if (isPersian()) "fa" else "en"
        val candidate = networkMonitor.currentDefaultNetwork()
        val fp = candidate.failureCacheFingerprint()

        scanJob = scope.launch {
            try {
                val report = FilterNetEngine.runDiagnosis(
                    context = activity,
                    networkFingerprint = fp,
                    quick = quick,
                    skipSpeedtest = quick,
                    interfaceName = "",
                    localDns = candidate.primaryIpv4DnsOrEmpty(),
                    region = region,
                    lang = lang,
                    onProgress = { progress ->
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed && ::progressBar.isInitialized) {
                                progressBar.progress = progress.percent
                                progressText.text = "${stageLabel(progress.stage)} (${progress.percent}%)"
                            }
                        }
                    },
                )
                currentReport = report
                renderReport(report)
            } catch (_: CancellationException) {
            } catch (error: Throwable) {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.filternet_scan_failed, error.message ?: "error"),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                setRunningUi(false)
            }
        }
    }

    private fun setRunningUi(running: Boolean) {
        quickButton.isEnabled = !running
        fullButton.isEnabled = !running
        regionInput.isEnabled = !running
        cancelButton.visibility = if (running) View.VISIBLE else View.GONE
        progressContainer.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun stageLabel(stage: String): String = when (stage.lowercase()) {
        "region" -> activity.getString(R.string.filternet_stage_region)
        "probes" -> activity.getString(R.string.filternet_stage_probes)
        "dpi" -> activity.getString(R.string.filternet_stage_dpi)
        "cloud" -> activity.getString(R.string.filternet_stage_cloud)
        "speedtest" -> activity.getString(R.string.filternet_stage_speedtest)
        "analyze" -> activity.getString(R.string.filternet_stage_analyze)
        "done" -> activity.getString(R.string.filternet_stage_done)
        else -> activity.getString(R.string.filternet_scanning)
    }

    private fun renderReport(report: FilterNetReport?) {
        resultContainer.removeAllViews()
        if (report == null) {
            val emptyPanel = panel()
            emptyPanel.addView(bodyText(activity.getString(R.string.filternet_no_report)))
            resultContainer.addView(emptyPanel, LinearLayout.LayoutParams(-1, -2))
            return
        }

        val persian = isPersian()
        val s = report.summary
        val severityColor = when (s.censorshipSeverity.uppercase()) {
            "EXTREME", "CRITICAL", "HIGH" -> palette.red
            "MODERATE", "MEDIUM" -> palette.amber
            else -> palette.teal
        }

        val verdictPanel = panel()
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.filternet_score_label, s.healthScore)
                textSize = 16f
                typeface = WhiteDnsDisplayTypeface
                setTextColor(severityColor)
                includeFontPadding = false
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        headerRow.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.filternet_severity_label, s.censorshipSeverity)
                textSize = 12f
                typeface = WhiteDnsBodyBoldTypeface
                setTextColor(severityColor)
                includeFontPadding = false
            },
        )
        verdictPanel.addView(headerRow)
        if (report.isPartial) {
            verdictPanel.addView(
                bodyText(activity.getString(R.string.filternet_partial_badge), palette.amber, 11f),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) },
            )
        }
        val headline = s.headline(persian).ifBlank { s.rootCauseVerdict }
        verdictPanel.addView(
            bodyText(headline, palette.textPrimary, 14f),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) },
        )
        if (report.domesticDownloadMbps > 0.0 || report.internationalDownloadMbps > 0.0) {
            val speedLine = activity.getString(
                R.string.filternet_speed_comparison,
                String.format(java.util.Locale.US, "%.1f", report.domesticDownloadMbps),
                String.format(java.util.Locale.US, "%.0f", report.domesticPingMs),
                String.format(java.util.Locale.US, "%.1f", report.internationalDownloadMbps),
                String.format(java.util.Locale.US, "%.0f", report.internationalPingMs),
            )
            verdictPanel.addView(
                bodyText(speedLine, palette.textSecondary, 12f),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) },
            )
        }
        resultContainer.addView(verdictPanel, LinearLayout.LayoutParams(-1, -2))

        val layersPanel = panel()
        layersPanel.addView(sectionTitle(activity.getString(R.string.filternet_layers_title)))
        val chips = ChipGroup(activity).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        }
        fun addBadge(label: String, bad: Boolean) {
            chips.addView(
                Chip(activity).apply {
                    text = label
                    isCheckable = false
                    isClickable = false
                    textSize = 11f
                    setTextColor(if (bad) palette.red else palette.teal)
                    chipBackgroundColor = ColorStateList.valueOf(palette.background)
                    chipStrokeWidth = dp(1).toFloat()
                    chipStrokeColor = ColorStateList.valueOf(if (bad) palette.red else palette.teal)
                },
            )
        }
        addBadge(if (s.dnsSpoofed) "DNS: Spoofed" else "DNS: OK", s.dnsSpoofed)
        addBadge(if (s.bareIpDohWorks) "DoH IP: OK" else "DoH IP: Blocked", !s.bareIpDohWorks)
        addBadge(if (s.dotBlocked) "DoT: Blocked" else "DoT: OK", s.dotBlocked)
        addBadge(if (s.quicBlocked) "QUIC/UDP: Blocked" else "QUIC/UDP: OK", s.quicBlocked)
        addBadge(if (s.sniResetConfirmed) "SNI DPI: Active" else "SNI DPI: None", s.sniResetConfirmed)
        addBadge(if (s.antiFragTrapDetected) "Fragment Trap!" else "Fragment Trap: No", s.antiFragTrapDetected)
        addBadge(if (s.httpsRrStripped) "ECH/HTTPS RR: Stripped" else "ECH/HTTPS RR: OK", s.httpsRrStripped)
        addBadge(if (s.altPortsBlocked) "Alt Ports: Blocked" else "Alt Ports: OK", s.altPortsBlocked)
        layersPanel.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        resultContainer.addView(layersPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val recPanel = panel()
        recPanel.addView(sectionTitle(activity.getString(R.string.filternet_recommended_title)))
        val tuning = FilterNetAdaptationPolicy.computeTuning(report)
        val recLines = buildList {
            when (val f = tuning.fragmentDecision) {
                AdaptiveFragmentDecision.SuppressFragmentTrap ->
                    add(if (persian) "• Fragment: خاموش (تله‌ی Fragment شناسایی شد)" else "• Fragment: Off (trap detected)")
                is AdaptiveFragmentDecision.EnablePreset ->
                    add(if (persian) "• Fragment: روشن (پریست بهینه ${f.presetIndex + 1})" else "• Fragment: On (preset ${f.presetIndex + 1})")
                AdaptiveFragmentDecision.KeepUserSetting ->
                    add(if (persian) "• Fragment: بدون نیاز به تغییر" else "• Fragment: Keep current")
            }
            tuning.dnsOverride?.let { dns ->
                val target = if (dns.mode == DnsPrivacyMode.DoH) dns.dohUrl else dns.dotEndpoint
                add(if (persian) "• DNS: ${dns.mode.name} ($target)" else "• DNS: ${dns.mode.name} ($target)")
            }
            if (tuning.autoEchOverride == false) {
                add(if (persian) "• Auto-ECH: خاموش (جلوگیری از رد هندشیک)" else "• Auto-ECH: Off")
            }
            if (tuning.deprioritizeUdpProxies) {
                add(if (persian) "• پروتکل‌ها: اولویت با TCP/VLESS/WS/gRPC" else "• Protocols: Prioritize TCP/VLESS/WS/gRPC")
            }
            FilterNetAdaptationPolicy.recommendEmergencyEngine(report)?.takeIf { s.isSevere }?.let { rec ->
                add("• ${rec.title(persian)}")
            }
        }
        recPanel.addView(
            bodyText(recLines.joinToString("\n"), palette.textPrimary),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) },
        )
        val applyButton = MaterialButton(activity).apply {
            setText(R.string.filternet_apply_recommended)
            setAllCaps(false)
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(palette.teal)
            setTextColor(palette.background)
            isFocusable = true
            setOnClickListener {
                val applied = FilterNetAdaptationPolicy.applyRecommendedSettings(activity, report)
                onSettingsApplied()
                val msg = applied.lines(persian).joinToString("\n")
                Toast.makeText(
                    activity,
                    activity.getString(R.string.filternet_applied_toast) + "\n" + msg,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        recPanel.addView(applyButton, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })
        resultContainer.addView(recPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val findings = s.findings(persian)
        if (findings.isNotEmpty()) {
            val findingsPanel = panel()
            findingsPanel.addView(sectionTitle(activity.getString(R.string.filternet_findings_title)))
            findingsPanel.addView(
                bodyText(findings.joinToString("\n") { "• $it" }),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) },
            )
            resultContainer.addView(findingsPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }

        val playbook = s.aggressivePlaybook(persian)
        if (playbook.isNotEmpty()) {
            val playPanel = panel()
            playPanel.addView(sectionTitle(activity.getString(R.string.filternet_playbook_title)))
            playPanel.addView(
                bodyText(playbook.joinToString("\n") { "• $it" }),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) },
            )
            resultContainer.addView(playPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }

        val exportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        }
        val exportHtmlBtn = MaterialButton(activity).apply {
            setText(R.string.filternet_export_html)
            setAllCaps(false)
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(palette.surface)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(palette.teal)
            setTextColor(palette.teal)
            isFocusable = true
            setOnClickListener { exportHtml(report) }
        }
        val copyBtn = MaterialButton(activity).apply {
            setText(R.string.filternet_copy_summary)
            setAllCaps(false)
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(palette.surface)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(palette.outline)
            setTextColor(palette.textPrimary)
            isFocusable = true
            setOnClickListener { copySummary(report) }
        }
        exportRow.addView(exportHtmlBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        exportRow.addView(copyBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        resultContainer.addView(exportRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }

    private fun exportHtml(report: FilterNetReport) {
        scope.launch {
            try {
                val htmlFile = FilterNetEngine.renderHtmlReport(activity, report)
                val uri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.updates",
                    htmlFile,
                )
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/html"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "FilterNet Report (${report.reportId})")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(share, activity.getString(R.string.filternet_export_html)))
            } catch (error: Throwable) {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.filternet_export_failed, error.message ?: "error"),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun copySummary(report: FilterNetReport) {
        val persian = isPersian()
        val text = buildString {
            append(report.shortDiagnosticLine())
            append("\n")
            append(report.summary.headline(persian))
            report.summary.findings(persian).forEach {
                append("\n• ").append(it)
            }
        }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("FilterNet summary", text))
        Toast.makeText(activity, R.string.filternet_summary_copied, Toast.LENGTH_SHORT).show()
    }
}
