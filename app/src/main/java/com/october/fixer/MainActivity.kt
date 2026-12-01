package com.october.fixer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.graphics.Color
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    private lateinit var button: View
    private lateinit var mascot: ImageView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var tgSwitch: Switch
    private lateinit var updateButton: View
    private lateinit var mm2Sub: TextView
    private lateinit var settingsScreen: SettingsScreen
    private lateinit var interfaceEffects: InterfaceEffects
    private lateinit var dotRing: DotRingView
    private lateinit var snow: SnowView
    private lateinit var helpReport: HelpReportFlow
    private lateinit var helpSpotlight: HelpSpotlight
    private lateinit var helpButton: View
    private var pickInProgress = false
    private var reportToSave: String? = null

    private val animationSettingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = renderInterfaceEffects()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = render()
    }

    private enum class Look { OFF, CONNECTING, ON }

    private var look: Look? = null
    private var connecting = false
    private var vpnConsentPending = false
    private var vpnConsentHelpId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reportToSave = savedInstanceState?.getString(STATE_REPORT_TO_SAVE)
        vpnConsentPending = savedInstanceState?.getBoolean(STATE_VPN_CONSENT) == true
        vpnConsentHelpId = savedInstanceState?.getString(STATE_VPN_CONSENT_HELP_ID)
        manualUpdateRequested = savedInstanceState?.getBoolean(STATE_MANUAL_UPDATE) == true
        connecting = vpnConsentPending
        setContentView(R.layout.activity_main)
        button = findViewById(R.id.toggle)
        mascot = findViewById(R.id.mascot)
        status = findViewById(R.id.status)
        hint = findViewById(R.id.hint)
        setupTelegram()
        updateButton = findViewById(R.id.updateApp)
        updateButton.setOnClickListener { availableUpdate?.let(::openUpdate) }
        findViewById<View>(R.id.author).setOnClickListener {
            // straight into Telegram if it is installed, otherwise the browser (no app chooser)
            for (url in listOf(AUTHOR_TG, getString(R.string.author_telegram_url))) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    break
                } catch (_: Exception) {
                }
            }
        }
        findViewById<View>(R.id.donate).setOnClickListener { askDonate() }
        val host = findViewById<FrameLayout>(android.R.id.content)
        interfaceEffects = InterfaceEffects(this)
        dotRing = findViewById(R.id.interfaceParticles)
        snow = findViewById(R.id.interfaceSnow)
        renderInterfaceEffects()
        helpButton = findViewById(R.id.helpReport)
        helpReport = HelpReportFlow(
            this, ::requestVpnStart, { vpnConsentPending && vpnConsentHelpId == it }, ::vpnStartTimedOut,
            ::shareReportInTelegram, ::saveReport, ::openReportAdminChat,
        )
        helpReport.restore(savedInstanceState)
        helpSpotlight = HelpSpotlight(this, host, helpButton, ::openHelpReport)
        helpButton.setOnClickListener { openHelpReport() }
        helpButton.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> showHelpIntro() }
        settingsScreen = SettingsScreen(
            this, host, ::saveDomain, ::enableTelegramProxy, ::confirmReportShare,
            checkUpdates = { checkUpdate(manual = true) }, openServiceHelp = ::openHelpReport,
            interfaceEffects = interfaceEffects, onInterfaceEffectChanged = ::renderInterfaceEffects, onHomeShown = {
                render()
                showHelpIntro()
            },
        )
        findViewById<View>(R.id.settings).setOnClickListener { settingsScreen.show() }
        settingsScreen.restoreState(savedInstanceState)
        mm2Sub = findViewById(R.id.mm2Sub)
        findViewById<View>(R.id.mm2Row).setOnClickListener { showServerPicker() }
        button.setOnClickListener { onToggle() }
        UpdateMonitor.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onStart() {
        super.onStart()
        helpReport.startWatchingConnections()
        val f = IntentFilter(FixVpnService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, f)
        }
        if (!FixVpnService.running) Diagnostics.noteServiceKilled(this)
        checkUpdate(manual = manualUpdateRequested)
    }

    override fun onStop() {
        helpReport.saveDraft()
        helpReport.stopWatchingConnections()
        unregisterReceiver(receiver)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_REPORT_TO_SAVE, reportToSave)
        outState.putBoolean(STATE_VPN_CONSENT, vpnConsentPending)
        outState.putString(STATE_VPN_CONSENT_HELP_ID, vpnConsentHelpId)
        outState.putBoolean(STATE_MANUAL_UPDATE, manualUpdateRequested || pendingManualUpdate)
        helpReport.saveState(outState)
        settingsScreen.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (!helpSpotlight.dismiss() && !settingsScreen.back()) super.onBackPressed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !resumed || !::helpReport.isInitialized) return
        if (!helpReport.resume()) showHelpIntro()
    }

    override fun onDestroy() {
        helpReport.destroy()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, animationSettingsObserver,
        )
        renderInterfaceEffects()
        UpdateMonitor.clearInstalled(this)
        privateDnsBlocked = NetworkFacts.privateDnsBlocks(this)
        render()
        showHelpIntro()
        Mm2.last?.let { mm2Sub.text = "Последний: $it" }
        handleServerRetry(intent)
        if (pendingManualUpdate) {
            pendingManualUpdate = false
            availableUpdate?.let(::openUpdate)
        }
        helpReport.hostResumed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleServerRetry(intent)
    }

    /** A manual check can use the foreground request still in flight. */
    private fun checkUpdate(manual: Boolean = false) {
        if (manual) {
            manualUpdateRequested = true
            settingsScreen.showUpdateFeedback(getString(R.string.settings_update_running), checking = true)
        }
        if (updateCheckInProgress) return
        updateCheckInProgress = UpdateMonitor.check(this, skipInterval = true, done = ::finishUpdateCheck)
    }

    private fun finishUpdateCheck(result: Updater.CheckResult) {
        updateCheckInProgress = false
        val manual = manualUpdateRequested
        manualUpdateRequested = false
        if (isFinishing || isDestroyed) return
        when (result) {
            is Updater.CheckResult.Available -> availableUpdate = result.release
            Updater.CheckResult.Current -> availableUpdate = null
            else -> Unit
        }
        updateButton.visibility = if (availableUpdate == null) View.GONE else View.VISIBLE

        if (manual) {
            val message = when (result) {
                is Updater.CheckResult.Available -> getString(R.string.settings_update_available, result.release.name)
                Updater.CheckResult.Current -> getString(R.string.settings_update_current)
                Updater.CheckResult.DnsFailure -> getString(R.string.settings_update_dns_error)
                Updater.CheckResult.Timeout -> getString(R.string.settings_update_timeout)
                Updater.CheckResult.NetworkFailure -> getString(R.string.settings_update_network_error)
                Updater.CheckResult.InvalidResponse -> getString(R.string.settings_update_invalid)
                is Updater.CheckResult.HttpFailure -> getString(R.string.settings_update_http_error, result.code)
            }
            settingsScreen.showUpdateFeedback(message)
            if (result is Updater.CheckResult.Available) {
                if (resumed) openUpdate(result.release) else pendingManualUpdate = true
            }
        } else if (result is Updater.CheckResult.Available && shouldOfferOnEntry(result.release.code)) {
            // On entry the update window opens by itself; returning from YouTube or a game within the hour does not repeat it.
            lastEntryOffer = result.release.code to SystemClock.elapsedRealtime()
            if (resumed && !vpnConsentPending) openUpdate(result.release) else pendingManualUpdate = true
        }
    }

    private fun shouldOfferOnEntry(code: Int): Boolean {
        val (offered, at) = lastEntryOffer ?: return true
        return offered != code || SystemClock.elapsedRealtime() - at >= ENTRY_OFFER_GAP_MS
    }

    private fun openUpdate(release: Updater.Release) {
        if (resumed && !isFinishing && !isDestroyed) startActivity(UpdateActivity.offer(this, release))
    }

    override fun onPause() {
        helpReport.hostPaused()
        resumed = false
        contentResolver.unregisterContentObserver(animationSettingsObserver)
        renderInterfaceEffects()
        super.onPause()
    }

    private fun renderInterfaceEffects() {
        val systemMotion = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        val animate = systemMotion && resumed
        renderButtonAppearance()
        dotRing.setMotionEnabled(animate)
        snow.visibility = if (interfaceEffects.snowEnabled && systemMotion) View.VISIBLE else View.GONE
        snow.setMotionEnabled(animate)
    }

    private fun renderButtonAppearance() {
        val particlesEnabled = interfaceEffects.particlesEnabled
        val on = look == Look.ON
        val showParticles = particlesEnabled && on
        dotRing.visibility = when {
            !particlesEnabled -> View.GONE
            showParticles -> View.VISIBLE
            else -> View.INVISIBLE
        }
        button.setBackgroundResource(when {
            showParticles -> 0
            on -> R.drawable.btn_core_on
            else -> R.drawable.btn_core
        })
    }

    private fun onToggle() {
        if (connecting) return
        buzz(if (FixVpnService.running) VibrationEffect.EFFECT_TICK else VibrationEffect.EFFECT_CLICK, 15)
        if (FixVpnService.running) {
            connecting = false
            startService(Intent(this, FixVpnService::class.java).setAction(FixVpnService.ACTION_STOP))
        } else {
            requestVpnStart()
        }
    }

    private fun requestVpnStart(helpId: String? = null) {
        if (FixVpnService.running || connecting || vpnConsentPending) return
        note = null
        FixVpnService.lastError = null // the last attempt's error would cancel "connecting" in render()
        connecting = true
        render()
        if (!canContinueVpnStart(helpId)) return
        try {
            val prep = VpnService.prepare(this)
            if (!canContinueVpnStart(helpId)) return
            if (prep != null) {
                vpnConsentHelpId = helpId
                vpnConsentPending = true
                startActivityForResult(prep, REQ_VPN)
            } else {
                Diagnostics.recordVpnStage(this, "vpn_request", "ok")
                startVpn()
            }
        } catch (_: RuntimeException) {
            vpnStartRejected()
        }
    }

    private fun canContinueVpnStart(helpId: String?): Boolean {
        if (helpId == null || helpReport.canStartVpn(helpId)) return true
        connecting = false
        render()
        return false
    }

    private fun startVpn() {
        val i = Intent(this, FixVpnService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (_: RuntimeException) {
            vpnStartRejected()
        }
    }

    private fun vpnStartRejected() {
        Diagnostics.recordVpnStage(this, "vpn_request", "start_rejected")
        vpnConsentPending = false
        vpnConsentHelpId = null
        connecting = false
        note = "Android не смог запустить VPN"
        helpReport.startRejected()
        render()
    }

    private fun vpnStartTimedOut() {
        connecting = false
        note = getString(R.string.help_collect_start_failed)
        render()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SAVE_REPORT) {
            val report = reportToSave
            reportToSave = null
            val uri = data?.data
            if (resultCode == RESULT_OK && report != null && uri != null) writeReport(uri, report)
            return
        }
        if (requestCode != REQ_VPN) return
        val helpId = vpnConsentHelpId
        vpnConsentPending = false
        vpnConsentHelpId = null
        if (!canContinueVpnStart(helpId)) return
        if (resultCode == RESULT_OK) {
            Diagnostics.recordVpnStage(this, "vpn_request", "ok")
            startVpn()
        } else {
            Diagnostics.recordVpnStage(this, "vpn_request", "permission_missing")
            connecting = false
            note = "Разрешение на VPN не дано"
            helpReport.startRejected(consentDenied = true)
        }
        render()
    }

    private fun tgDomain() = FixVpnService.tgDomain(this)

    private fun saveDomain(d: String) {
        val before = tgDomain()
        getSharedPreferences(FixVpnService.PREFS, MODE_PRIVATE).edit().apply {
            if (d.isEmpty() || d == FixVpnService.DEFAULT_TG_DOMAIN) remove(FixVpnService.KEY_TG_DOMAIN)
            else putString(FixVpnService.KEY_TG_DOMAIN, d)
        }.apply()
        if (tgDomain() != before && FixVpnService.running) {
            startService(Intent(this, FixVpnService::class.java).setAction(FixVpnService.ACTION_RESTART))
        }
    }

    private fun cardDialog(view: View): Dialog {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(view)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.7f)
            decorView.setPadding(20f.dp(), 0, 20f.dp(), 0)
        }
        return d
    }

    private fun confirmReportShare(report: String) {
        AlertDialog.Builder(this, R.style.SettingsConfirmation)
            .setTitle(R.string.report_share_title)
            .setMessage(R.string.report_share_message)
            .setNeutralButton(R.string.cancel, null)
            .setNegativeButton(R.string.report_save) { _, _ -> saveReport(report) }
            .setPositiveButton(R.string.report_share_telegram) { _, _ -> shareReportInTelegram(report) }
            .show()
    }

    private fun shareReportInTelegram(report: String) {
        val uri = try {
            ReportFileProvider.create(this, report)
        } catch (_: IOException) {
            Toast.makeText(this, R.string.report_save_failed, Toast.LENGTH_SHORT).show()
            confirmReportShare(report)
            return
        }
        val share = Intent(Intent.ACTION_SEND).apply {
            type = ReportFileProvider.MIME_TYPE
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(ReportFileProvider.FILE_NAME, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        for (telegram in TELEGRAM_PACKAGES) {
            try {
                startActivity(share.setPackage(telegram))
                return
            } catch (_: ActivityNotFoundException) {
                // Try the next Telegram client.
            } catch (_: SecurityException) {
            }
        }
        AlertDialog.Builder(this, R.style.SettingsConfirmation)
            .setTitle(R.string.report_telegram_unavailable)
            .setMessage(R.string.report_manual_share)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.help_report_open_chat) { _, _ -> openReportAdminChat() }
            .setPositiveButton(R.string.report_save) { _, _ -> saveReport(report) }
            .show()
    }

    private fun openReportAdminChat() {
        for (link in listOf("tg://resolve?domain=$REPORT_ADMIN", "https://t.me/$REPORT_ADMIN")) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        Toast.makeText(this, R.string.settings_link_unavailable, Toast.LENGTH_SHORT).show()
    }

    private fun saveReport(report: String) {
        val create = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = ReportFileProvider.MIME_TYPE
            putExtra(Intent.EXTRA_TITLE, ReportFileProvider.FILE_NAME)
        }
        reportToSave = report
        try {
            startActivityForResult(create, REQ_SAVE_REPORT)
        } catch (_: ActivityNotFoundException) {
            reportToSave = null
            Toast.makeText(this, R.string.report_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun writeReport(uri: Uri, report: String) {
        Thread {
            val message = try {
                val output = contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
                output.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
                R.string.report_saved
            } catch (_: IOException) {
                R.string.report_save_failed
            } catch (_: SecurityException) {
                R.string.report_save_failed
            }
            runOnUiThread {
                if (!isDestroyed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun askDonate() {
        val view = layoutInflater.inflate(R.layout.dialog_donate, null)
        val d = cardDialog(view)
        view.findViewById<View>(R.id.donateGo).setOnClickListener {
            buzz(VibrationEffect.EFFECT_TICK, 15)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DONATE_URL)))
            } catch (_: Exception) {
                android.widget.Toast.makeText(this, "Нет браузера", android.widget.Toast.LENGTH_SHORT).show()
            }
            d.dismiss()
        }
        view.findViewById<View>(R.id.donateLater).setOnClickListener { d.dismiss() }
        d.show()
    }

    @Suppress("DEPRECATION") // adjustResize still handles the keyboard for this floating Dialog window.
    private fun showServerPicker() {
        val view = layoutInflater.inflate(R.layout.dialog_server_picker, null)
        val dialog = cardDialog(view)
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        ServerPicker(view, dialog) { id, done -> pickServer(id, done) }
        dialog.show()
    }

    private fun handleServerRetry(intent: Intent) {
        val token = intent.getStringExtra(FixVpnService.EXTRA_SERVER_RETRY) ?: return
        intent.removeExtra(FixVpnService.EXTRA_SERVER_RETRY)
        if (token == Mm2.pickToken && FixVpnService.running) pickServer(Mm2.armedPlaceId)
    }

    /**
     * Starts a server pick on a worker thread. [onResult] runs on the UI thread with the outcome unless
     * cancelled. Returns the cancel flag, or null when nothing was started (busy or cooling down).
     */
    private fun pickServer(placeId: Long, onResult: ((PickResult) -> Unit)? = null): AtomicBoolean? {
        if (pickInProgress) {
            Toast.makeText(this, "Подожди, сервер ещё подбирается", Toast.LENGTH_SHORT).show()
            return null
        }
        val wait = Mm2.lastPick + Mm2.COOLDOWN_MS - SystemClock.elapsedRealtime()
        if (Mm2.lastPick != 0L && wait > 0) {
            Toast.makeText(this, "Повтори через ${(wait + 999) / 1000} с", Toast.LENGTH_SHORT).show()
            return null
        }
        pickInProgress = true
        mm2Sub.text = "Ищу свободный сервер…"
        val cancel = AtomicBoolean(false)
        Thread({
            var result: PickResult = PickResult.Offline
            try {
                result = Mm2.next(placeId, cancel::get)
            } catch (_: Throwable) {
                result = PickResult.Offline // shown as «Нет связи с Roblox» by finishPick
            } finally {
                runOnUiThread {
                    pickInProgress = false
                    if (cancel.get()) {
                        mm2Sub.text = Mm2.last?.let { "Последний: $it" } ?: getString(R.string.choose_server_subtitle)
                    } else if (!isFinishing && !isDestroyed) {
                        finishPick(placeId, result, onResult)
                    }
                }
            }
        }, "roblox-pick").start()
        return cancel
    }

    private fun finishPick(placeId: Long, result: PickResult, onResult: ((PickResult) -> Unit)?) {
        when (result) {
            is PickResult.Server -> {
                val measure = FixVpnService.running
                if (measure) Mm2.arm(placeId)
                if (joinServer(placeId, result.jobId)) {
                    Mm2.lastPick = SystemClock.elapsedRealtime()
                    mm2Sub.text = if (measure) "Вход · пинг придёт уведомлением" else "Вход · замер доступен с VPN"
                } else {
                    Mm2.disarm()
                    mm2Sub.text = "Не удалось открыть Roblox"
                }
            }
            // the error is shown by the picker dialog; the main screen goes back to its normal subtitle
            else -> mm2Sub.text = Mm2.last?.let { "Последний: $it" } ?: getString(R.string.choose_server_subtitle)
        }
        onResult?.invoke(result)
    }

    private fun joinServer(placeId: Long, jobId: String): Boolean {
        val app = Intent(Intent.ACTION_VIEW, Mm2.joinUri(placeId, jobId)).setPackage(FixVpnService.ROBLOX)
        val web = Intent(Intent.ACTION_VIEW, Mm2.webJoinUri(placeId, jobId))
        for (intent in listOf(app, web)) {
            try {
                startActivity(intent)
                return true
            } catch (_: android.content.ActivityNotFoundException) {
            }
        }
        return false
    }

    private fun setupTelegram() {
        tgSwitch = findViewById(R.id.tgSwitch)
        tgSwitch.isChecked = FixVpnService.tgEnabled(this)
        tgSwitch.setOnCheckedChangeListener { _, enabled ->
            getSharedPreferences(FixVpnService.PREFS, MODE_PRIVATE).edit()
                .putBoolean(FixVpnService.KEY_TG, enabled).apply()
            if (enabled) {
                if (!FixVpnService.running) {
                    Toast.makeText(this, R.string.telegram_proxy_requires_vpn, Toast.LENGTH_LONG).show()
                }
                addProxyToTelegram()
            } else {
                Toast.makeText(this, R.string.telegram_proxy_disable_in_client, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun enableTelegramProxy() {
        if (tgSwitch.isChecked) addProxyToTelegram() else tgSwitch.isChecked = true
    }

    /** Telegram reaches Fixer as an MTProto proxy; this link opens its "Connect proxy?" sheet. */
    private fun addProxyToTelegram() {
        val link = try {
            TgBridge.link(TgBridge.parseSecret(FixVpnService.tgSecret(this)))
        } catch (_: IllegalArgumentException) {
            Toast.makeText(this, R.string.telegram_proxy_bad_secret, Toast.LENGTH_LONG).show()
            return
        }
        val target = Intent(Intent.ACTION_VIEW, Uri.parse(link))
        try {
            if (packageManager.queryIntentActivities(target, PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()) {
                startActivity(Intent.createChooser(target, getString(R.string.telegram_proxy_chooser)))
                return
            }
        } catch (_: ActivityNotFoundException) {
        }
        Toast.makeText(this, R.string.telegram_proxy_no_handler, Toast.LENGTH_LONG).show()
    }

    private fun showHelpIntro() {
        if (resumed && hasWindowFocus() && !isFinishing && !isDestroyed) helpSpotlight.showIfNeeded()
    }

    private fun openHelpReport() {
        val service = DiagnosticService.TELEGRAM.takeIf { FixVpnService.running && FixVpnService.tgError != null }
        helpReport.open(service)
    }

    private fun render() {
        val on = FixVpnService.running
        val vpnError = FixVpnService.lastError
        if (on || vpnError != null) connecting = false
        val next = when {
            on -> Look.ON
            connecting -> Look.CONNECTING
            else -> Look.OFF
        }
        if (next != look) {
            val previous = look
            look = next
            if ((previous == Look.ON) != on) renderButtonAppearance()
            renderMascot(previous, next)
            status.setTextColor(getColor(if (on) R.color.accent else R.color.text_secondary))
            status.text = when (next) {
                Look.ON -> "Подключено"
                Look.CONNECTING -> "Подключаю…"
                Look.OFF -> "Отключено"
            }
            button.contentDescription = when (next) {
                Look.ON -> "Выключить SV Fixer"
                Look.CONNECTING -> "Подключаю SV Fixer"
                Look.OFF -> "Включить SV Fixer"
            }
        }

        val problem = when (next) {
            Look.ON -> listOfNotNull(FixVpnService.notice, FixVpnService.tgError?.let { "Telegram: $it" })
                .joinToString("\n").takeIf { it.isNotEmpty() }
            Look.CONNECTING -> null
            Look.OFF -> vpnError ?: note ?: interruptedVpnMessage()
        }
        val warnPrivateDns = problem == null && next != Look.CONNECTING && privateDnsBlocked
        helpButton.isActivated = problem != null || warnPrivateDns
        hint.visibility = if (problem != null || warnPrivateDns) View.VISIBLE else View.GONE
        hint.text = when {
            problem != null -> getString(R.string.problem_diagnostics, problem)
            warnPrivateDns -> "Выключи «Частный DNS» в настройках сети, чтобы Fixer мог исправить загрузку иконок Roblox"
            else -> null
        }
        when {
            problem != null -> hint.setOnClickListener { openHelpReport() }
            warnPrivateDns -> hint.setOnClickListener {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                }
            }
            else -> {
                hint.setOnClickListener(null)
                hint.isClickable = false
            }
        }
        helpReport.vpnChanged()
    }

    private fun renderMascot(previous: Look?, next: Look) {
        val awake = next != Look.OFF
        if (previous != null && awake == (previous != Look.OFF)) return
        val drawable = when {
            awake && previous == null -> R.drawable.mascot_awake
            awake -> R.drawable.mascot_wake
            previous == null -> R.drawable.mascot_asleep
            else -> R.drawable.mascot_sleep
        }
        (mascot.drawable as? AnimatedVectorDrawable)?.stop()
        mascot.setImageResource(drawable)
        (mascot.drawable as AnimatedVectorDrawable).start()
    }

    private fun interruptedVpnMessage(): String? {
        val code = Diagnostics.pendingServiceKill(this) ?: return null
        val message = when (code) {
            "exit_low_memory" -> R.string.vpn_interrupted_memory
            "exit_user_requested" -> R.string.vpn_interrupted_user
            "exit_crash" -> R.string.vpn_interrupted_crash
            "exit_anr" -> R.string.vpn_interrupted_unresponsive
            "exit_excessive_resource" -> R.string.vpn_interrupted_resources
            "exit_signaled" -> R.string.vpn_interrupted_signal
            else -> R.string.vpn_interrupted_unknown
        }
        return getString(message)
    }

    private fun buzz(effect: Int, fallbackMs: Long) {
        try {
            val v = getSystemService(Vibrator::class.java) ?: return
            when {
                Build.VERSION.SDK_INT >= 29 -> v.vibrate(VibrationEffect.createPredefined(effect))
                Build.VERSION.SDK_INT >= 26 -> v.vibrate(VibrationEffect.createOneShot(fallbackMs, VibrationEffect.DEFAULT_AMPLITUDE))
                else -> @Suppress("DEPRECATION") v.vibrate(fallbackMs)
            }
        } catch (_: Exception) {
        }
    }

    private fun Float.dp() = (this * resources.displayMetrics.density).toInt()

    private var note: String? = null
    private var resumed = false
    private var privateDnsBlocked = false
    private var updateCheckInProgress = false
    private var manualUpdateRequested = false
    private var pendingManualUpdate = false
    private var availableUpdate: Updater.Release? = null

    companion object {
        private const val REQ_VPN = 1
        private const val REQ_SAVE_REPORT = 3
        private const val STATE_REPORT_TO_SAVE = "report_to_save"
        private const val STATE_VPN_CONSENT = "help_report_vpn_consent"
        private const val STATE_VPN_CONSENT_HELP_ID = "help_report_vpn_consent_id"
        private const val STATE_MANUAL_UPDATE = "manual_update_requested"
        private const val ENTRY_OFFER_GAP_MS = 3600_000L
        /** Release code and time of the last automatic offer; process-wide so recreation does not repeat it. */
        private var lastEntryOffer: Pair<Int, Long>? = null
        private const val AUTHOR_TG = "tg://resolve?domain=sanyavibecoder"
        private const val REPORT_ADMIN = "sanyaromatic"
        internal val TELEGRAM_PACKAGES = listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram")
        private const val DONATE_URL = "https://pay.cloudtips.ru/p/03c080d5"
    }
}
