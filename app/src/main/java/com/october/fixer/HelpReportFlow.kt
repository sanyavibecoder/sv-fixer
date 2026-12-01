package com.october.fixer

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class HelpReportFlow(
    private val activity: Activity,
    private val startVpn: (String) -> Unit,
    private val awaitingConsent: (String) -> Boolean,
    private val vpnStartTimedOut: () -> Unit,
    private val share: (String) -> Unit,
    private val save: (String) -> Unit,
    private val openAdmin: () -> Unit,
) {
    private enum class Stage { STARTING, SAMPLING, REPRODUCING, CHECKING, SAVING }
    private enum class Mode { QUICK, GUIDED, LOCAL }

    private data class Feedback(val message: Int, val startupFailure: HelpReport.StartupFailure? = null)

    private class Collection(
        val draft: HelpReport.Draft,
        val mode: Mode,
        val start: NetworkFacts.HelpConnection,
        val startupFailure: HelpReport.StartupFailure?,
        val id: String = UUID.randomUUID().toString(),
    ) {
        val focuses = draft.services.sortedBy(DiagnosticService::ordinal).map { service ->
            DiagnosticFocus(service, draft.symptom.takeIf { service == DiagnosticService.YOUTUBE })
        }
        val includesYoutube = DiagnosticService.YOUTUBE in draft.services
        val youtubeSymptom = draft.symptom.takeIf { includesYoutube }
        val sharedYoutubePlayback = youtubeSymptom?.video == true && draft.services.count { it != DiagnosticService.OTHER } > 1
        var stage = Stage.STARTING
        var deadline = SystemClock.elapsedRealtime() + VPN_START_TIMEOUT
        var samples: List<ServiceDiagnosticRun> = emptyList()
        var sampleSkip: String? = null
        var checkingNetwork = false
        var checkTime = 0L
        var reproductionEnded = false
        var reproductionTimedOut = false
        var reproductionNetworkLost = false
        var youtubeTimer: YoutubeMeasurementNotification? = null
        val launches = mutableMapOf<DiagnosticService, Boolean>()
        var vpnInterrupted = false
        val timeout = Runnable { finishReproduction(timedOut = true) }

        fun makeSamples(guided: Boolean = false) {
            samples = focuses.map {
                ServiceDiagnosticRun(it, observePlayback = guided && it.symptom?.video == true,
                    observeFeed = guided && it.symptom == YoutubeSymptom.FEED)
            }
        }

        fun finishReproduction(timedOut: Boolean = false, networkLost: Boolean = false) {
            if (reproductionEnded) return
            reproductionHandler.removeCallbacks(timeout)
            reproductionEnded = true
            reproductionTimedOut = timedOut
            reproductionNetworkLost = networkLost
            samples.forEach { it.finish() }
            youtubeTimer?.finish(networkLost || vpnInterrupted)
        }

        fun discard() {
            reproductionHandler.removeCallbacks(timeout)
            clearYoutubeTimer()
            samples.forEach { ServiceDiagnosticRun.discard(it) }
        }

        fun clearYoutubeTimer() {
            youtubeTimer?.cancel()
            youtubeTimer = null
        }
    }

    private val app = activity.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var task: Future<*>? = null
    private var collection: Collection? = null
    private var dialog: AlertDialog? = null
    private var stageLabel: TextView? = null
    private var timeLabel: TextView? = null
    private var progress: ProgressBar? = null
    private var appButtons: View? = null
    private var launchHint: TextView? = null
    private var formButtons: (() -> Unit)? = null
    private var edit: EditText? = null
    private var selection = linkedSetOf<DiagnosticService>()
    private var symptom: YoutubeSymptom? = null
    private var youtubeQuality = HelpReport.YoutubeQuality.UNKNOWN
    private var comment = ""
    private var pendingFeedback: Feedback? = null
    private var formFeedback: Feedback? = null
    private var restoreForm = false
    private var restoreReady = false
    private val tick = Runnable { updateProgress() }
    private val refreshConnection = Runnable { vpnChanged() }
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val networkCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val blockedNetworks = ConcurrentHashMap<Network, Boolean>()
    @Volatile private var foreground = false
    private var activityResumed = false

    fun hostResumed() {
        activityResumed = true
        formButtons?.invoke()
        if (collection?.stage == Stage.STARTING) updateProgress()
    }

    fun hostPaused() {
        activityResumed = false
    }

    fun startWatchingConnections() {
        foreground = true
        watchConnections { connectivity.registerDefaultNetworkCallback(it, handler) }
        val physical = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        watchConnections(trackAccess = true) { connectivity.registerNetworkCallback(physical, it, handler) }
    }

    private fun watchConnections(trackAccess: Boolean = false, register: (ConnectivityManager.NetworkCallback) -> Unit) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refreshConnectionSoon()
            override fun onLost(network: Network) {
                if (trackAccess) blockedNetworks.remove(network)
                refreshConnectionSoon()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refreshConnectionSoon()
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (trackAccess) blockedNetworks[network] = blocked
            }
        }
        try {
            register(callback)
            networkCallbacks.add(callback)
        } catch (_: RuntimeException) {
            // Resume and action handlers still query the current connection.
        }
    }

    private fun refreshConnectionSoon() {
        handler.removeCallbacks(refreshConnection)
        handler.post(refreshConnection)
    }

    fun stopWatchingConnections() {
        foreground = false
        val run = collection
        if (run?.stage == Stage.CHECKING && run.includesYoutube && run.checkingNetwork) {
            cancel()
            pendingFeedback = Feedback(R.string.help_collect_interrupted)
        }
        networkCallbacks.forEach { connectivity.unregisterNetworkCallback(it) }
        networkCallbacks.clear()
        blockedNetworks.clear()
        handler.removeCallbacks(refreshConnection)
    }

    fun open(suggestedService: DiagnosticService?) {
        if (collection != null || dialog?.isShowing == true) return
        if (selection.isEmpty() && suggestedService != null) selection.add(suggestedService)
        showForm(formFeedback)
    }

    fun resume(): Boolean {
        if (dialog?.isShowing == true) return true
        val run = collection
        if (run?.stage == Stage.REPRODUCING) {
            showReproduction(run)
            updateProgress()
            return true
        }
        if (restoreReady) {
            restoreReady = false
            HelpReport.read(app)?.let {
                showReady(it)
                return true
            }
        }
        val feedback = pendingFeedback
        pendingFeedback = null
        if (feedback == null && !restoreForm) return false
        restoreForm = false
        showForm(feedback)
        return true
    }

    fun restore(state: Bundle?) {
        val draft = HelpReport.readDraft(app)
        selection.addAll(draft.services)
        symptom = draft.symptom
        youtubeQuality = draft.youtubeQuality
        comment = draft.comment
        val reproductionId = state?.getString(STATE_REPRODUCTION)
        if (state != null && reproductionId != null && draft.services.isNotEmpty()) {
            collection = retainedReproduction?.takeIf { it.id == reproductionId } ?: Collection(
                draft, Mode.GUIDED, readConnection(state), null, reproductionId,
            ).apply {
                stage = Stage.REPRODUCING
                reproductionEnded = true
                sampleSkip = "unavailable"
            }
            return
        }
        restoreForm = state?.getBoolean(STATE_FORM) == true
        restoreReady = state?.getBoolean(STATE_READY) == true
        pendingFeedback = when {
            state?.getBoolean(STATE_COLLECTING) == true -> Feedback(R.string.help_collect_interrupted)
            else -> state?.getInt(STATE_FEEDBACK)?.takeIf { it != 0 }?.let { message ->
                Feedback(message, HelpReport.StartupFailure.entries.find { it.name == state.getString(STATE_START_FAILURE) })
            }
        }
    }

    fun saveState(state: Bundle) {
        saveDraft()
        val run = collection
        if (run?.stage == Stage.REPRODUCING) {
            state.putString(STATE_REPRODUCTION, run.id)
            state.putString(STATE_START_NETWORK, run.start.state.name)
            state.putString(STATE_START_TRANSPORT, run.start.transport)
        } else {
            state.putBoolean(STATE_COLLECTING, run != null && run.stage != Stage.SAVING)
            state.putBoolean(STATE_FORM, edit != null || restoreForm)
            state.putBoolean(STATE_READY, showingReady)
            val feedback = pendingFeedback ?: formFeedback?.takeIf { edit != null }
            state.putInt(STATE_FEEDBACK, feedback?.message ?: 0)
            state.putString(STATE_START_FAILURE, feedback?.startupFailure?.name)
        }
    }

    fun saveDraft() {
        comment = edit?.text?.toString() ?: comment
        HelpReport.saveDraft(app, draft())
    }

    fun destroy() {
        val run = collection
        if (run?.stage != Stage.SAVING) task?.cancel(true)
        if (run?.stage != Stage.REPRODUCING || activity.isFinishing) release(run)
        collection = null
        worker.shutdown()
        handler.removeCallbacksAndMessages(null)
        clearDialog()
    }

    fun vpnChanged() {
        formButtons?.invoke()
        updateProgress()
    }

    fun startRejected(consentDenied: Boolean = false) {
        if (collection?.stage != Stage.STARTING) return
        if (consentDenied) fail(R.string.help_collect_consent_denied, HelpReport.StartupFailure.PERMISSION_DENIED)
        else fail(R.string.help_collect_start_failed, HelpReport.StartupFailure.FAILED)
    }

    fun canStartVpn(helpId: String): Boolean {
        val run = collection?.takeIf { it.stage == Stage.STARTING && it.id == helpId } ?: return false
        val current = connection()
        if (current.state != NetworkFacts.HelpNetworkState.OFFLINE) return true
        startChecks(run, current)
        updateProgress()
        return false
    }

    private fun showForm(feedback: Feedback? = null) {
        if (activity.isFinishing || activity.isDestroyed) return
        formFeedback = feedback
        val body = column()
        feedback?.let {
            body.addView(statusLabel(it.message).apply { setPadding(0, 0, 0, dp(12)) })
        }
        val networkHint = statusLabel(R.string.help_network_offline)
        val youtubeHint = label(R.string.help_youtube_light_check)
        body.addView(networkHint)
        body.addView(label(R.string.help_choose_services))
        val symptomPicker = symptomPicker()
        val qualityPicker = youtubeQualityPicker()
        DiagnosticService.entries.sortedBy { if (it == DiagnosticService.TELEGRAM) 1 else it.ordinal * 2 }.forEach { service ->
            body.addView(CheckBox(activity).apply {
                setText(service.title)
                minHeight = dp(48)
                isChecked = service in selection
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selection.add(service) else selection.remove(service)
                    formButtons?.invoke()
                }
            })
            if (service == DiagnosticService.YOUTUBE) {
                body.addView(symptomPicker)
                body.addView(qualityPicker)
                body.addView(youtubeHint)
            }
        }
        val field = EditText(activity).apply {
            setHint(R.string.help_comment)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minimumHeight = dp(48)
            maxLines = 4
            filters = arrayOf(InputFilter.LengthFilter(HelpReport.COMMENT_LIMIT))
            setText(comment)
        }
        body.addView(field)
        body.addView(label(R.string.help_comment_privacy).apply {
            textSize = 13f
            setTextColor(activity.getColor(R.color.settings_secondary))
        })
        val guideHint = label(R.string.help_playback_explain).apply { setPadding(0, dp(12), 0, 0) }
        body.addView(guideHint)
        val quick = secondary(R.string.help_collect_quick) { submit(Mode.QUICK) }.also(body::addView)
        val local = secondary(R.string.help_collect_local) { submit(Mode.LOCAL, feedback?.startupFailure) }.also(body::addView)
        edit = field
        val builder = builder().setTitle(R.string.help_report_title).setView(scroll(body))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.help_collect, null)
        HelpReport.read(app)?.let { report ->
            builder.setNeutralButton(R.string.help_saved_report) { _, _ -> handler.post { showReady(report) } }
        }
        val form = builder.create()
        form.setOnDismissListener {
            if (edit === field) saveDraft()
            if (dialog === form) {
                dialog = null
                formButtons = null
            }
            if (edit === field) edit = null
        }
        dialog = form
        form.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        body.isFocusableInTouchMode = true
        body.requestFocus()
        form.show()
        val positive = form.getButton(AlertDialog.BUTTON_POSITIVE)
        var primaryMode = Mode.QUICK
        positive.setOnClickListener { submit(primaryMode) }
        formButtons = {
            val offline = connection().state == NetworkFacts.HelpNetworkState.OFFLINE
            val youtube = DiagnosticService.YOUTUBE in selection
            val guided = !offline && selection.any { it != DiagnosticService.OTHER }
            val enabled = selection.isNotEmpty() && (!youtube || symptom != null)
            symptomPicker.visibility = if (youtube) View.VISIBLE else View.GONE
            qualityPicker.visibility = if (selectedVideo()) View.VISIBLE else View.GONE
            youtubeHint.visibility = if (youtube && !offline) View.VISIBLE else View.GONE
            networkHint.visibility = if (offline) View.VISIBLE else View.GONE
            guideHint.visibility = if (guided) View.VISIBLE else View.GONE
            guideHint.setText(when {
                !youtube -> R.string.help_playback_explain
                symptom == YoutubeSymptom.FEED -> R.string.help_youtube_feed_guide
                !selectedVideo() -> R.string.help_youtube_reproduction_guide
                selection.count { it != DiagnosticService.OTHER } > 1 -> R.string.help_youtube_playback_multi_guide
                !YoutubeMeasurementNotification.canShow(app) ->
                    R.string.help_youtube_playback_guide_without_notifications
                else -> R.string.help_youtube_playback_guide
            })
            quick.visibility = guideHint.visibility
            quick.isEnabled = enabled
            local.visibility = if (!offline && feedback?.startupFailure != null) View.VISIBLE else View.GONE
            local.isEnabled = enabled
            positive.isEnabled = enabled
            primaryMode = when {
                offline -> Mode.LOCAL
                guided -> Mode.GUIDED
                else -> Mode.QUICK
            }
            positive.setText(when {
                offline -> R.string.help_collect_offline
                guided && FixVpnService.running -> R.string.help_start_reproduction
                guided -> R.string.help_start_reproduction_with_vpn
                FixVpnService.running -> R.string.help_collect
                else -> R.string.help_collect_with_vpn
            })
        }
        formButtons?.invoke()
    }

    private fun symptomPicker() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val choices = YoutubeSymptom.entries
        val spinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            id = View.generateViewId()
            minimumHeight = dp(48)
            val items = listOf(activity.getString(R.string.help_select_symptom)) + choices.map { activity.getString(it.title) }
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, items).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(symptom?.let { choices.indexOf(it) + 1 } ?: 0)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    symptom = choices.getOrNull(position - 1)
                    formButtons?.invoke()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        addView(label(R.string.diagnostic_choose_symptom).apply { labelFor = spinner.id })
        addView(spinner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun youtubeQualityPicker() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val choices = HelpReport.YoutubeQuality.entries
        val spinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            id = View.generateViewId()
            minimumHeight = dp(48)
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, choices.map { activity.getString(it.title) }).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(youtubeQuality.ordinal)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    youtubeQuality = choices[position]
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        addView(label(R.string.help_youtube_quality).apply { labelFor = spinner.id })
        addView(spinner)
    }

    private fun submit(mode: Mode, failure: HelpReport.StartupFailure? = null) {
        if (collection != null || selection.isEmpty() || (DiagnosticService.YOUTUBE in selection && symptom == null)) return
        saveDraft()
        clearDialog()
        begin(mode, failure)
    }

    private fun begin(mode: Mode, failure: HelpReport.StartupFailure?) {
        val connection = connection()
        val offline = connection.state == NetworkFacts.HelpNetworkState.OFFLINE
        val run = Collection(draft(), if (offline) Mode.LOCAL else mode, connection, failure)
        collection = run
        showProgress()
        if (run.mode == Mode.LOCAL) startChecks(run, connection)
        else if (!FixVpnService.running) startVpn(run.id)
        updateProgress()
    }

    private fun showProgress() {
        clearDialog()
        val body = column()
        stageLabel = statusLabel(R.string.help_collect_starting).also(body::addView)
        progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }.also { body.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20))) }
        timeLabel = TextView(activity).apply { textSize = 14f }.also(body::addView)
        body.addView(label(R.string.help_collect_keep_open).apply { setPadding(0, dp(14), 0, 0) })
        dialog = builder().setTitle(R.string.help_collect_title).setView(scroll(body))
            .setNegativeButton(R.string.cancel) { _, _ -> cancel() }
            .setCancelable(false).create().also { it.show() }
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun showReproduction(run: Collection) {
        clearDialog()
        val body = column()
        stageLabel = statusLabel(R.string.help_reproduction_instruction).also(body::addView)
        timeLabel = TextView(activity).apply { setPadding(0, dp(8), 0, dp(10)) }.also(body::addView)
        progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }.also { body.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20))) }
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val apps = run.focuses.map { it.service }.filter { it != DiagnosticService.OTHER }
        if (run.includesYoutube && apps.size > 1 && !run.sharedYoutubePlayback) {
            actions.addView(label(R.string.help_youtube_measurement_multi))
        }
        apps.forEach { service ->
            actions.addView(secondary(R.string.help_open_app) {
                openForMeasurement(run, service)
            }.apply { text = activity.getString(R.string.help_open_app, activity.getString(service.title)) })
        }
        appButtons = actions.also(body::addView)
        launchHint = label(R.string.help_reproduction_manual).also(body::addView)
        dialog = builder().setTitle(if (run.includesYoutube) R.string.help_youtube_measurement_title else R.string.help_reproduction_title)
            .setView(scroll(body))
            .setNegativeButton(R.string.cancel) { _, _ -> cancel() }
            .setPositiveButton(R.string.help_finish_playback) { _, _ ->
                val current = connection()
                run.finishReproduction(timedOut = SystemClock.elapsedRealtime() >= run.deadline,
                    networkLost = current.state == NetworkFacts.HelpNetworkState.OFFLINE)
                showProgress()
                startChecks(run, current)
                updateProgress()
            }.setCancelable(false).create().also { it.show() }
        renderReproduction(run)
    }

    private fun openForMeasurement(run: Collection, service: DiagnosticService) {
        val launched = launchApp(service)
        run.launches[service] = launched
        if (service == DiagnosticService.YOUTUBE && launched && run.youtubeTimer == null) {
            val message = if (run.sharedYoutubePlayback) R.string.help_youtube_playback_multi_instruction
                else R.string.help_youtube_measurement_running
            run.youtubeTimer = YoutubeMeasurementNotification.start(app, run.id, run.deadline, message)
        }
        renderReproduction(run)
    }

    private fun launchApp(service: DiagnosticService): Boolean {
        val packages = when (service) {
            DiagnosticService.YOUTUBE -> FixVpnService.YOUTUBE_APPS
            DiagnosticService.ROBLOX -> listOf(FixVpnService.ROBLOX)
            DiagnosticService.BRAWL -> listOf(FixVpnService.BRAWL_APP)
            DiagnosticService.CLASH -> listOf(FixVpnService.CLASH_APP)
            DiagnosticService.TELEGRAM -> MainActivity.TELEGRAM_PACKAGES
            DiagnosticService.OTHER -> emptyList()
        }
        for (name in packages) {
            val intent = activity.packageManager.getLaunchIntentForPackage(name) ?: continue
            try {
                activity.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // A package can disappear after the lookup.
            } catch (_: SecurityException) {
                // Work profile restrictions may require opening the client manually.
            }
        }
        return false
    }

    private fun updateProgress() {
        handler.removeCallbacks(tick)
        val run = collection ?: return
        val now = SystemClock.elapsedRealtime()
        val consent = run.stage == Stage.STARTING && awaitingConsent(run.id)
        when (run.stage) {
            Stage.STARTING -> {
                val current = connection()
                when {
                    current.state == NetworkFacts.HelpNetworkState.OFFLINE -> startChecks(run, current)
                    consent -> run.deadline = now + VPN_START_TIMEOUT
                    FixVpnService.running -> {
                        val guided = run.mode == Mode.GUIDED
                        // The measurement window begins when YouTube can actually be opened.
                        if (guided && run.includesYoutube && !activityResumed) return
                        run.makeSamples(guided = guided)
                        run.stage = if (guided) Stage.REPRODUCING else Stage.SAMPLING
                        run.deadline = now + if (guided) REPRODUCTION_TIME else SAMPLE_TIME
                        if (guided) {
                            release(retainedReproduction)
                            retainedReproduction = run
                            reproductionHandler.postDelayed(run.timeout, REPRODUCTION_TIME)
                            showReproduction(run)
                            if (run.includesYoutube) {
                                openForMeasurement(run, DiagnosticService.YOUTUBE)
                            }
                        }
                    }
                    FixVpnService.lastError != null -> {
                        startRejected()
                        return
                    }
                    now >= run.deadline -> {
                        fail(R.string.help_collect_start_failed, HelpReport.StartupFailure.TIMEOUT)
                        vpnStartTimedOut()
                        return
                    }
                }
            }
            Stage.SAMPLING -> {
                val current = connection()
                if (!FixVpnService.running || now >= run.deadline || current.state == NetworkFacts.HelpNetworkState.OFFLINE) {
                    run.vpnInterrupted = !FixVpnService.running
                    run.reproductionNetworkLost = current.state == NetworkFacts.HelpNetworkState.OFFLINE
                    startChecks(run, current)
                }
            }
            Stage.REPRODUCING -> {
                if (!run.reproductionEnded) {
                    run.vpnInterrupted = !FixVpnService.running
                    val offline = connection().state == NetworkFacts.HelpNetworkState.OFFLINE
                    if (run.vpnInterrupted || offline) run.finishReproduction(networkLost = offline)
                    else if (now >= run.deadline) run.finishReproduction(timedOut = true)
                }
                renderReproduction(run)
                if (run.reproductionEnded) return
            }
            Stage.CHECKING -> run.vpnInterrupted = run.vpnInterrupted ||
                (run.sampleSkip == null && !FixVpnService.running)
            Stage.SAVING -> return
        }
        if (run.stage != Stage.REPRODUCING) renderProgress(run, now, consent)
        handler.postDelayed(tick, 250L)
    }

    private fun startChecks(run: Collection, current: NetworkFacts.HelpConnection) {
        run.clearYoutubeTimer()
        val startedSampling = run.samples.isNotEmpty()
        val offline = current.state == NetworkFacts.HelpNetworkState.OFFLINE
        val localOnly = run.mode == Mode.LOCAL || (!startedSampling && offline)
        if (!startedSampling) {
            run.sampleSkip = run.sampleSkip ?: when {
                offline -> HelpReport.Checks.OFFLINE.code
                run.startupFailure != null -> HelpReport.Checks.VPN_START.code
                else -> HelpReport.Checks.LOCAL.code
            }
            run.makeSamples()
        } else {
            run.samples.forEach { it.finish() }
        }
        if (retainedReproduction === run) retainedReproduction = null
        val otherSamples = run.samples.filter { it.focus.service != DiagnosticService.YOUTUBE }
        val otherChecks = when {
            offline -> HelpReport.Checks.OFFLINE
            localOnly && run.startupFailure != null -> HelpReport.Checks.VPN_START
            localOnly -> HelpReport.Checks.LOCAL
            otherSamples.none { it.focus.hosts.isNotEmpty() } -> HelpReport.Checks.NOT_APPLICABLE
            current.network == null -> HelpReport.Checks.NO_NETWORK
            else -> HelpReport.Checks.ATTEMPTED
        }
        run.stage = Stage.CHECKING
        val checkYoutube = run.includesYoutube && !localOnly && !offline
        val checkOther = otherChecks == HelpReport.Checks.ATTEMPTED
        val checkFeed = checkYoutube && run.mode == Mode.GUIDED && run.draft.symptom == YoutubeSymptom.FEED
        run.checkingNetwork = checkYoutube || checkOther
        run.checkTime = 5_000L + (if (checkYoutube) YoutubeTransportCheck.BUDGET_MS else 0L) +
            (if (checkOther) Diagnostics.PROBE_BUDGET_MS else 0L) + (if (checkFeed) YoutubeFeedProbe.BUDGET_MS else 0L)
        run.deadline = SystemClock.elapsedRealtime() + run.checkTime
        val titles = run.focuses.associate { it.service to activity.getString(it.service.title) }
        val youtubeSymptom = run.focuses.firstNotNullOfOrNull { it.symptom }?.let { activity.getString(it.title) }
        task = worker.submit {
            try {
                val allowFeedProbe = checkFeed && foreground
                run.samples.forEach {
                    it.collectPlayback()
                    it.collectFeed(allowProbe = allowFeedProbe)
                }
                val youtube = if (run.includesYoutube) YoutubeTransportCheck.collect(
                    connectivity, localOnly || offline, { foreground }, blockedNetworks::get,
                ) else null
                if (Thread.currentThread().isInterrupted) return@submit
                val network = current.network
                val checks = if (otherChecks == HelpReport.Checks.ATTEMPTED && network != null && youtube != null) {
                    mixedReportChecks(network)
                } else otherChecks
                if (checks == HelpReport.Checks.ATTEMPTED && network != null) Diagnostics.collectHelpProbeResults(network, otherSamples)
                if (Thread.currentThread().isInterrupted) return@submit
                val end = connection()
                val playback = run.samples.find { it.focus.symptom?.video == true }?.let {
                    when {
                        run.mode != Mode.GUIDED || run.sampleSkip == "skipped_offline" -> HelpReport.Playback.SKIPPED
                        else -> HelpReport.playbackResult(it.playbackLines)
                    }
                }
                val feedSkip = when {
                    offline -> HelpReport.Feed.Skip.OFFLINE
                    localOnly -> HelpReport.Feed.Skip.LOCAL
                    run.sampleSkip != null -> HelpReport.Feed.Skip.WINDOW_UNAVAILABLE
                    !checkFeed -> HelpReport.Feed.Skip.QUICK
                    !allowFeedProbe -> HelpReport.Feed.Skip.BACKGROUND
                    else -> null
                }
                val sampleSections = run.samples.associateWith { sample ->
                    val isYoutube = sample.focus.service == DiagnosticService.YOUTUBE
                    val serviceChecks = if (isYoutube && checks != HelpReport.Checks.OFFLINE && !localOnly) HelpReport.Checks.NOT_APPLICABLE else checks
                    val extra = HelpReport.Section(end, serviceChecks, run.sampleSkip, playback.takeIf { isYoutube })
                    extra to Diagnostics.buildServiceReport(app, sample, extra)
                }
                handler.post {
                    if (collection !== run) return@post
                    val interrupted = run.vpnInterrupted || run.samples.any {
                        it.sampledLines?.contains("diagnostic.tunnel_sample=session_changed") == true
                    }
                    val services = sampleSections.map { (sample, section) ->
                        val service = sample.focus.service
                        HelpServiceSummary(
                            service = service,
                            title = titles.getValue(service),
                            checks = section.first.checks,
                            guided = run.mode == Mode.GUIDED,
                            launch = run.launches[service],
                            sampleSkip = run.sampleSkip,
                            window = sample.sampledLines.orEmpty(),
                            probes = sample.outsideProbes.orEmpty(),
                            technical = section.second,
                            youtube = if (service == DiagnosticService.YOUTUBE) HelpServiceSummary.Youtube(
                                symptom = youtubeSymptom,
                                transport = youtube,
                                quality = run.draft.youtubeQuality.forSymptom(sample.focus.symptom),
                                playback = playback,
                                feed = if (sample.focus.symptom == YoutubeSymptom.FEED) HelpReport.Feed(
                                    sample.feedState, sample.feedSample, sample.feedProbe, sample.feedUnavailableReason, feedSkip,
                                ) else null,
                            ) else null,
                        )
                    }
                    val sections = sampleSections.map { (sample, section) -> sample.focus.service.key to section.second }
                    val summary = HelpReport.Summary(services, run.start, current, end,
                        run.reproductionTimedOut, interrupted, run.reproductionNetworkLost)
                    persist(run, HelpReport.format(sections, run.draft.comment, run.startupFailure, summary))
                }
            } catch (_: RuntimeException) {
                handler.post { if (collection === run) fail(R.string.help_collect_failed) }
            }
        }
    }

    private fun mixedReportChecks(network: Network): HelpReport.Checks {
        val caps = connectivity.getNetworkCapabilities(network) ?: return HelpReport.Checks.NO_NETWORK
        return when {
            !foreground || blockedNetworks[network] != false || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) -> HelpReport.Checks.RESTRICTED
            YoutubeTransportCheck.hasHttpProxy(connectivity, network) -> HelpReport.Checks.PROXY
            YoutubeTransportCheck.dataSaver(connectivity) != YoutubeTransportCheck.DataSaver.OFF ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> HelpReport.Checks.LIMITED
            else -> HelpReport.Checks.ATTEMPTED
        }
    }

    private fun persist(run: Collection, report: String) {
        run.stage = Stage.SAVING
        handler.removeCallbacks(tick)
        renderProgress(run, SystemClock.elapsedRealtime(), false)
        dialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
        task = worker.submit {
            val saved = try {
                HelpReport.save(app, report)
                true
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
            handler.post {
                if (collection !== run) return@post
                if (saved) {
                    release(run)
                    collection = null
                    selection.clear()
                    symptom = null
                    youtubeQuality = HelpReport.YoutubeQuality.UNKNOWN
                    comment = ""
                    formFeedback = null
                    saveDraft()
                    clearDialog()
                    showReady(report)
                } else fail(R.string.report_save_failed)
            }
        }
    }

    private fun renderReproduction(run: Collection) {
        if (run.includesYoutube && run.reproductionEnded) {
            val title = if (run.reproductionTimedOut) R.string.help_youtube_measurement_finished
                else R.string.help_youtube_measurement_interrupted
            dialog?.setTitle(title)
        }
        setStageText(when {
            run.sampleSkip != null -> R.string.help_playback_lost
            run.reproductionTimedOut -> R.string.help_playback_expired
            run.reproductionEnded -> R.string.help_playback_stopped
            run.sharedYoutubePlayback -> R.string.help_youtube_playback_multi_instruction
            run.youtubeSymptom?.video == true -> R.string.help_playback_instruction
            run.youtubeSymptom == YoutubeSymptom.FEED -> R.string.help_youtube_feed_instruction
            run.includesYoutube -> R.string.help_youtube_measurement_instruction
            else -> R.string.help_reproduction_instruction
        })
        val left = (run.deadline - SystemClock.elapsedRealtime()).coerceIn(0L, REPRODUCTION_TIME)
        timeLabel?.text = if (run.reproductionEnded) "" else activity.getString(R.string.help_measurement_remaining, (left + 999) / 1000)
        progress?.progress = ((REPRODUCTION_TIME - left) * 100 / REPRODUCTION_TIME).toInt()
        progress?.visibility = if (run.reproductionEnded) View.GONE else View.VISIBLE
        appButtons?.visibility = if (run.reproductionEnded) View.GONE else View.VISIBLE
        launchHint?.visibility = if (!run.reproductionEnded && false in run.launches.values) View.VISIBLE else View.GONE
    }

    private fun renderProgress(run: Collection, now: Long, consent: Boolean) {
        val (text, duration) = when (run.stage) {
            Stage.STARTING -> (if (consent) R.string.help_collect_consent else R.string.help_collect_starting) to VPN_START_TIMEOUT
            Stage.SAMPLING -> R.string.help_collect_sampling to SAMPLE_TIME
            Stage.CHECKING -> (if (run.checkingNetwork) R.string.help_collect_checking else R.string.help_collect_local_details) to run.checkTime
            Stage.SAVING -> R.string.help_collect_saving to 0L
            Stage.REPRODUCING -> return
        }
        setStageText(text)
        val remaining = (run.deadline - now).coerceIn(0L, duration)
        val indeterminate = consent || duration == 0L
        progress?.isIndeterminate = indeterminate
        timeLabel?.text = if (indeterminate) "" else activity.getString(R.string.help_collect_remaining, (remaining + 999) / 1000)
        if (!indeterminate) progress?.progress = ((duration - remaining) * 100 / duration).toInt()
    }

    private fun setStageText(text: Int) {
        val title = activity.getText(text)
        if (stageLabel?.text != title) stageLabel?.text = title
    }

    private fun fail(error: Int, startupFailure: HelpReport.StartupFailure? = null) {
        pendingFeedback = Feedback(error, startupFailure)
        cancel()
        if (activity.hasWindowFocus()) resume()
    }

    private fun cancel() {
        release(collection)
        collection = null
        task?.cancel(true)
        task = null
        clearDialog()
    }

    private fun clearDialog() {
        handler.removeCallbacks(tick)
        dialog?.dismiss()
        dialog = null
        stageLabel = null
        timeLabel = null
        progress = null
        formButtons = null
        appButtons = null
        launchHint = null
        showingReady = false
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private var showingReady = false

    private fun showReady(report: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val body = column()
        val summary = HelpReport.preview(report)
        if (summary.isNotEmpty()) body.addView(TextView(activity).apply {
            text = summary
            textSize = 15f
            setTextColor(activity.getColor(R.color.text_primary))
            setPadding(0, 0, 0, dp(12))
        })
        body.addView(label(R.string.help_report_ready_message))
        body.addView(secondary(R.string.help_report_open_chat) {
            dialog?.dismiss()
            openAdmin()
        })
        val ready = builder().setTitle(R.string.help_report_ready).setView(scroll(body))
            .setNegativeButton(R.string.report_save) { _, _ -> save(report) }
            .setNeutralButton(R.string.help_report_later, null)
            .setPositiveButton(R.string.help_report_send) { _, _ -> share(report) }.create()
        ready.setOnDismissListener {
            if (dialog === ready) {
                dialog = null
                showingReady = false
            }
        }
        dialog = ready
        showingReady = true
        ready.show()
    }

    private fun connection() = NetworkFacts.helpConnection(app)

    private fun readConnection(state: Bundle) = NetworkFacts.HelpConnection(
        NetworkFacts.HelpNetworkState.entries.find { it.name == state.getString(STATE_START_NETWORK) }
            ?: NetworkFacts.HelpNetworkState.UNKNOWN,
        state.getString(STATE_START_TRANSPORT, "unknown"),
    )

    private fun draft() = HelpReport.Draft(selection.toSet(), symptom, comment, youtubeQuality)

    private fun selectedVideo() = DiagnosticService.YOUTUBE in selection && symptom?.video == true

    private fun builder() = AlertDialog.Builder(activity, R.style.SettingsConfirmation)

    private fun secondary(text: Int, click: () -> Unit) = Button(ContextThemeWrapper(activity, R.style.SettingsButton_Secondary)).apply {
        setText(text)
        minHeight = dp(48)
        setOnClickListener { click() }
    }

    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(10), dp(24), dp(16))
    }

    private fun scroll(body: View) = ScrollView(activity).apply { addView(body) }

    private fun label(id: Int) = TextView(activity).apply {
        setText(id)
        textSize = 15f
        setTextColor(activity.getColor(R.color.text_primary))
    }

    private fun statusLabel(id: Int) = label(id).apply {
        setTextColor(activity.getColor(R.color.settings_blue))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val VPN_START_TIMEOUT = 20_000L
        const val SAMPLE_TIME = 6_000L
        const val REPRODUCTION_TIME = 60_000L
        const val STATE_COLLECTING = "help_report_collecting"
        const val STATE_FORM = "help_report_form"
        const val STATE_READY = "help_report_ready"
        const val STATE_FEEDBACK = "help_report_feedback"
        const val STATE_START_FAILURE = "help_report_start_failure"
        const val STATE_REPRODUCTION = "help_report_reproduction"
        const val STATE_START_NETWORK = "help_report_start_network"
        const val STATE_START_TRANSPORT = "help_report_start_transport"
        val reproductionHandler = Handler(Looper.getMainLooper())
        var retainedReproduction: Collection? = null

        fun release(run: Collection?) {
            run?.discard()
            if (retainedReproduction === run) retainedReproduction = null
        }
    }
}
