package dev.codesurgen.ruta

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max

private const val LIVE_MS = 15_000L
private const val FRESH_MS = 90_000L
private const val MAPS = "com.google.android.apps.maps"
/** Preference: connect to the active scooter when Ruta opens and when Bluetooth turns on (default on). */
private const val AUTO_CONNECT = "auto_connect"
/** Preference: MAC of the scooter whose readings are in the history store (last-known values on launch). */
private const val DATA_MAC = "data_mac"
/** More › Experimental › TVS iQube support (MULTIBRAND-PLAN P1, off by default). */
private const val EXPERIMENTAL_IQUBE = "exp_iqube"
/** More › Experimental › Scooter clock (spec S5: the iQube heartbeat, sent only when needed). */
private const val IQUBE_CLOCK = "iqube_clock"
/**
 * Preference: More › Diagnostics › Developer › Allow test intents (off by default). MainActivity is
 * exported (the launcher needs it), so any app can start it with extras: while this is off the QA
 * extras ([TEST_EXTRAS]) are dropped unread. Set only by that switch; no intent extra can set it.
 */
private const val TEST_INTENTS = "dev_test_intents"
/** Share-sheet text cap (Binder transactions are limited to ~1 MB). */
private const val SHARE_LIMIT = 200_000
/**
 * QA / ADB (F-DEMO): `--es demo parked|riding|navigating|charging|call|music|off` starts that demo
 * scenario (or ends demo mode); `--ez demo_seed true` (re)seeds the demo history. Like every QA
 * extra, only while More › Diagnostics › Developer › Allow test intents is on ([TEST_INTENTS]).
 */
const val EXTRA_DEMO = "demo"
const val EXTRA_DEMO_SEED = "demo_seed"
/**
 * QA / ADB (simulator): `--es sim iqube|iqube_quiet|iqube_storm|off` runs Ruta's real iQube link
 * against an in-process simulated scooter (SimIqube over SimTransport: no Bluetooth at all) and turns
 * Experimental on for that session. While it runs: `--es sim_call <name>|off` (a ringing call),
 * `--es sim_music "<title> - <artist>"|off` and `--es sim_message "<App>: <Sender>"` stand in for the
 * phone, so one emulator can drive every display channel. Never used without these extras, and the
 * extras are dropped unless More › Diagnostics › Developer › Allow test intents is on ([TEST_INTENTS]).
 */
const val EXTRA_SIM = "sim"
const val EXTRA_SIM_CALL = "sim_call"
const val EXTRA_SIM_MUSIC = "sim_music"
const val EXTRA_SIM_MESSAGE = "sim_message"
/** Every QA extra: honoured only while [TEST_INTENTS] is on (see [MainActivity.gateTestExtras]). */
private val TEST_EXTRAS = listOf(EXTRA_DEMO, EXTRA_DEMO_SEED, EXTRA_SIM, EXTRA_SIM_CALL, EXTRA_SIM_MUSIC, EXTRA_SIM_MESSAGE)

// Request codes. 41 is also what ScooterConnection.connect() uses when it has to ask itself.
private const val REQUEST_BLUETOOTH = 41
private const val REQUEST_RIDE = 42
private const val REQUEST_LOCATION = 43
private const val REQUEST_PHONE = 44
private const val REQUEST_ANSWER = 45
private const val REQUEST_NOTIFICATIONS = 46
private const val REQUEST_EXPORT = 71

private val LOCATION = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
private val PHONE_INFO = arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS)
private val ANSWER = arrayOf(Manifest.permission.ANSWER_PHONE_CALLS)

/**
 * Ruta shell and [Host]: edge-to-edge root with the five tab screens (fade-through), the M3
 * navigation bar, a snackbar host, bottom sheets and the full-screen onboarding / add-scooter flow.
 * Owns the [ScooterConnection] and feeds everything that depends on it: [RideInputs] (ride
 * tracking), [RideService] (keeps link and GPS alive), the history store and the diagnostics log
 * ([DiagLog]: logcat tag Ruta + log file). Framework Activity only; coroutines run on
 * [Ui.dispatcher].
 *
 * Navigation rules (W3): every tab lives in its own [TouchGate] slot; a switch closes the outgoing
 * slot to touches at once and puts the incoming one on top ([Motion.fadeThrough]); selecting the
 * current tab is a no-op; only the navigation bar and explicit affordances change tab; a jump made
 * by the app ([selectTab], [openRide], change PIN) remembers where it came from so back returns
 * there; the tab and that origin survive recreation (saved state). [checkNavigation] verifies the
 * invariants after every switch and logs any violation.
 *
 * Demo mode (F-DEMO, [Demo]): Host is fed from [Demo.live] instead of the link (same members, same
 * screens), [store] is the separate demo history (seeded on start, deleted on exit), scooter actions
 * and Bluetooth stay untouched (a snackbar offers "Exit demo"), nothing is written to the rider's
 * history and RideService is never started. Starts from Welcome ("Explore demo"), More ›
 * Diagnostics, or the `demo` intent extra; refused while the scooter is linked. Ending it restores the
 * real state and reconnects as on launch (or shows Welcome again when no scooter was added).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainActivity : Activity(), Host {
    private val ui = Ui.scope()
    /** One storage thread keeps writes ordered. */
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var telemetry: TelemetryStore
    /** Hero Vida's link (MULTIBRAND-PLAN §3.7). Always built: its ScooterConnection also holds the feature settings. */
    private lateinit var adapter: HeroVidaAdapter
    /** Hero-only members not behind [VehicleAdapter] yet (feeds, tests, probes, unit reset). */
    private val connection: ScooterConnection get() = adapter.connection
    /** TVS iQube's link (Experimental), built on first use by [adapterFor]. */
    private var iqube: IqubeAdapter? = null
    /** The link in use: [adapterFor] the active scooter's brand, swapped when a connection starts. */
    private lateinit var current: VehicleAdapter
    /** Owner token for PhoneBridge while the iQube link is up (ScooterConnection holds its own for Hero). */
    private val iqubeOwner = Any()
    /** Last iQube handlebar action performed and when (elapsedRealtime), for More › Handlebar. */
    private var iqubeHandlebar: Pair<String, Long>? = null
    private val iqubeMessages: (MessageNotice) -> Unit = { notice -> onIqubeMessage(notice) }
    private lateinit var prefs: SharedPreferences
    private val analytics = BatteryAnalytics()

    // Scooter data and link state
    private var vehicleState: VehicleState? = null
    private var tcu: TcuInfo? = null
    private var dataMac: String? = null
    private var lastReadingAt = 0L
    private var connectedAt = 0L
    /** Last connection failure in plain words (chip tooltip), null when fine. */
    private var lastError: String? = null
    private var storageErrorShown = false
    private var visible = false
    private var renderPosted = false
    private val renderTask = Runnable { renderPosted = false; render() }
    // The ride notification's Disconnect is a rider's disconnect: Bluetooth turning on again must not reconnect.
    private val stopHandle: () -> Unit = { userDisconnected = true; if (::current.isInitialized) current.disconnect() }
    private val ensureConnectHandle: () -> Unit = { connectForNightAlert() }
    private var closingForHandoff = false
    /** The link dropped by itself and is being retried: the reconnect is quiet (no "Scooter connected"). */
    private var linkWasLost = false
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshScooters()
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON && !userDisconnected) {
                autoConnect("Bluetooth turned on")
            }
            scheduleRender()
        }
    }
    private var appliedConfig: Configuration? = null

    // Rides and range efficiency (reloaded when the tracker saves something)
    private var lastRideCache: Ride? = null
    private var loadedRevision = -1
    private var rideJob: Job? = null
    private var efficiency = RangeEfficiency.DEFAULT

    // Automatic connection to the active scooter (launch, Bluetooth on)
    private var autoConnectPending = false
    /** The current attempt was started automatically: a failure gets a calm message. */
    private var autoAttempt = false
    /** The rider disconnected by hand: Bluetooth turning on again does not reconnect. */
    private var userDisconnected = false
    /** Connect was asked for before Bluetooth access was granted: continue once it is. */
    private var pendingConnect: String? = null

    // Saved scooters (SecureStore), cached on the main thread and refreshed by its listener.
    private var saved: List<SavedScooter> = emptyList()
    private var active: SavedScooter? = null
    private var bonded: List<ScooterDevice> = emptyList()
    private val scootersListener: () -> Unit = { reloadSaved(); scheduleRender() }
    private val pairingListener: (String, PairingEvent) -> Unit = { _, event -> onPairingEvent(event) }

    private val navListener: () -> Unit = { feedCluster(); scheduleRender() }
    private val phoneListener: () -> Unit = { feedCluster(); scheduleRender() }
    private val rideListener: () -> Unit = {
        if (RideLive.state.revision != loadedRevision) loadRideData()
        scheduleRender()
    }
    private val logListeners = LinkedHashMap<(String) -> Unit, () -> Unit>()

    // Shell
    private var tab = Destination.HOME
    private lateinit var root: FrameLayout
    private lateinit var shell: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var nav: NavigationBar
    private lateinit var snackbars: SnackbarHost
    private val screens = arrayOfNulls<Screen>(Destination.entries.size)
    /** Each tab's frame in [content]; a closed gate takes no touches (outgoing during a fade-through). */
    private val slots = arrayOfNulls<TouchGate>(Destination.entries.size)
    private var home: HomeScreen? = null
    /** The last tab change the app made by itself; back on [Jump.to] returns to [Jump.from]. */
    private var jump: Jump? = null
    private val navCheck = Runnable { checkNavigation() }
    private val navProblems = HashSet<String>()
    private val failedScreens = mutableSetOf<String>()
    private var backCallback: OnBackInvokedCallback? = null
    private var backRegistered = false
    private val sheets = mutableListOf<BottomSheet>()
    private var systemBottom = 0
    private var imeBottom = 0

    // Onboarding / add-scooter overlay (over the navigation bar)
    private var onboarding: Screen? = null
    private var onboardingGate: TouchGate? = null
    private var onboardingAddOnly = false

    // Demo mode (F-DEMO)
    /** Handle on the demo history file while demo mode is on (never the rider's file). */
    private var demoStore: TelemetryStore? = null
    private var demoSheet: BottomSheet? = null
    /** The demo store's newest ride once loaded ([demoRidesLoaded]); before that the in-memory one. */
    private var demoLastRide: Ride? = null
    private var demoRidesLoaded = false
    /** The demo history file holds the seeded month (seeding runs on the storage thread). */
    private var demoSeeded = false
    /** Start of the demo's live charging session as last written to the demo history (0 = none). */
    private var demoChargeStart = 0L
    private var demoChargeSavedAt = 0L
    /** An export started in demo mode writes the demo history (and only while it is still on). */
    private var exportDemo = false
    private val demoListener: () -> Unit = { scheduleRender() }

    // QA simulator ([Sim], `--es sim …`)
    /** Stand-ins for the phone while the simulator runs (`--es sim_call`, `--es sim_music`). */
    private var simCall: CallState? = null
    private var simMusic: MusicCue? = null
    /** The active scooter before the simulated one was added (active again when the simulator ends). */
    private var simPrevious: String? = null
    /** [releaseForSwitch] is ending a link that another replaces at once. */
    private var switchingLink = false
    private var simSheet: BottomSheet? = null
    private val simListener: () -> Unit = { scheduleRender() }

    /** Main-thread timers for the links (elapsedRealtime). Cancelled with [handler] when the activity goes. */
    private val mainTimers: IqubeTimers = object : IqubeTimers {
        override fun now(): Long = SystemClock.elapsedRealtime()
        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
            val runnable = Runnable(task)
            handler.postDelayed(runnable, delayMs)
            return { handler.removeCallbacks(runnable) }
        }
    }
    /** Alerts while Ruta is in front: a snackbar (also how they arrive with notifications off). */
    private val alertSink: (String) -> Unit = { text ->
        if (visible && !Demo.active) {
            if (Alerts.isRingingNotCharging) showSnackbar(text, "Stop") { Alerts.stopNotChargingRing(this) }
            else showSnackbar(text)
        }
    }

    /**
     * A tab change the app made (not the navigation bar): [closesSubPage] = it opened a sub-page
     * (ride detail) so closing that sub-page with back also returns to [from]; the screen drops that
     * ([subPageClosed]) when it leaves the sub-page by itself.
     */
    private data class Jump(val from: Destination, val to: Destination, val closesSubPage: Boolean)

    // ================================================================ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Process-wide roles: re-read on recreation. Palette (wallpaper) changes arrive in onConfigurationChanged (assetsPaths) and rebuild the shell in place.
        if (Theme.initialized) Theme.reload(this) else Theme.init(this)
        DiagLog.init(this)
        Icons.onMissing = { DiagLog.append(it) }
        NavBridge.log = DiagLog::append
        RideLive.log = DiagLog::append
        PhoneBridge.log = DiagLog::append
        prefs = getSharedPreferences("companion", MODE_PRIVATE)
        telemetry = TelemetryStore.shared(this)
        savedInstanceState?.let { state ->
            tab = Destination.entries.getOrElse(state.getInt("tab", 0)) { Destination.HOME }
            val from = Destination.entries.getOrNull(state.getInt("jump_from", -1))
            if (from != null && from != tab) jump = Jump(from, tab, state.getBoolean("jump_sub", false))
        }
        runCatching { Scooters.migrateFrom20(this) }.onFailure { appendLog("Saved scooter import failed: ${it.javaClass.simpleName}") }
        reloadSaved()
        Scooters.addListener(scootersListener)
        PairingEvents.addListener(pairingListener)
        // Also after a recreation that dropped a live link (e.g. a configuration change Android still restarts for).
        autoConnectPending = (savedInstanceState == null || savedInstanceState.getBoolean("linked", false)) && prefs.getBoolean(AUTO_CONNECT, true)
        prepareWindow()
        adapter = HeroVidaAdapter(this, object : HeroVidaEvents {
            override fun status(text: String) = onConnectionStatus(text)
            override fun log(line: String) = appendLog(line)
            // Hero vehicle state and TCU info are taken raw below; the screens still read those types.
            override fun telemetry(event: TelemetryEvent) { if (event is TelemetryEvent.Battery) onReading(event.reading) }
            override fun heroVehicle(state: VehicleState) = onVehicleState(state)
            override fun heroInfo(info: TcuInfo) { tcu = info; scheduleRender() }
            override fun connected() = onConnected()
            override fun ended(linkLost: Boolean) = onEnded(linkLost)
        })
        connection.navigationEnabled = prefs.getBoolean("nav_forward", true)
        current = adapter
        NavBridge.addListener(navListener)
        PhoneBridge.addListener(phoneListener)
        PhoneBridge.addMessageListener(iqubeMessages)
        RideLive.addListener(rideListener)
        Demo.controller = { scenario -> setDemo(scenario) }
        Demo.onChip = { showDemoSheet() }
        Demo.addListener(demoListener)
        Sim.onChip = { showSimSheet() }
        Sim.addListener(simListener)
        appliedConfig = Configuration(resources.configuration)
        setContentView(buildShell())
        showTab(tab)
        // Demo mode: kept across a recreation; a fresh launch starts real unless the intent asks for it.
        if (savedInstanceState == null) gateTestExtras(intent)
        if (savedInstanceState != null) restoreDemo(savedInstanceState)
        else {
            if (Demo.active) stopDemoState() // Left over from an activity that ended without finishing it.
            handleDemoIntent(intent)
        }
        // QA simulator: only with the `sim` extra; a fresh launch without it ends a left-over one.
        if (savedInstanceState == null) handleSimIntent(intent, fresh = true)
        else if (!Sim.active) {
            // Restored after the process died while the simulator ran: it is gone, so is its scooter.
            simPrevious = savedInstanceState.getString("sim_previous")
            forgetSimScooter()
        }
        // A demo file left behind (Ruta was killed during a demo) is never shown as history: it goes.
        if (!Demo.active) ui.launch(io) { runCatching { TelemetryStore.deleteDemo(this@MainActivity) } }
        if (saved.isEmpty() && !Demo.active) showOnboarding(addOnly = false)
        if (!Demo.active) ui.launch(io) { runCatching { telemetry.prune(System.currentTimeMillis()) } }
        loadRideData()
        loadLastKnown()
        RideRuntime.ensureConnect = ensureConnectHandle
        ui.launch { while (isActive) { tick(); delay(1_000) } }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        // Bluetooth toggled from quick settings does not resume the activity.
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(bluetoothReceiver, filter)
        // Now playing, calls and counts while Ruta is in front (the scooter link holds it while connected).
        PhoneBridge.start(this, this)
        Alerts.inApp = alertSink
        foreground()?.let { (name, screen) -> screenCall(name, "show", Unit) { screen.onShow() } }
        render()
    }

    override fun onResume() {
        super.onResume()
        PhoneBridge.refreshAccess()
        if (listenerAccessAsked) {
            listenerAccessAsked = false
            if (!notificationAccess()) showSnackbar("Toggle greyed out? App info › ⋮ › Allow restricted settings", "App info") { openAppSettings() }
        }
        // Location may have been allowed in App info, or the service started while it was missing: the
        // location foreground type can only be added while Ruta is visible.
        if (hasLocation()) RideService.refresh(this)
        if (intent?.action == Alerts.ACTION_OPEN_FROM_NOT_CHARGING) {
            Alerts.stopNotChargingRing(this)
            intent?.action = Intent.ACTION_MAIN
        }
        refreshScooters()
        RideRuntime.releaseBackgroundLink?.invoke()
        if (!Demo.active && !Sim.active && saved.isNotEmpty() && Alerts.enabled(this, AlertKind.NOT_CHARGING)) {
            RideRuntime.stopConnection = stopHandle
            RideService.ensureNotCharging(this)
            Alerts.scheduleNotChargingWake(this)
        }
        if (autoConnectPending) { autoConnectPending = false; autoConnect("Ruta opened") }
        render()
    }

    override fun onStop() {
        visible = false
        if (Alerts.inApp === alertSink) Alerts.inApp = null
        runCatching { unregisterReceiver(bluetoothReceiver) }
        foreground()?.let { (name, screen) -> screenCall(name, "hide", Unit) { screen.onHide() } }
        PhoneBridge.stop(this)
        super.onStop()
    }

    /**
     * Rotation, size, dark mode and similar changes arrive here (manifest configChanges) so the
     * scooter link survives them. Text size, display size, language and a new wallpaper palette
     * need fresh views; everything else re-measures on its own.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val old = appliedConfig
        appliedConfig = Configuration(newConfig)
        val palette = Theme.reload(this)
        if (old == null || !::root.isInitialized) return
        val sameText = old.fontScale == newConfig.fontScale && old.densityDpi == newConfig.densityDpi && old.locales == newConfig.locales
        if (sameText && !palette) return
        if (palette) window.setBackgroundDrawable(ColorDrawable(Theme.background))
        rebuildShell()
    }

    private fun rebuildShell() {
        hideKeyboard()
        val reopen = onboarding != null
        val addOnly = onboardingAddOnly
        dismissSheets()
        disposeScreens()
        removeOnboarding()
        setContentView(buildShell())
        root.requestApplyInsets()
        refreshScooters()
        showTab(tab)
        if (reopen) showOnboarding(addOnly)
    }

    private fun disposeScreens() {
        if (visible && onboarding == null) screens[tab.ordinal]?.let { screenCall(tab.label, "hide", Unit) { it.onHide() } }
        screens.forEachIndexed { index, screen -> screen?.let { screenCall(Destination.entries[index].label, "dispose", Unit) { it.dispose() } } }
        screens.fill(null)
        slots.fill(null)
        home = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab.ordinal)
        jump?.takeIf { it.to == tab }?.let { outState.putInt("jump_from", it.from.ordinal); outState.putBoolean("jump_sub", it.closesSubPage) }
        if (::current.isInitialized) outState.putBoolean("linked", current.phase != LinkPhase.IDLE || current.reconnecting)
        if (Sim.active) simPrevious?.let { outState.putString("sim_previous", it) }
        val demo = Demo.scenario
        val history = Demo.history
        if (demo != null && history != null) {
            outState.putString("demo", demo.key)
            outState.putLong("demo_seed_at", history.seedAt)
            outState.putLong("demo_elapsed", System.currentTimeMillis() - Demo.startedAt)
        }
    }

    /** singleTop: QA's `am start … --es demo riding` reaches the running activity here. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Alerts.ACTION_OPEN_FROM_NOT_CHARGING) {
            Alerts.stopNotChargingRing(this)
            intent.action = Intent.ACTION_MAIN
        }
        gateTestExtras(intent)
        handleDemoIntent(intent)
        handleSimIntent(intent, fresh = false)
    }

    override fun onDestroy() {
        NavBridge.removeListener(navListener)
        PhoneBridge.removeListener(phoneListener)
        PhoneBridge.removeMessageListener(iqubeMessages)
        RideLive.removeListener(rideListener)
        Demo.removeListener(demoListener)
        Sim.removeListener(simListener)
        if (Sim.onChip != null) Sim.onChip = null
        if (isFinishing && Sim.active) endSim("Ruta closed", reconnect = false)
        if (Alerts.inApp === alertSink) Alerts.inApp = null
        if (Demo.onChip != null) Demo.onChip = null
        Demo.controller = null
        demoSheet = null
        val demoHandle = demoStore
        demoStore = null
        if (isFinishing && Demo.active) {
            // Ruta is closing: demo mode ends with it (the next launch is the real app) and its file goes.
            Demo.end()
            val app = applicationContext
            Thread { runCatching { demoHandle?.retire() }; runCatching { TelemetryStore.deleteDemo(app) } }.start()
        } else runCatching { demoHandle?.close() }
        Scooters.removeListener(scootersListener)
        PairingEvents.removeListener(pairingListener)
        logListeners.values.forEach(DiagLog::removeListener)
        logListeners.clear()
        dismissSheets()
        disposeScreens()
        removeOnboarding()
        if (RideRuntime.ensureConnect === ensureConnectHandle) RideRuntime.ensureConnect = null
        val keepNightMonitor = !Demo.active && !Sim.active && active != null &&
            Alerts.enabled(this, AlertKind.NOT_CHARGING) && RideService.running
        if (keepNightMonitor) closingForHandoff = true
        iqube?.disconnect(showStatus = false)
        PhoneBridge.stop(iqubeOwner)
        if (::adapter.isInitialized) connection.close()
        closingForHandoff = false
        if (keepNightMonitor) RideService.ensureNotCharging(this)
        NavBridge.stop()
        handler.removeCallbacksAndMessages(null)
        ui.cancel()
        super.onDestroy()
    }

    /** The screen in front: the onboarding flow while it shows, else the current tab. */
    private fun foreground(): Pair<String, Screen>? =
        onboarding?.let { "Onboarding" to it } ?: screens[tab.ordinal]?.let { tab.label to it }

    // ================================================================ back

    /**
     * Back: onboarding steps; then the tab's sub-page (detail, sub-list); then the tab the app jumped
     * from (e.g. Home after History or a ride opened from Home — also right after closing a sub-page
     * the jump opened); else Home. On Home the system handles it (sheets are their own windows).
     */
    private fun handleBack(): Boolean {
        onboarding?.let { flow ->
            if (screenCall("Onboarding", "back", false) { flow.onBack() }) return true
            if (onboardingAddOnly) closeOnboarding(null) else moveTaskToBack(true)
            return true
        }
        if (tab == Destination.HOME) return false
        val origin = jump?.takeIf { it.to == tab }
        if (screens[tab.ordinal]?.let { screenCall(tab.label, "back", false) { it.onBack() } } == true) {
            if (origin?.closesSubPage == true) { jump = null; showTab(origin.from) }
            return true
        }
        jump = null
        showTab(origin?.from ?: Destination.HOME)
        return true
    }

    /** API 33+: a registered callback always consumes back, so it is registered only when back is ours. */
    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        val wanted = onboarding != null || tab != Destination.HOME
        if (wanted == backRegistered) return
        val callback = backCallback ?: OnBackInvokedCallback { handleBack() }.also { backCallback = it }
        if (wanted) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        backRegistered = wanted
    }

    /** Android 11-12, and 13+ when the system still routes back through key events. */
    @Deprecated("Superseded by OnBackInvokedCallback on API 33+")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    // ================================================================ shell

    private fun prepareWindow() {
        window.setBackgroundDrawable(ColorDrawable(Theme.background))
        @Suppress("DEPRECATION") // Needed on Android 11-14; Android 15+ is edge-to-edge regardless.
        run {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            window.isStatusBarContrastEnforced = false
        }
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        // The UI is dark already; keep HyperOS per-app dark mode and "make more apps dark" from recolouring it.
        window.decorView.isForceDarkAllowed = false
        window.insetsController?.setSystemBarsAppearance(
            0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
    }

    /**
     * Root FrameLayout { column { content (weight 1); NavigationBar }; [onboarding]; SnackbarHost }.
     * The insets listener pads sides and the navigation bar and returns the insets (not CONSUMED) so
     * every screen's TopAppBar still receives the status-bar inset.
     */
    private fun buildShell(): View {
        root = FrameLayout(this).apply { setBackgroundColor(Theme.background) }
        shell = column()
        content = FrameLayout(this)
        shell.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        nav = NavigationBar(this, Destination.entries.map { NavItem(it.label, it.icon) }, tab.ordinal) { index ->
            nav.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            jump = null // The rider chose the tab: back goes Home from here.
            showTab(Destination.entries[index])
        }
        nav.onReselect = { index ->
            jump = null
            val screen = screens[index]
            val handled = screen?.let { screenCall(Destination.entries[index].label, "back", false) { it.onBack() } } == true
            if (!handled) {
                if (screen is RidesScreen) screen.scrollToTop() else (screen?.view as? Scaffold)?.page?.scrollToTop()
            }
        }
        shell.addView(nav, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(shell, FrameLayout.LayoutParams(MATCH, MATCH))
        snackbars = SnackbarHost(this)
        // M3: a snackbar sits above the foreground screen's FAB (Connect, Maps), never over it.
        // During onboarding it sits above the flow's bottom action (Continue, Cancel / Try again).
        snackbars.anchor = {
            when {
                imeBottom > 0 -> null
                onboarding != null -> (onboarding as? OnboardingFlow)?.bottomAction?.takeIf { it.isShown }
                else -> screens[tab.ordinal]?.view?.findShownFab()
            }
        }
        root.addView(snackbars, FrameLayout.LayoutParams(MATCH, MATCH))
        nav.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSnackbarOffset() }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val imeVisible = insets.isVisible(WindowInsets.Type.ime())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            systemBottom = bars.bottom
            imeBottom = if (imeVisible) ime.bottom else 0
            shell.setPadding(bars.left, 0, bars.right, imeBottom)
            nav.applyBottomInset(bars.bottom)
            nav.visible(!imeVisible)
            updateSnackbarOffset()
            insets
        }
        return root
    }

    /** Snackbars sit above the navigation bar, the keyboard, or the system bar under the onboarding flow. */
    private fun updateSnackbarOffset() {
        if (!::snackbars.isInitialized) return
        snackbars.bottomOffset = when {
            imeBottom > 0 -> imeBottom
            onboarding != null -> systemBottom
            nav.visibility == View.VISIBLE && nav.height > 0 -> nav.height
            else -> systemBottom
        }
    }

    /** Creates a tab's screen on first use; its view stays in [content] until the shell is rebuilt. */
    private fun screen(target: Destination): Screen {
        screens[target.ordinal]?.let { return it }
        val created: Screen = guarded(target) {
            when (target) {
                Destination.HOME -> HomeScreen(this).also { home = it }
                Destination.NAVIGATE -> NavigateScreen(this)
                Destination.RIDES -> RidesScreen(this)
                Destination.INSIGHTS -> InsightsScreen(this)
                Destination.MORE -> MoreScreen(this)
            }
        }
        val slot = TouchGate(this)
        (created.view.parent as? android.view.ViewGroup)?.removeView(created.view)
        slot.addView(created.view, FrameLayout.LayoutParams(MATCH, MATCH))
        slot.visibility = View.GONE
        content.addView(slot, FrameLayout.LayoutParams(MATCH, MATCH))
        screens[target.ordinal] = created
        slots[target.ordinal] = slot
        return created
    }

    /**
     * A failing screen must not take the scooter link down with it (a crash ends the ride's BLE
     * link): its errors are logged once and the call is skipped.
     */
    private inline fun <T> screenCall(name: String, what: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (e: Exception) {
        if (failedScreens.add("$name.$what")) appendLog("UI error in $name ($what): ${e.javaClass.simpleName}: ${e.message}")
        fallback
    }

    private fun guarded(target: Destination, create: () -> Screen): Screen = screenCall(target.label, "create", null) { create() }
        ?: object : Screen {
            private val bar = TopAppBar(this@MainActivity).apply { title = target.label }
            override val view: View = Scaffold(this@MainActivity, bar).apply {
                page.add(emptyState("warning", "Something went wrong", null, tonalButton("Copy log", "content_copy") { copyLog() }), Spacing.XL)
            }
        }

    /**
     * Shows [target] with a fade-through. Idempotent: the tab already in front is left alone (no
     * restarted animation, no second onShow). A screen created now (first visit, or after the shell
     * was rebuilt) gets onShow even without a switch. Tabs still fading from earlier rapid taps are
     * hidden and closed at once. [hideOutgoing] false when the outgoing tab was already hidden
     * (under the onboarding flow).
     */
    private fun showTab(target: Destination, hideOutgoing: Boolean = true) {
        val previous = tab
        val switching = target != previous
        val existed = screens[target.ordinal] != null
        if (!switching && existed && slots[target.ordinal]?.let { it.visibility == View.VISIBLE && it.touchable } == true) {
            nav.select(target.ordinal, animate = false)
            updateBackCallback()
            return
        }
        val outgoing = screens[previous.ordinal]
        if (switching) hideKeyboard()
        if (visible && switching && hideOutgoing && onboarding == null) outgoing?.let { screenCall(previous.label, "hide", Unit) { it.onHide() } }
        tab = target
        val current = screen(target)
        val incoming = slots[target.ordinal] ?: return
        nav.select(target.ordinal)
        slots.forEachIndexed { index, slot ->
            if (slot != null && index != target.ordinal && index != previous.ordinal) {
                slot.close()
                slot.animate().cancel()
                slot.alpha = 1f; slot.scaleX = 1f; slot.scaleY = 1f
                slot.visible(false)
            }
        }
        // The incoming tab is always the top child: touches reach it first, never a leaving tab.
        if (content.indexOfChild(incoming) != content.childCount - 1) incoming.bringToFront()
        Motion.fadeThrough(if (switching) slots[previous.ordinal] else null, incoming)
        nav.setBadge(Destination.NAVIGATE.ordinal, null)
        updateBackCallback()
        updateShellAccessibility()
        if (visible && onboarding == null && (switching || !existed)) screenCall(target.label, "show", Unit) { current.onShow() }
        render()
        scheduleNavigationCheck()
    }

    /** Runs [checkNavigation] once the current transition has finished. */
    private fun scheduleNavigationCheck() {
        handler.removeCallbacks(navCheck)
        handler.postDelayed(navCheck, Motion.FADE_OUT_MS + Motion.FADE_IN_MS + 150)
    }

    /**
     * Self-check of the shell's navigation invariants after a switch: the current tab's slot is
     * shown, touchable and on top; no other tab is shown; the navigation bar marks the current tab;
     * the onboarding overlay (when present) is on top and touchable. A violation is logged once
     * per kind ("Navigation self-check: …" in Diagnostics), never thrown.
     */
    private fun checkNavigation() {
        if (!::content.isInitialized || !::nav.isInitialized) return
        val problems = ArrayList<String>(2)
        val current = slots[tab.ordinal]
        when {
            current == null -> problems += "${tab.label} has no screen"
            current.visibility != View.VISIBLE -> problems += "${tab.label} is not shown"
            !current.touchable -> problems += "${tab.label} does not take touches"
            content.indexOfChild(current) != content.childCount - 1 -> problems += "${tab.label} is under another tab"
        }
        slots.forEachIndexed { index, slot ->
            if (slot != null && index != tab.ordinal && slot.visibility == View.VISIBLE) problems += "${Destination.entries[index].label} is still shown behind ${tab.label}"
        }
        if (nav.selected != tab.ordinal) problems += "navigation bar marks ${Destination.entries.getOrNull(nav.selected)?.label} instead of ${tab.label}"
        onboardingGate?.let { gate ->
            if (!gate.touchable || root.indexOfChild(gate) < root.indexOfChild(shell)) problems += "onboarding is not in front"
            if (shell.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) problems += "the shell is not hidden from TalkBack under onboarding"
        }
        for (problem in problems) if (navProblems.add(problem)) appendLog("Navigation self-check: $problem")
    }

    private fun dismissSheets() {
        sheets.forEach { runCatching { it.dismiss() } }
        sheets.clear()
    }

    // ================================================================ onboarding

    /** Full-screen first-run flow, or More › Add scooter ([addOnly]); lands on Home when done. */
    private fun showOnboarding(addOnly: Boolean) {
        if (onboarding != null || !::root.isInitialized || Demo.active) return
        val flow = screenCall("Onboarding", "create", null) {
            OnboardingFlow(this, addOnly) { result -> Ui.post { closeOnboarding(result) } }
        } ?: return
        hideKeyboard()
        dismissSheets()
        if (visible) screens[tab.ordinal]?.let { screenCall(tab.label, "hide", Unit) { it.onHide() } }
        onboarding = flow
        onboardingAddOnly = addOnly
        val view = flow.view
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        if (view.background == null) view.setBackgroundColor(Theme.background)
        val overlay = TouchGate(this)
        overlay.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        overlay.isClickable = true // Touches never reach the shell underneath.
        onboardingGate = overlay
        root.addView(overlay, root.indexOfChild(snackbars), FrameLayout.LayoutParams(MATCH, MATCH))
        // TalkBack stays in the flow too: nothing of the shell underneath (tabs, navigation bar) is announced.
        updateShellAccessibility()
        if (Motion.enabled() && isAttachedToWindowCompat()) {
            overlay.alpha = 0f
            overlay.animate().alpha(1f).setDuration(Motion.FADE_IN_MS).setInterpolator(Motion.emphasizedDecelerate).start()
        }
        overlay.requestApplyInsets()
        updateSnackbarOffset()
        updateBackCallback()
        scheduleNavigationCheck()
        if (visible) screenCall("Onboarding", "show", Unit) { flow.onShow() }
        render()
    }

    /** Ends the flow; [result] = the scooter added (connect it and land on Home with the ignition sweep). */
    private fun closeOnboarding(result: SavedScooter?) {
        if (onboarding == null) return
        val wasAddOnly = onboardingAddOnly
        removeOnboarding(animate = true)
        reloadSaved()
        updateSnackbarOffset()
        updateBackCallback()
        // Home after a scooter was added (or the first run); a cancelled Add scooter stays where it began.
        val landHome = result != null || !wasAddOnly
        if (landHome) {
            jump = null
            if (tab != Destination.HOME) showTab(Destination.HOME, hideOutgoing = false)
            else if (visible) screens[tab.ordinal]?.let { screenCall(tab.label, "show", Unit) { it.onShow() } }
        } else if (visible) {
            // showOnboarding hid the tab underneath.
            screens[tab.ordinal]?.let { screenCall(tab.label, "show", Unit) { it.onShow() } }
        }
        if (result != null) {
            val mac = result.mac
            if (active?.mac?.equals(mac, ignoreCase = true) != true) runCatching { Scooters.setActive(this, mac) }
            reloadSaved()
            when {
                current.phase == LinkPhase.READY && mac.equals(dataMac, ignoreCase = true) -> home?.ignitionSweep()
                current.phase == LinkPhase.IDLE && !current.reconnecting -> connect(mac)
            }
            if (wasAddOnly) showSnackbar("${result.nickname.ifBlank { PairingRules.DEFAULT_NICKNAME }} added")
        }
        render()
    }

    private fun removeOnboarding(animate: Boolean = false) {
        val flow = onboarding ?: return
        onboarding = null
        val overlay = onboardingGate
        onboardingGate = null
        // From now on touches belong to the shell, even while the flow fades out above it.
        overlay?.close()
        updateShellAccessibility()
        screenCall("Onboarding", "hide", Unit) { flow.onHide() }
        screenCall("Onboarding", "dispose", Unit) { flow.dispose() }
        if (overlay == null) { (flow.view.parent as? android.view.ViewGroup)?.removeView(flow.view); return }
        overlay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (animate && Motion.enabled() && overlay.isAttachedToWindow) {
            overlay.isClickable = false
            overlay.animate().alpha(0f).setDuration(Motion.FADE_OUT_MS * 2).setInterpolator(Motion.emphasizedAccelerate)
                .withEndAction { (overlay.parent as? FrameLayout)?.removeView(overlay) }.start()
        } else {
            (overlay.parent as? FrameLayout)?.removeView(overlay)
        }
    }

    private fun isAttachedToWindowCompat(): Boolean = ::root.isInitialized && root.isAttachedToWindow

    /**
     * While the onboarding / add-scooter flow covers the shell, the shell root (tabs + navigation bar)
     * is hidden from TalkBack (NO_HIDE_DESCENDANTS), so swiping never lands under the flow; restored
     * when it closes. Re-applied after every tab switch and shell rebuild (checked by [checkNavigation]).
     */
    private fun updateShellAccessibility() {
        if (!::shell.isInitialized) return
        val mode = if (onboarding != null) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (shell.importantForAccessibility != mode) shell.importantForAccessibility = mode
    }

    // ================================================================ permissions

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private fun hasBluetoothAccess() = connection.permissions().all(::granted)
    private fun hasLocation() = granted(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun notificationsAllowed() = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)

    /** Cheap per-frame check: PhoneBridge re-reads grants every few seconds and on resume while it runs. */
    private fun listenerAccess() = if (PhoneBridge.running) PhoneBridge.access.notifications else notificationAccess()

    private fun notificationAccess() = runCatching {
        getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(this, MapsNavigationListener::class.java))
    }.getOrDefault(false)

    /**
     * After "Don't allow" twice Android stops showing the dialog; requests then fail silently. A group
     * is treated as blocked once a denial came without a rationale, and the grant action opens App info.
     */
    private fun blocked(group: String, missing: List<String>) =
        missing.isNotEmpty() && prefs.getBoolean("blocked_$group", false) && missing.none { shouldShowRequestPermissionRationale(it) }

    private fun request(group: String, permissions: Array<String>, code: Int) {
        val missing = permissions.filterNot(::granted)
        if (missing.isEmpty()) { onAccessChanged(); return }
        // Upgrading Approximate to Precise: Android 12+ ignores a fine-only request, so ask for both.
        // Nearby devices: scan rides along in the same dialog (adding a scooter needs it).
        val ask = when (group) {
            "location" -> permissions.toList()
            "bluetooth" -> missing + listOf(Manifest.permission.BLUETOOTH_SCAN).filter { Build.VERSION.SDK_INT >= 31 && !granted(it) }
            else -> missing
        }
        if (blocked(group, missing)) openAppSettings() else requestPermissions(ask.toTypedArray(), code)
    }

    private fun requestBluetoothAccess() = request("bluetooth", connection.permissions(), REQUEST_BLUETOOTH)
    private fun requestLocation() = request("location", LOCATION, REQUEST_LOCATION)

    private fun state(group: String, permissions: Array<String>): PermissionState {
        val missing = permissions.filterNot(::granted)
        return when {
            missing.isEmpty() -> PermissionState.GRANTED
            blocked(group, missing) -> PermissionState.BLOCKED
            missing.size < permissions.size -> PermissionState.PARTIAL
            else -> PermissionState.DENIED
        }
    }

    override fun permission(permission: AppPermission): PermissionState = if (Demo.active) demoPermission(permission) else when (permission) {
        AppPermission.BLUETOOTH -> state("bluetooth", connection.permissions())
        AppPermission.NOTIFICATION_ACCESS -> if (listenerAccess()) PermissionState.GRANTED else PermissionState.DENIED
        AppPermission.LOCATION -> when {
            hasLocation() -> PermissionState.GRANTED
            blocked("location", LOCATION.filterNot(::granted)) -> PermissionState.BLOCKED
            granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> PermissionState.PARTIAL
            else -> PermissionState.DENIED
        }
        AppPermission.PHONE -> state("phone", PHONE_INFO)
        AppPermission.ANSWER_CALLS -> state("answer", ANSWER)
        AppPermission.NOTIFICATIONS ->
            if (Build.VERSION.SDK_INT < 33) PermissionState.NOT_NEEDED
            else state("notifications", arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    /** Demo mode simulates a fully set-up app (no "Allow" rows over simulated data); real grants return on exit. */
    private fun demoPermission(permission: AppPermission): PermissionState =
        if (permission == AppPermission.NOTIFICATIONS && Build.VERSION.SDK_INT < 33) PermissionState.NOT_NEEDED else PermissionState.GRANTED

    override fun requestPermission(permission: AppPermission) {
        if (Demo.active) return
        when (permission) {
            AppPermission.BLUETOOTH -> requestBluetoothAccess()
            AppPermission.NOTIFICATION_ACCESS -> openNotificationAccess()
            AppPermission.LOCATION -> requestLocation()
            AppPermission.PHONE -> request("phone", PHONE_INFO, REQUEST_PHONE)
            AppPermission.ANSWER_CALLS -> request("answer", ANSWER, REQUEST_ANSWER)
            AppPermission.NOTIFICATIONS ->
                if (Build.VERSION.SDK_INT >= 33) request("notifications", arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    override fun openAppSettings() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        catch (_: ActivityNotFoundException) { showSnackbar("Open Settings › Apps › Ruta") }
    }

    override fun openLocationSettings() {
        try { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        catch (_: ActivityNotFoundException) { showSnackbar("Turn on Location in quick settings") }
    }

    /**
     * Set when the notification-access page was opened on Android 13+. An app installed from a
     * browser or file manager is "restricted" there: the toggle stays greyed out until App info ›
     * ⋮ › Allow restricted settings. Back without access, [onResume] says so once.
     */
    private var listenerAccessAsked = false

    private fun openNotificationAccess() {
        listenerAccessAsked = Build.VERSION.SDK_INT >= 33
        val component = ComponentName(this, MapsNavigationListener::class.java).flattenToString()
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
        try { startActivity(detail) } catch (_: ActivityNotFoundException) {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            catch (_: ActivityNotFoundException) { showSnackbar("Open Settings › Notification access") }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty()) return // Dialog dismissed without an answer.
        val results = permissions.indices.associate { permissions[it] to (grantResults.getOrNull(it) == PackageManager.PERMISSION_GRANTED) }
        // Remember groups Android will no longer ask for, per group.
        fun note(group: String, members: Array<String>) {
            val asked = members.filter { it in results }
            if (asked.isEmpty()) return
            val denied = asked.filter { results[it] == false }
            val stuck = denied.isNotEmpty() && denied.none { shouldShowRequestPermissionRationale(it) }
            prefs.edit().putBoolean("blocked_$group", stuck).apply()
        }
        note("bluetooth", connection.permissions())
        note("location", LOCATION)
        note("phone", PHONE_INFO)
        note("answer", ANSWER)
        if (Build.VERSION.SDK_INT >= 33) note("notifications", arrayOf(Manifest.permission.POST_NOTIFICATIONS))

        if (requestCode == REQUEST_BLUETOOTH) {
            val mac = pendingConnect
            pendingConnect = null
            if (hasBluetoothAccess()) {
                appendLog("Nearby devices allowed")
                if (mac != null && current.phase == LinkPhase.IDLE) startConnection(mac)
            } else {
                appendLog("Nearby devices not allowed")
                if (onboarding == null) showSnackbar("Allow Nearby devices to connect", "Allow") { requestPermission(AppPermission.BLUETOOTH) }
            }
        }
        if (results[Manifest.permission.ACCESS_FINE_LOCATION] == true) appendLog("Location allowed: rides will be recorded")
        else if (results.containsKey(Manifest.permission.ACCESS_FINE_LOCATION)) appendLog("Location not allowed: rides are not recorded")
        onAccessChanged()
    }

    /** Re-evaluates everything that depends on a grant. */
    private fun onAccessChanged() {
        refreshScooters()
        PhoneBridge.refreshAccess()
        // Adds the location type to the running service so rides record with the screen off.
        if (hasLocation()) RideService.refresh(this)
        scheduleRender()
    }

    // ================================================================ connection

    /** Bonded devices are only listed while the adapter is on. */
    private fun bluetoothOn() = runCatching { getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun isBonded(mac: String): Boolean = runCatching {
        getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(mac.uppercase(Locale.ROOT))?.bondState == BluetoothDevice.BOND_BONDED
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    override fun requestBluetoothOn() {
        if (!hasBluetoothAccess()) { requestBluetoothAccess(); return }
        try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
        catch (_: Exception) { openBluetoothSettings() }
    }

    private fun startConnection(mac: String) {
        if (Demo.active) return // Demo mode: no Bluetooth activity at all.
        // The simulator's address never reaches the radio: with the simulator off there is nothing to connect to.
        if (Sim.isSimAddress(mac) && !Sim.active) {
            appendLog("Not connecting: the simulator is off")
            autoAttempt = false
            forgetSimScooter()
            scheduleRender()
            return
        }
        // Critic 13: a saved scooter of an experimental brand stays saved but never connects while Experimental is off.
        val brand = saved.firstOrNull { it.mac.equals(mac, ignoreCase = true) }?.brand ?: Brand.HERO_VIDA
        if (!CapsUi.usable(brand, experimentalOn)) {
            appendLog("Not connecting: ${brand.displayName} support is off (Experimental)")
            if (!autoAttempt) showSnackbar(CapsUi.DISABLED_NOTE)
            autoAttempt = false
            scheduleRender()
            return
        }
        // The link for this brand; the guard stays as a second line (each adapter's connect refuses other brands too).
        val chosen = adapterFor(brand)
        if (!adapterDrives(chosen.profile, brand)) {
            appendLog("Not connecting: no ${brand.displayName} link yet")
            if (!autoAttempt) showSnackbar("${brand.displayName} isn't supported yet")
            autoAttempt = false
            scheduleRender()
            return
        }
        // QA simulator: its scooter needs neither Bluetooth access nor the radio (SimTransport).
        val simulated = Sim.owns(mac)
        if (!simulated && !hasBluetoothAccess()) { pendingConnect = mac; requestBluetoothAccess(); return }
        if (!simulated && !bluetoothOn()) {
            lastError = "Bluetooth is off"
            if (!autoAttempt) showSnackbar("Bluetooth is off", "Turn on") { requestBluetoothOn() }
            autoAttempt = false
            scheduleRender()
            return
        }
        hideKeyboard()
        if (!mac.equals(dataMac, ignoreCase = true)) {
            analytics.clear(); vehicleState = null; tcu = null; lastReadingAt = 0; dataMac = mac
            RideInputs.vehicle(null)
        }
        var released = false
        if (chosen !== current) {
            // One link at a time: let go of the other brand's link before switching.
            if (current.phase != LinkPhase.IDLE || current.reconnecting) { releaseForSwitch(current); released = true }
            current = chosen
            appendLog("Link: ${chosen.profile.brand.displayName}")
        }
        pushFeatures()
        // Not paired with Android yet: ScooterConnection's bond step answers the pairing request with
        // the saved PIN (PinResponder); outcomes arrive on [pairingListener].
        prefs.edit().putString(DATA_MAC, mac).apply()
        val session = UUID.randomUUID().toString()
        // History rows from this link record which scooter they came from (schema v8).
        telemetry.useScooter(Scooters.find(this, mac)?.ref ?: ScooterRef(PairingRules.normalizeMac(mac) ?: mac, Brand.HERO_VIDA))
        ui.launch(io) { runCatching { telemetry.newSession(session) } }
        lastError = null
        RideRuntime.releaseBackgroundLink?.invoke()
        current.connect(mac, pin = null)
        RideInputs.link(current.phase)
        if (current.phase != LinkPhase.IDLE) startRideService()
        else if (released) onEnded(linkLost = false) // Nothing replaced the released link: end as it would have.
    }

    /**
     * Lets go of [link] to start another one at once. Its end does not stop RideService: that STOP
     * intent would arrive after the next link's start and end it (RideService calls stopConnection).
     */
    private fun releaseForSwitch(link: VehicleAdapter) {
        switchingLink = true
        try { link.disconnect(showStatus = false) } finally { switchingLink = false }
    }

    // ================================================================ links by brand

    /** The link that drives [brand]'s scooters (docs/ARCHITECTURE.md, "Adding a brand"). */
    private fun adapterFor(brand: Brand): VehicleAdapter = when (brand) {
        Brand.HERO_VIDA -> adapter
        Brand.TVS_IQUBE -> iqube ?: buildIqube().also { iqube = it }
    }

    private fun buildIqube(): IqubeAdapter {
        val events = object : VehicleEvents {
            override fun status(text: String) { if (current === iqube) onConnectionStatus(text) else appendLog(text) }
            override fun log(line: String) = appendLog(line)
            override fun telemetry(event: TelemetryEvent) = onIqubeTelemetry(event)
            override fun connected() {
                if (current !== iqube) return
                // Calls, music and messages are followed while the link is up, also in the background.
                PhoneBridge.start(applicationContext, iqubeOwner)
                onConnected()
                feedCluster()
            }
            override fun ended(linkLost: Boolean) {
                if (!linkLost) PhoneBridge.stop(iqubeOwner)
                if (current === iqube) onEnded(linkLost)
            }
        }
        return IqubeAdapter(
            events = events,
            // The simulator's address only ever gets the simulator (and nothing while it is off), never the radio.
            transportFor = { mac -> Sim.transport(mac, mainTimers) ?: if (Sim.isSimAddress(mac)) null else bluetoothDevice(mac)?.let { AndroidGattTransport(this, it) } },
            timers = mainTimers,
            savedBrand = { mac -> saved.firstOrNull { it.mac.equals(mac, ignoreCase = true) }?.brand }
        ).also { it.heartbeatAllowed = iqubeClock }
    }

    /** The device at [mac] while Bluetooth is on; null otherwise (the iQube link retries). */
    private fun bluetoothDevice(mac: String): BluetoothDevice? = runCatching {
        getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.getRemoteDevice(mac.uppercase(Locale.ROOT))
    }.getOrNull()

    /** The scooter's own range (iQube, spec T3); Hero's decoded range (none yet). */
    private fun scooterRangeKm(): Double? =
        if (current === adapter) connection.decodedRangeKm else iqube?.takeIf { current === it }?.snapshot?.rangeKm

    /** Feature switches (shared prefs, More › Features and Alerts) to the iQube link. Hero reads its own. */
    private fun pushFeatures() {
        iqube?.setFeatures(
            nav = connection.navigationEnabled, music = connection.musicEnabled, calls = connection.callsEnabled,
            messages = Alerts.enabled(this, AlertKind.MESSAGE_SENDER), handlebar = connection.handlebarControlsEnabled
        )
    }

    /**
     * Phone and Maps state to the active link's display, each channel only when the brand's display
     * can show it (caps). Hero's ScooterConnection follows PhoneBridge and NavBridge itself, unchanged.
     */
    private fun feedCluster() {
        if (!::current.isInitialized || current is HeroVidaAdapter || Demo.active) return
        val link = current
        val sink = link.cluster ?: return
        if (link.phase != LinkPhase.READY) return
        pushFeatures()
        val caps = link.profile.caps
        val simulated = Sim.owns(link.address)
        if (caps.callerName) {
            val call = simCall?.takeIf { simulated } ?: PhoneBridge.call
            sink.call(if (call.inCall) CallCue(call, call.display) else null)
        }
        if (caps.music != MusicStyle.NONE) {
            sink.music(simMusic?.takeIf { simulated } ?: PhoneBridge.media?.let { MusicCue(it.title, it.artist, it.playing, PhoneBridge.volume.level, null) })
        }
        if (caps.nav != null) sink.nav(navCue())
    }

    /** The current Maps step as a brand-neutral cue; null without a route. */
    private fun navCue(): NavCue? {
        val cue = NavBridge.cue ?: return null
        val distances = NavBridge.distances()
        val now = java.time.LocalTime.now()
        val arrival = if (cue.arrivalHour24 != null && cue.arrivalMinute != null) cue.arrivalHour24 * 60 + cue.arrivalMinute else null
        val minutesLeft = arrival?.let { (it - (now.hour * 60 + now.minute) + 1440) % 1440 }
        return NavCue(
            maneuver = cue.maneuver, toTurnM = distances?.maneuverM ?: cue.distanceMeters, road = cue.road.takeIf { it.isNotBlank() },
            remainingM = distances?.remainingM ?: cue.remainingMeters, remainingMin = minutesLeft, arrivalMinuteOfDay = arrival,
            next = cue.thenTurn?.let { Maneuver.fromHero(it) }
        )
    }

    /** "Show who messaged" on a display with a message card (iQube): sender only, never the text. */
    private fun onIqubeMessage(notice: MessageNotice) {
        val link = iqube ?: return
        if (current !== link || link.phase != LinkPhase.READY || Demo.active) return
        if (link.profile.caps.message == MessageStyle.NONE || !Alerts.enabled(this, AlertKind.MESSAGE_SENDER)) return
        link.cluster.message(MessageCue(notice.app, notice.sender))
    }

    /** iQube telemetry (neutral events). Hero keeps its own path through [HeroVidaEvents]. */
    private fun onIqubeTelemetry(event: TelemetryEvent) {
        if (current !== iqube) return
        when (event) {
            is TelemetryEvent.Battery -> onReading(event.reading)
            is TelemetryEvent.Status -> event.status.ignitionOn?.let { on ->
                // Screens still read the Hero-shaped state; an iQube fills only the ignition (caps hide the rest).
                val state = VehicleState(ignitionOn = on, immobilised = false, handleLocked = false, rideMode = 0,
                    regenLevel = 0, accelerationLevel = 0, speedLimit = 0, time = System.currentTimeMillis())
                vehicleState = state
                RideInputs.vehicle(state)
                appendLog("Ignition ${if (on) "on" else "off"}")
                scheduleRender()
            }
            is TelemetryEvent.Button -> onIqubeButton(event.action)
            else -> scheduleRender()
        }
    }

    /** Spec §8 handlebar buttons -> media actions (B1-B5), through the same phone actions Hero uses. */
    private fun onIqubeButton(action: HandlebarAction) {
        val event = when (action) {
            HandlebarAction.NEXT -> HardControlEvent.MUSIC_NEXT
            HandlebarAction.PREVIOUS -> HardControlEvent.MUSIC_PREVIOUS
            HandlebarAction.VOLUME_UP -> HardControlEvent.MUSIC_VOLUME_UP
            HandlebarAction.ASSISTANT -> HardControlEvent.VOICE_START
            else -> return
        }
        if (!connection.handlebarControlsEnabled) return
        val done = PhoneBridge.handlebar(event)
        iqubeHandlebar = done to SystemClock.elapsedRealtime()
        appendLog("Handlebar: $done")
        scheduleRender()
    }

    /**
     * Pairing outcomes outside the onboarding flow (which shows its own). A pairing failure also fails
     * the connection, so its snackbar comes from [onConnectionStatus]; ScooterConnection logs the rest.
     */
    private fun onPairingEvent(event: PairingEvent) {
        if (onboarding != null || Demo.active) return
        if (event is PairingEvent.SystemDialog) {
            // Some skins (HyperOS) still show Android's dialog: give the rider the saved PIN to paste.
            showSnackbar("PIN ${event.pin}", "Copy") { copyText("Scooter PIN", event.pin, sensitive = true) }
        }
    }

    /**
     * Fresh launch or Bluetooth turned on: connect to the active scooter so rides record without a
     * tap. Only with Bluetooth on and allowed, and only a scooter its brand lets Ruta reach unattended
     * ([mayAutoConnect]: for Hero Vida, one Android is paired with or whose PIN is saved).
     */
    private fun autoConnect(trigger: String) {
        val scooter = active ?: return
        if (!prefs.getBoolean(AUTO_CONNECT, true) || onboarding != null || Demo.active) return
        if (current.phase != LinkPhase.IDLE || current.reconnecting || !hasBluetoothAccess() || !bluetoothOn()) return
        if (!BrandRegistry.of(scooter.brand).mayAutoConnect(bonded = { isBonded(scooter.mac) }, hasPin = scooter.hasPin)) return
        appendLog("Connecting automatically: $trigger")
        autoAttempt = true
        startConnection(scooter.mac)
        if (current.phase == LinkPhase.IDLE) autoAttempt = false
    }

    /** Connects when Not charging alert needs live telemetry, even if Auto-connect is turned off. */
    private fun connectForNightAlert() {
        val scooter = active ?: return
        if (userDisconnected || onboarding != null || Demo.active || Sim.active) return
        if (current.phase != LinkPhase.IDLE || current.reconnecting || !hasBluetoothAccess() || !bluetoothOn()) return
        if (!BrandRegistry.of(scooter.brand).mayAutoConnect(bonded = { isBonded(scooter.mac) }, hasPin = scooter.hasPin)) return
        appendLog("Connecting automatically: Not charging alert")
        autoAttempt = true
        startConnection(scooter.mac)
        if (current.phase == LinkPhase.IDLE) autoAttempt = false
    }

    /**
     * Starts the ride service while the app is still in front: Android 12+ refuses a foreground-service
     * start from the background, and connecting can take up to 35 s, by which time the user may be in Maps.
     * The first connection also asks (once) for notifications and location, which rides need.
     */
    private fun startRideService() {
        RideRuntime.stopConnection = stopHandle
        try { RideService.start(this) }
        catch (e: Exception) {
            appendLog("Ride service unavailable (${e.javaClass.simpleName})")
            showSnackbar("Keep Ruta open during this ride")
        }
        if (onboarding != null) return // The flow asks for these on its permissions step.
        val wanted = mutableListOf<String>()
        if (!notificationsAllowed() && !prefs.getBoolean("asked_notifications", false)) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (!hasLocation() && !prefs.getBoolean("asked_location", false)) wanted += LOCATION
        if (wanted.isEmpty()) return
        prefs.edit().putBoolean("asked_notifications", true).putBoolean("asked_location", true).apply()
        requestPermissions(wanted.toTypedArray(), REQUEST_RIDE)
    }

    private fun onConnectionStatus(message: String) {
        appendLog(message)
        val failed = current.phase == LinkPhase.IDLE && !current.reconnecting
        if (message == IqubeAdapter.STORM) {
            // K10: the link waits 60 s before the next try; the rider can end the loop now.
            lastError = IqubeAdapter.STORM
            if (onboarding == null) showSnackbar(IqubeAdapter.STORM)
        } else if (!failed && lastError == IqubeAdapter.STORM) lastError = null // The next try started.
        if (!failed) { scheduleRender(); return }
        val wasAuto = autoAttempt
        autoAttempt = false
        if (message.startsWith("Disconnected")) {
            lastError = null
            if (onboarding == null) showSnackbar("Disconnected")
            scheduleRender()
            return
        }
        val friendly = friendlyError(message)
        lastError = friendly
        if (onboarding != null) { scheduleRender(); return } // The flow shows its own state.
        if (wasAuto && friendly == "Couldn't reach the scooter") {
            // The scooter is often simply off or out of range when Ruta opens.
            showSnackbar("Scooter not nearby", "Retry") { connect() }
        } else when {
            friendly == "Bluetooth is off" -> showSnackbar(friendly, "Turn on") { requestBluetoothOn() }
            // Only a PIN the scooter received and refused offers to change it.
            PairingRules.failureFor(friendly) == PairingFailure.WRONG_PIN -> showSnackbar(friendly, "Change") { openChangePin(dataMac ?: active?.mac) }
            PairingRules.failureFor(friendly) == PairingFailure.STALE_BOND -> showSnackbar("Forget the scooter in Bluetooth", "Settings") { openBluetoothSettings() } // Lead with the step; then connect.
            else -> showSnackbar(friendly, "Retry") { connect() }
        }
        scheduleRender()
    }

    /** More › Scooters › Change PIN for [mac] (after a wrong PIN outside onboarding). */
    private fun openChangePin(mac: String?) {
        if (mac == null || onboarding != null) { addScooter(); return }
        // The PIN is a sheet over More, not a sub-page: back from More returns to the origin.
        if (tab != Destination.MORE) jump = Jump(tab, Destination.MORE, closesSubPage = false)
        showTab(Destination.MORE)
        (screens[Destination.MORE.ordinal] as? MoreScreen)?.let { more -> screenCall("More", "pin", Unit) { more.changePin(mac) } }
    }

    /** ScooterConnection's diagnostic sentences → short, human snackbar text (the full text is logged). */
    private fun friendlyError(message: String): String = when {
        // Pairing failures arrive as their PairingRules.failureTitle (classified in ScooterConnection).
        PairingRules.failureFor(message) != null -> PairingRules.failureTitle(PairingRules.failureFor(message)!!)
        // GATT 5/15/137: Android's stored pairing no longer matches the scooter (TCU reset / re-paired).
        message.contains("pairing problem", ignoreCase = true) -> PairingRules.failureTitle(PairingFailure.STALE_BOND)
        message.contains("Bluetooth was turned off") || message.contains("Turn on Bluetooth") -> "Bluetooth is off"
        message.contains("could not start pairing", ignoreCase = true) -> "Couldn't pair with the scooter"
        message.contains("Lost the scooter link") -> "Lost the scooter"
        message.contains("does not expose") -> "Not a supported scooter"
        // iQube (spec S8, K10): one app at a time; the charger + ignition drop loop.
        message.contains(IqubeProfile.copy.closeOfficialApp) -> IqubeProfile.copy.closeOfficialApp
        message == IqubeAdapter.STORM -> IqubeAdapter.STORM
        else -> "Couldn't reach the scooter"
    }

    private fun onReading(reading: Reading) {
        analytics.accept(reading)
        RideInputs.reading(reading)
        if (reading.time > lastReadingAt) lastReadingAt = reading.time
        ui.launch(io) {
            try { telemetry.save(reading) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                withContext(Ui.dispatcher) {
                    if (!storageErrorShown) { storageErrorShown = true; showSnackbar("Couldn't save history") }
                }
            }
        }
        scheduleRender()
    }

    private fun onConnected() {
        autoAttempt = false
        lastError = null
        connectedAt = System.currentTimeMillis()
        RideInputs.link(LinkPhase.READY)
        val reconnected = linkWasLost
        linkWasLost = false
        // An automatic reconnect (e.g. mid-ride) is quiet; the connection chip shows it.
        if (onboarding == null && !reconnected) showSnackbar("Scooter connected")
        scheduleRender()
    }

    /**
     * 0x0105 vehicle state. Logged once per change for Diagnostics with the raw ride-mode code, which
     * is not shown elsewhere until its names are known (DESIGN: no raw codes outside Diagnostics).
     */
    private fun onVehicleState(state: VehicleState) {
        val previous = vehicleState
        vehicleState = state
        RideInputs.vehicle(state)
        if (previous == null || previous.copy(time = state.time) != state) {
            appendLog("Vehicle state: ignition ${if (state.ignitionOn) "on" else "off"}, handle ${if (state.handleLocked) "locked" else "unlocked"}" +
                ", ride mode ${state.rideMode}, regen ${state.regenLevel}, acceleration ${state.accelerationLevel}" +
                ", speed limit ${state.speedLimit}" + if (state.immobilised) ", immobilised" else "")
        }
        scheduleRender()
    }

    /**
     * [linkLost]: the link dropped by itself and [ScooterConnection] is reconnecting. RideService and the
     * ride tracker keep running (GPS stays on), so a ride continues if the link returns within
     * [RideMath.LINK_LOST_MS] and otherwise ends as LINK_LOST where the link was lost. The connection
     * reports ended(false) when it gives up, and on Disconnect, the notification's Disconnect or app exit.
     */
    private fun onEnded(linkLost: Boolean) {
        RideInputs.link(LinkPhase.IDLE)
        linkWasLost = linkLost
        if (linkLost || switchingLink || closingForHandoff) { scheduleRender(); return }
        if (!Demo.active && !Sim.active && active != null && Alerts.enabled(this, AlertKind.NOT_CHARGING) && RideService.running) {
            scheduleRender()
            return
        }
        if (RideRuntime.stopConnection === stopHandle) RideRuntime.stopConnection = null
        // A STOP intent is delivered after the pending start, so RideService always reaches startForeground
        // first; stopService could overtake it and make Android kill the app for a missing startForeground.
        try { startService(Intent(this, RideService::class.java).setAction(RideService.ACTION_STOP)) }
        catch (_: Exception) { stopService(Intent(this, RideService::class.java)) }
        scheduleRender()
    }

    // ================================================================ data loading (off the main thread)

    /** Newest ride (Home's last-ride row) and the learned km per % (range), after every saved ride. */
    private fun loadRideData() {
        val revision = RideLive.state.revision
        val source = dataStore()
        rideJob?.cancel()
        rideJob = ui.launch {
            val ride = withContext(io) { runCatching { source.rides(1).firstOrNull() }.getOrNull() }
            if (source.isDemo) {
                // The demo's range uses the seeded month's efficiency (Demo.range); only the last ride is read,
                // and only once the history is seeded (before that the in-memory one stands in).
                if (source === demoStore && demoSeeded) { demoLastRide = ride; demoRidesLoaded = true }
            } else {
                val learned = withContext(io) { runCatching { source.efficiency() }.getOrDefault(source.cachedEfficiency) }
                lastRideCache = ride
                efficiency = learned
            }
            loadedRevision = revision
            scheduleRender()
        }
    }

    /** Last-known battery values from the history store, so Home shows them (dimmed) before connecting. */
    private fun loadLastKnown() {
        ui.launch {
            val readings = withContext(io) {
                runCatching { (0..2).flatMap { pack -> Metric.entries.mapNotNull { metric -> telemetry.latest(metric, pack) } } }.getOrDefault(emptyList())
            }
            if (current.phase != LinkPhase.IDLE && lastReadingAt > 0) return@launch
            for (reading in readings) {
                val current = analytics.reading(reading.pack, reading.metric)
                if (current == null || current.time < reading.time) analytics.accept(reading)
            }
            if (dataMac == null) dataMac = prefs.getString(DATA_MAC, null) ?: prefs.getString("mac", null)
            scheduleRender()
        }
    }

    // ================================================================ saved scooters

    private fun reloadSaved() {
        saved = runCatching { Scooters.all(this) }.getOrDefault(emptyList())
        active = runCatching { Scooters.active(this) }.getOrNull() ?: saved.firstOrNull()
    }

    // In demo mode the demo scooter is the only one ("Demo scooter", "Simulated data"); the rider's stay untouched.
    override val savedScooters: List<SavedScooter> get() = if (Demo.active) listOf(Demo.scooter) else saved
    override val activeScooter: SavedScooter? get() = if (Demo.active) Demo.scooter else active
    override val scooters: List<ScooterDevice> get() = if (Demo.active) emptyList() else bonded
    override val selectedScooter: String? get() = if (Demo.active) Demo.scooter.mac else active?.mac
    override val bluetoothEnabled: Boolean get() = Demo.active || Sim.active || bluetoothOn()

    override fun selectScooter(address: String) { select(address, connecting = false) }

    /**
     * Makes [address] the active scooter. A different linked scooter is let go of; when a connect to the
     * new one follows at once ([connecting]), it is released as a switch so the old link's RideService
     * STOP cannot land after the new start and cut the new link (seen when tapping B during A's auto-connect).
     */
    private fun select(address: String, connecting: Boolean): Boolean {
        if (demoBlocks()) return false
        val known = saved.firstOrNull { it.mac.equals(address, ignoreCase = true) }
        if (known == null) {
            val name = bonded.firstOrNull { it.address.equals(address, ignoreCase = true) }?.name ?: address
            runCatching { Scooters.save(this, SavedScooter(address.uppercase(Locale.ROOT), name, PairingRules.DEFAULT_NICKNAME, false), null) }
        }
        runCatching { Scooters.setActive(this, address) }
        reloadSaved()
        // A different scooter is linked: let go of it so Connect reaches the new one.
        val linkedOther = (current.phase != LinkPhase.IDLE || current.reconnecting) && dataMac?.equals(address, ignoreCase = true) == false
        if (linkedOther) { if (connecting) releaseForSwitch(current) else current.disconnect(showStatus = false) }
        appendLog("Active scooter: ${active?.bleName ?: "—"}")
        scheduleRender()
        return linkedOther && connecting
    }

    override fun connect(address: String?) {
        if (demoBlocks()) return
        autoAttempt = false
        userDisconnected = false
        // Switching scooters: connect() itself selects, so the old link is released as a switch (callers must not
        // select the scooter first: that plain disconnect sends a RideService STOP that cancels the new link).
        val released = address != null && active?.mac?.equals(address, ignoreCase = true) != true && select(address, connecting = true)
        val mac = address ?: active?.mac
        if (mac == null) { addScooter(); return }
        // The address was saved again as another brand (e.g. one radio that was a Vida, now an iQube):
        // the old brand's link to it would keep retrying, so let go of it first.
        val brand = Scooters.find(this, mac)?.brand
        if ((current.phase != LinkPhase.IDLE || current.reconnecting) && brand != null && !adapterDrives(current.profile, brand) &&
            (dataMac ?: current.address)?.equals(mac, ignoreCase = true) == true) {
            appendLog("Saved as ${brand.displayName} now: ending the ${current.profile.brand.displayName} link")
            releaseForSwitch(current)
            startConnection(mac)
            if (current.phase == LinkPhase.IDLE && !current.reconnecting) onEnded(linkLost = false)
            render()
            return
        }
        if (current.phase != LinkPhase.IDLE || current.reconnecting) return
        startConnection(mac)
        // Nothing replaced the released link (e.g. Bluetooth off, brand switched off): end it as it would have.
        if (released && current.phase == LinkPhase.IDLE && !current.reconnecting) onEnded(linkLost = false)
        render()
    }

    override fun cancelConnect() {
        if (demoBlocks()) return
        autoAttempt = false
        userDisconnected = true // Cancelled by the rider: Bluetooth turning on again does not reconnect.
        val retrying = current.reconnecting
        current.disconnect(showStatus = false) // Also stops answering a pairing request.
        RideInputs.link(current.phase)
        appendLog(if (retrying) "Reconnection cancelled" else "Connection cancelled")
        render()
    }

    override fun refreshLink() {
        if (demoBlocks()) return
        if (current.phase != LinkPhase.READY) return
        current.refresh()
        appendLog("Refresh requested")
        showSnackbar("Refreshing data")
    }

    override fun disconnect() {
        if (demoBlocks()) return
        autoAttempt = false
        userDisconnected = true
        current.disconnect()
        RideInputs.link(current.phase)
        render()
    }

    override fun forgetScooter() { active?.let { forgetScooter(it.mac) } }

    override fun forgetScooter(mac: String) {
        if (demoBlocks()) return
        val linked = (current.phase != LinkPhase.IDLE || current.reconnecting) && dataMac?.equals(mac, ignoreCase = true) == true
        if (linked) current.disconnect(showStatus = false)
        val name = saved.firstOrNull { it.mac.equals(mac, ignoreCase = true) }?.nickname ?: PairingRules.DEFAULT_NICKNAME
        runCatching { Scooters.forget(this, mac) }
        if (dataMac?.equals(mac, ignoreCase = true) == true) {
            analytics.clear(); vehicleState = null; tcu = null; lastReadingAt = 0; dataMac = null
            prefs.edit().remove(DATA_MAC).apply()
        }
        reloadSaved()
        appendLog("Scooter forgotten")
        // removeBond is not public API: unpairing happens in Android's Bluetooth settings.
        showSnackbar("$name forgotten", "Unpair") { openBluetoothSettings() }
        scheduleRender()
    }

    override fun renameScooter(mac: String, nickname: String) {
        if (demoBlocks()) return
        runCatching { Scooters.rename(this, mac, PairingRules.nickname(nickname)) }
        reloadSaved()
        scheduleRender()
    }

    /** Keystore encryption runs off the main thread; the Scooters listener refreshes the cache. Never logs the PIN. */
    override fun changeScooterPin(mac: String, pin: String) {
        if (demoBlocks()) return
        val scooter = saved.firstOrNull { it.mac.equals(mac, ignoreCase = true) } ?: return
        ui.launch {
            // save() reports a Keystore failure as false (it does not throw).
            val ok = withContext(io) { runCatching { Scooters.save(this@MainActivity, scooter.copy(hasPin = true), pin) }.getOrDefault(false) }
            appendLog(if (ok) "Scooter PIN changed" else "Scooter PIN could not be saved")
            showSnackbar(if (ok) "PIN saved" else "Couldn't save the PIN")
        }
    }

    override fun addScooter() { if (!demoBlocks()) showOnboarding(addOnly = true) }

    override fun refreshScooters() {
        if (!::adapter.isInitialized) return
        if (Demo.active) { reloadSaved(); return } // No Bluetooth calls in demo mode.
        // Without access, or with Bluetooth off, an empty list says nothing about pairing.
        bonded = if (hasBluetoothAccess() && bluetoothOn()) connection.bondedScooters().map { (name, address) -> ScooterDevice(name, address) } else emptyList()
        reloadSaved()
    }

    override fun openBluetoothSettings() {
        try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        catch (_: ActivityNotFoundException) { showSnackbar("Open Settings › Bluetooth") }
    }

    // ================================================================ Host: state

    override val activity: Activity get() = this
    override val context: Context get() = this
    override val store: TelemetryStore get() = dataStore()
    override val versionName: String
        get() = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()
    override val currentTab: Destination get() = tab

    override val linkPhase: LinkPhase
        get() {
            demoLive()?.let { return if (it.linked) LinkPhase.READY else LinkPhase.IDLE }
            return if (current.reconnecting && current.phase == LinkPhase.IDLE) LinkPhase.CONNECTING else current.phase
        }

    override val reconnecting: Boolean get() = if (Demo.active) false else current.reconnecting

    override val link: LinkStatus
        get() {
            demoLive()?.let { return Demo.link(it) }
            val now = System.currentTimeMillis()
            val phase = linkPhase
            val ready = phase == LinkPhase.READY
            val live = ready && lastReadingAt >= connectedAt && now - lastReadingAt <= LIVE_MS
            // Frames stopped (or never came) on an open link: readings in this session or the link itself are the reference.
            val reference = max(lastReadingAt, connectedAt)
            val silent = ready && !live && now - reference > LIVE_MS
            return LinkStatus(
                phase = phase,
                reconnecting = current.reconnecting,
                live = live,
                silentSince = if (silent) reference else 0L,
                deviceName = (if (current === adapter) connection.deviceName else null) ?: active?.bleName,
                address = dataMac ?: active?.mac,
                error = lastError,
                connectedAt = if (ready) connectedAt else 0L
            )
        }

    override fun reading(pack: Int, metric: Metric): Reading? =
        demoLive()?.let { Demo.reading(it, pack, metric, System.currentTimeMillis()) } ?: if (Demo.active) null else analytics.reading(pack, metric)

    override val vehicle: VehicleState? get() = if (Demo.active) demoLive()?.let { Demo.vehicle(it, System.currentTimeMillis()) } else vehicleState
    override val tcuInfo: TcuInfo? get() = if (Demo.active) null else tcu
    override val odometerKm: Double? get() = if (Demo.active) null else iqube?.takeIf { current === it }?.snapshot?.odometerKm

    override val range: RangeEstimate?
        get() {
            if (Demo.active) return demoLive()?.let { Demo.range(it) }
            val soc = analytics.reading(0, Metric.SOC)?.value
                ?: listOfNotNull(analytics.reading(1, Metric.SOC)?.value, analytics.reading(2, Metric.SOC)?.value).takeIf { it.isNotEmpty() }?.average()
            return RangeModel.estimate(soc, scooterRangeKm(), efficiency)
        }

    override val ride: RideState get() = demoLive()?.let { Demo.ride(it, RideLive.state.revision) } ?: RideLive.state

    override val driveState: DriveState
        get() {
            if (Demo.active) return demoLive()?.let { Demo.driveState(it) } ?: DriveState.UNKNOWN
            if (RideLive.state.charging != null) return DriveState.CHARGING
            // iQube: no BMS status; ignition on = Drive, off = Standby (MULTIBRAND-PLAN §3.5), inferred charging (T9) wins.
            iqube?.takeIf { current === it }?.let { return it.snapshot?.shownDrive ?: DriveState.UNKNOWN }
            val now = System.currentTimeMillis()
            val ready = linkPhase == LinkPhase.READY
            val codes = (0..2).map { pack -> analytics.reading(pack, Metric.STATUS)?.takeIf { ready && now - it.time in 0..FRESH_MS }?.value }
            var state = BmsState.combined(codes)
            // No fresh status (disconnected, or frames stalled): the last-known state; Home dims it.
            if (state == BmsState.UNKNOWN) state = BmsState.combined((0..2).map { pack -> analytics.reading(pack, Metric.STATUS)?.value })
            return when (state) {
                BmsState.DRIVE -> DriveState.DRIVE
                BmsState.STANDBY -> DriveState.STANDBY
                BmsState.UNKNOWN -> DriveState.UNKNOWN
            }
        }

    override val lastRide: Ride?
        get() = if (Demo.active) (if (demoRidesLoaded) demoLastRide else Demo.history?.lastRide) else lastRideCache

    override val navPreview: NavPreview
        get() {
            if (Demo.active) return demoLive()?.let { Demo.navPreview(it, connection.navigationEnabled) } ?: NavPreview()
            val testing = connection.displayTestRunning || connection.roadWidthTestRunning
            val frame = if (testing && connection.phase == LinkPhase.READY) connection.sentNavFrame else NavBridge.frame()
            return NavPreview(
                frame = frame,
                instruction = NavBridge.cue?.instruction,
                road = NavBridge.cue?.road,
                thenTurn = NavBridge.cue?.thenTurn,
                display = connection.navigationDisplay(),
                enabled = connection.navigationEnabled,
                testRunning = testing,
                error = connection.navigationError,
                listenerConnected = NavBridge.listenerConnected,
                updatedAt = NavBridge.updatedAt
            )
        }

    override val musicFeed: ClusterFeed
        get() = if (Demo.active) demoLive()?.let { Demo.musicFeed(it, connection.musicEnabled) } ?: ClusterFeed.UNAVAILABLE else current.cluster?.feed(ClusterChannel.MUSIC) ?: ClusterFeed.UNAVAILABLE
    override val callFeed: ClusterFeed
        get() = if (Demo.active) demoLive()?.let { Demo.callFeed(it, connection.callsEnabled) } ?: ClusterFeed.UNAVAILABLE else current.cluster?.feed(ClusterChannel.CALL) ?: ClusterFeed.UNAVAILABLE

    override val mediaState: MediaState? get() = if (Demo.active) Demo.media() else PhoneBridge.media
    override val callState: CallState get() = if (Demo.active) Demo.call() else PhoneBridge.call

    override val lastHandlebar: Pair<String, Long>?
        get() = when {
            Demo.active -> null
            current === adapter -> connection.lastHandlebar?.let { it to connection.lastHandlebarAt }
            else -> iqubeHandlebar
        }

    override val displayTestRunning: Boolean get() = !Demo.active && (connection.displayTestRunning || connection.roadWidthTestRunning)

    override val logLines: List<String> get() = DiagLog.lines()

    // ================================================================ Host: shell actions

    override fun selectTab(destination: Destination) {
        if (onboarding != null || destination == tab) return
        jump = Jump(tab, destination, closesSubPage = false)
        showTab(destination)
    }

    override fun requestRender() = scheduleRender()

    override fun showSnackbar(text: String, actionLabel: String?, action: (() -> Unit)?) {
        if (::snackbars.isInitialized && root.isAttachedToWindow) snackbars.show(text, actionLabel, action = action)
        else toast(text)
    }

    override fun showSheet(content: View, title: String?): BottomSheet? {
        if (isFinishing || isDestroyed) return null
        sheets.removeAll { !it.isShowing }
        return BottomSheet(this).apply {
            setTitle(title)
            setContent(content)
            show()
            sheets += this
        }
    }

    override fun openRide(id: Long) {
        if (onboarding != null) return
        if (tab != Destination.RIDES) jump = Jump(tab, Destination.RIDES, closesSubPage = true)
        showTab(Destination.RIDES)
        (screens[Destination.RIDES.ordinal] as? RidesScreen)?.let { rides -> screenCall("Rides", "open", Unit) { rides.openRide(id) } }
    }

    override fun subPageClosed() {
        val current = jump ?: return
        if (current.to == tab && current.closesSubPage) jump = current.copy(closesSubPage = false)
    }

    /** Opens the Maps app as is; the rider starts navigation there and directions reach the scooter on their own. */
    override fun openMaps() {
        val launch = packageManager.getLaunchIntentForPackage(MAPS)
        try {
            startActivity(launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")).setPackage(MAPS))
        } catch (_: ActivityNotFoundException) {
            showSnackbar("Install Google Maps for directions")
        }
    }

    override fun media(action: MediaAction) {
        if (Demo.active) {
            if (!Demo.mediaAction(action)) showSnackbar("Nothing is playing")
            scheduleRender()
            return
        }
        if (PhoneBridge.mediaAction(action)) return
        if (!listenerAccess()) showSnackbar("Allow notification access", "Allow") { openNotificationAccess() }
        else showSnackbar("Nothing is playing")
    }

    override fun call(action: CallAction) {
        if (Demo.active) {
            if (!Demo.callAction(action)) showSnackbar("No call")
            scheduleRender()
            return
        }
        if (PhoneBridge.callAction(action)) return
        if (!granted(Manifest.permission.ANSWER_PHONE_CALLS)) showSnackbar("Allow answering calls", "Allow") { requestPermission(AppPermission.ANSWER_CALLS) }
        else showSnackbar("Use the phone app")
    }

    // ================================================================ Host: settings

    override fun isEnabled(feature: Feature): Boolean = when (feature) {
        Feature.DIRECTIONS -> connection.navigationEnabled
        Feature.MUSIC -> connection.musicEnabled
        Feature.CALLS -> connection.callsEnabled
        Feature.HANDLEBAR -> connection.handlebarControlsEnabled
        Feature.AUTO_CONNECT -> prefs.getBoolean(AUTO_CONNECT, true)
    }

    override fun setEnabled(feature: Feature, on: Boolean) {
        val word = if (on) "on" else "off"
        when (feature) {
            Feature.DIRECTIONS -> {
                prefs.edit().putBoolean("nav_forward", on).apply()
                connection.navigationEnabled = on
                appendLog("Directions on the scooter display: $word")
            }
            Feature.MUSIC -> connection.musicEnabled = on // Logs itself.
            Feature.CALLS -> connection.callsEnabled = on // Logs itself.
            Feature.HANDLEBAR -> {
                connection.handlebarControlsEnabled = on
                appendLog("Handlebar controls: $word")
            }
            Feature.AUTO_CONNECT -> {
                prefs.edit().putBoolean(AUTO_CONNECT, on).apply()
                appendLog("Auto-connect: $word")
            }
        }
        pushFeatures()
        scheduleRender()
    }

    // ================================================================ Host: Experimental (MULTIBRAND-PLAN P1)

    /** The rider's switch, or the QA simulator's session (it never writes the setting). */
    override val experimentalOn: Boolean get() = prefs.getBoolean(EXPERIMENTAL_IQUBE, false) || Sim.active

    /** Off: an experimental brand's link ends; its saved scooters stay (disabled, critic 13). */
    override fun setExperimental(on: Boolean) {
        if (!on && Sim.active) { showSnackbar("The simulator keeps it on", "End simulator") { endSim("rider") }; scheduleRender(); return }
        if (on == experimentalOn) return
        prefs.edit().putBoolean(EXPERIMENTAL_IQUBE, on).apply()
        appendLog("TVS iQube support (Experimental): ${if (on) "on" else "off"}")
        if (!on && current.profile.experimental && (current.phase != LinkPhase.IDLE || current.reconnecting)) {
            userDisconnected = true
            current.disconnect()
        }
        scheduleRender()
    }

    override val iqubeClock: Boolean get() = prefs.getBoolean(IQUBE_CLOCK, true)

    override fun setIqubeClock(on: Boolean) {
        prefs.edit().putBoolean(IQUBE_CLOCK, on).apply()
        iqube?.heartbeatAllowed = on
        appendLog("iQube scooter clock: ${if (on) "on (only when needed)" else "off"}")
        scheduleRender()
    }

    override fun startArrowSweep() {
        if (demoBlocks()) return
        val link = iqube?.takeIf { current === it } ?: run { showSnackbar("Connect the iQube first"); return }
        if (link.sweepRunning) { link.stopArrowSweep(); showSnackbar("Arrow test stopped"); scheduleRender(); return }
        val refusal = link.startArrowSweep()
        showSnackbar(refusal ?: "Arrow test running: note what the display shows")
        scheduleRender()
    }

    override val arrowSweepRunning: Boolean get() = !Demo.active && iqube?.sweepRunning == true

    // ================================================================ Host: diagnostics and data

    private fun appendLog(line: String) = DiagLog.append(line)

    override fun log(line: String) = appendLog(line)

    override fun addLogListener(listener: (String) -> Unit) {
        if (listener in logListeners) return
        val wrapper: () -> Unit = { DiagLog.lines().lastOrNull()?.let(listener) }
        logListeners[listener] = wrapper
        DiagLog.addListener(wrapper)
    }

    override fun removeLogListener(listener: (String) -> Unit) {
        logListeners.remove(listener)?.let(DiagLog::removeListener)
    }

    private fun logHeader(): String =
        "Ruta $versionName · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}\n"

    /** [sensitive] (e.g. a PIN): Android 13+ hides it in the clipboard preview and keyboards keep it out of history. */
    private fun copyText(label: String, text: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        runCatching { getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip) }
    }

    override fun copyLog() {
        copyText("Ruta log", logHeader() + DiagLog.lines().joinToString("\n"))
        if (Build.VERSION.SDK_INT < 33) showSnackbar("Log copied") // Android 13+ confirms on its own.
    }

    /**
     * Shares the recent log as text (newest lines kept under the share limit). The full daily files
     * stay in the app's external files folder (logs/) for `adb pull`.
     */
    override fun shareLogs() {
        val lines = DiagLog.lines()
        val body = StringBuilder()
        for (index in lines.indices.reversed()) {
            val line = lines[index]
            if (body.length + line.length + 1 > SHARE_LIMIT) break
            body.insert(0, line + "\n")
        }
        val folder = DiagLog.logDir?.let { "\nLog files: ${it.absolutePath}\n" }.orEmpty()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Ruta log")
            .putExtra(Intent.EXTRA_TEXT, logHeader() + folder + "\n" + body)
        try { startActivity(Intent.createChooser(send, "Share log")) }
        catch (_: ActivityNotFoundException) { showSnackbar("No app to share with") }
    }

    private fun needsLink(): Boolean {
        if (demoBlocks()) return true
        if (current === adapter && connection.phase == LinkPhase.READY) return false
        showSnackbar("Connect the scooter first")
        return true
    }

    override fun probeScooter() {
        if (needsLink()) return
        connection.probeAllStats()
        showSnackbar("Asking the scooter for all data")
    }

    override fun rawStats(): Map<Int, ByteArray> = if (Demo.active) emptyMap() else connection.rawStats()

    override fun startDisplayTest() {
        if (needsLink()) return
        connection.startDisplayTest()
        showSnackbar("Test route on the scooter for 40 s")
        scheduleRender()
    }

    override fun startRoadNameTest() {
        if (needsLink()) return
        connection.startRoadWidthTest()
        showSnackbar("Road names on the scooter for 20 s")
        scheduleRender()
    }

    override fun resetUnits() {
        if (demoBlocks()) return
        val mac = dataMac ?: active?.mac ?: run { showSnackbar("Add a scooter first"); return }
        connection.resetCalibration(mac)
        showSnackbar("Battery units will be detected again")
    }

    @Suppress("DEPRECATION")
    override fun exportCsv() {
        exportDemo = Demo.active
        val name = (if (exportDemo) "ruta-demo-" else "ruta-") + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".csv"
        try {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/csv").putExtra(Intent.EXTRA_TITLE, name), REQUEST_EXPORT
            )
        } catch (_: ActivityNotFoundException) { showSnackbar("No file picker on this phone") }
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // Demo mode started or ended while the file picker was open: the file name no longer matches.
        if (exportDemo != Demo.active) { showSnackbar("Export cancelled"); return }
        val source = dataStore()
        ui.launch {
            try {
                withContext(io) { source.exportCsv(contentResolver.openOutputStream(uri) ?: error("No output stream")) }
                showSnackbar("Exported")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) {
                appendLog("CSV export failed: ${e.javaClass.simpleName}")
                showSnackbar("Export failed", "Retry") { exportCsv() }
            }
        }
    }

    // ================================================================ demo mode (F-DEMO)

    /** The demo values for this tick, or null when demo mode is off. */
    private fun demoLive(): DemoLive? = if (Demo.active) Demo.live ?: Demo.update() else null

    /** Where history is read from: the demo file in demo mode (opened on first use), else the rider's. Main thread. */
    private fun dataStore(): TelemetryStore =
        if (Demo.active) demoStore ?: TelemetryStore.demo(this).also { demoStore = it } else telemetry

    /** Scooter, Bluetooth and test actions do nothing in demo mode: says so, with the way out. */
    private fun demoBlocks(): Boolean {
        if (!Demo.active) return false
        showSnackbar("Demo mode: no real scooter", "Exit demo") { setDemo(null) }
        return true
    }

    override fun setDemo(scenario: DemoScenario?) {
        when {
            scenario == null -> endDemo()
            Demo.active -> switchDemo(scenario)
            else -> startDemo(scenario)
        }
    }

    /**
     * Demo mode on in [scenario]: Host switches to [Demo.live], the history to a freshly seeded demo
     * file ([restored]: the one this session already seeded, at [seedAt]). Refused while the scooter is
     * linked (a ride, the parked spot and the link would end behind the rider's back).
     */
    private fun startDemo(
        scenario: DemoScenario, seedAt: Long = System.currentTimeMillis(), elapsedMs: Long = 0L,
        restored: Boolean = false, announce: Boolean = true
    ) {
        if (Demo.active) { switchDemo(scenario); return }
        if (!::adapter.isInitialized || !::root.isInitialized) return
        if (Sim.active) {
            appendLog("Demo mode not started: the simulator is on")
            showSnackbar("End the simulator to try the demo", "End") { endSim("rider", reconnect = false) }
            scheduleRender()
            return
        }
        if (current.phase != LinkPhase.IDLE || current.reconnecting) {
            appendLog("Demo mode not started: the scooter is linked")
            showSnackbar("Disconnect the scooter to try the demo", "Disconnect") {
                if (current.phase == LinkPhase.READY) disconnect() else cancelConnect()
            }
            scheduleRender()
            return
        }
        val history = DemoData.history(seedAt, scenario.profile)
        hideKeyboard()
        dismissSheets()
        closeRideDetail()
        val fromOnboarding = onboarding != null
        if (fromOnboarding) { removeOnboarding(animate = true); updateSnackbarOffset() }
        pendingConnect = null
        autoAttempt = false
        demoSeeded = false; demoRidesLoaded = false; demoLastRide = null; demoChargeStart = 0L; demoChargeSavedAt = 0L
        Demo.begin(scenario, history, elapsedMs = elapsedMs)
        appendLog("Demo mode on: ${scenario.label}" + if (restored) " (restored)" else "")
        seedDemoHistory(dataStore(), history, force = !restored)
        if (fromOnboarding) {
            jump = null
            if (tab != Destination.HOME) showTab(Destination.HOME, hideOutgoing = false)
            else if (visible) screens[tab.ordinal]?.let { screenCall(tab.label, "show", Unit) { it.onShow() } }
        }
        updateBackCallback()
        if (announce && !restored) showSnackbar("Demo mode · Tap Demo to switch or exit")
        render()
    }

    /** Another scenario (or the current one again: it starts over). */
    private fun switchDemo(scenario: DemoScenario) {
        val history = Demo.history ?: return
        if (Demo.scenario == DemoScenario.CHARGING) dropDemoCharge()
        if (history.profile != scenario.profile) {
            // Another brand's scenario needs that brand's month (e.g. one pack instead of two).
            val fresh = DemoData.history(System.currentTimeMillis(), scenario.profile)
            demoSeeded = false; demoRidesLoaded = false
            Demo.begin(scenario, fresh)
            seedDemoHistory(dataStore(), fresh, force = true)
        } else Demo.begin(scenario, history)
        appendLog("Demo scenario: ${scenario.label}")
        render()
    }

    /** Back to the real state: the rider's history, scooter and link (reconnecting as on launch); the demo file is deleted. */
    private fun endDemo() {
        if (!Demo.active) return
        val store = demoStore
        demoStore = null
        hideKeyboard()
        dismissSheets()
        closeRideDetail()
        stopDemoState()
        demoSeeded = false; demoRidesLoaded = false; demoLastRide = null; demoChargeStart = 0L; demoChargeSavedAt = 0L
        // After any seeding still queued on the storage thread; queries still in flight then fail quietly.
        ui.launch(io) { runCatching { store?.retire() }; runCatching { TelemetryStore.deleteDemo(this@MainActivity) } }
        appendLog("Demo mode off")
        RideLive.invalidate() // Every screen reloads the rider's own history.
        loadRideData()
        refreshScooters()
        if (saved.isEmpty()) showOnboarding(addOnly = false) // Tried the demo from Welcome: back to it.
        else {
            showSnackbar("Demo ended")
            userDisconnected = false
            autoConnect("Demo ended")
        }
        updateBackCallback()
        render()
    }

    /** Demo state off (the top-bar chips hide through [Demo]'s listeners). */
    private fun stopDemoState() {
        demoSheet?.dismiss()
        demoSheet = null
        Demo.end()
    }

    /** A ride detail from the other history must not stay open (ride ids overlap between the two files). */
    private fun closeRideDetail() {
        val rides = screens[Destination.RIDES.ordinal] ?: return
        if (screenCall("Rides", "back", false) { rides.onBack() }) subPageClosed()
    }

    /** Recreated activity: demo mode carries on (same process) or starts again on the session's history. */
    private fun restoreDemo(state: Bundle) {
        val scenario = DemoScenario.of(state.getString("demo"))
        if (scenario == null) { if (Demo.active) stopDemoState(); return }
        val seedAt = state.getLong("demo_seed_at", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
        val history = Demo.history
        if (Demo.active && history != null && history.seedAt == seedAt) {
            demoSeeded = false
            seedDemoHistory(dataStore(), history, force = false) // Seeds only if the file is empty.
            return
        }
        if (Demo.active) stopDemoState()
        startDemo(scenario, seedAt, state.getLong("demo_elapsed", 0L).coerceAtLeast(0L), restored = true)
    }

    /**
     * MainActivity is exported: another app can start it with the QA extras ([TEST_EXTRAS]). Unless the
     * rider turned on More › Diagnostics › Developer › Allow test intents, they are removed unread
     * (one log line) before [handleDemoIntent] / [handleSimIntent] see the intent, so no other app can
     * switch the active scooter or put text on a display. Ruta's own demo entries (Welcome › Explore
     * demo, Diagnostics › Demo mode) call [setDemo] directly and are not affected.
     */
    private fun gateTestExtras(intent: Intent?) {
        val extras = intent?.extras ?: return
        val present = TEST_EXTRAS.filter { extras.containsKey(it) }
        if (present.isEmpty() || testIntentsAllowed) return
        present.forEach { intent.removeExtra(it) }
        appendLog("Test intent ignored (${present.joinToString(", ")}): More › Diagnostics › Developer › Allow test intents is off")
    }

    override val testIntentsAllowed: Boolean get() = prefs.getBoolean(TEST_INTENTS, false)

    /** Only More › Diagnostics' switch calls this (never an intent). */
    override fun setTestIntents(on: Boolean) {
        if (on == testIntentsAllowed) return
        prefs.edit().putBoolean(TEST_INTENTS, on).apply()
        appendLog("Developer: test intents ${if (on) "allowed" else "off"}")
        scheduleRender()
    }

    /**
     * QA / ADB: `--es demo <scenario|off>` and `--ez demo_seed true` (a string "true" works too).
     * The extras are consumed so a later recreation does not apply them again.
     */
    @Suppress("DEPRECATION") // Bundle.get: the seed flag may arrive as a boolean or a string.
    private fun handleDemoIntent(intent: Intent?) {
        val extras = intent?.extras ?: return
        if (!extras.containsKey(EXTRA_DEMO) && !extras.containsKey(EXTRA_DEMO_SEED)) return
        val value = extras.get(EXTRA_DEMO)?.toString()?.trim()?.take(24)
        val seedExtra = extras.get(EXTRA_DEMO_SEED)
        val reseed = seedExtra == true || seedExtra?.toString()?.trim()?.equals("true", ignoreCase = true) == true
        intent.removeExtra(EXTRA_DEMO)
        intent.removeExtra(EXTRA_DEMO_SEED)
        when {
            value != null && value.equals(DemoScenario.OFF, ignoreCase = true) -> { appendLog("Demo intent: off"); setDemo(null) }
            value != null -> {
                val scenario = DemoScenario.of(value)
                if (scenario == null) {
                    appendLog("Demo intent: unknown scenario \"$value\" (parked, riding, navigating, charging, call, music or off)")
                    return
                }
                appendLog("Demo intent: ${scenario.key}" + if (reseed) ", reseed" else "")
                if (Demo.active) { switchDemo(scenario); if (reseed) reseedDemo() } else startDemo(scenario, announce = false)
            }
            reseed -> if (Demo.active) reseedDemo() else appendLog("Demo intent: demo_seed needs a scenario (--es demo riding)")
        }
    }

    /** A fresh demo month seeded now (the current scenario starts over on it). */
    private fun reseedDemo() {
        val scenario = Demo.scenario ?: return
        val history = DemoData.history(System.currentTimeMillis(), scenario.profile)
        if (scenario == DemoScenario.CHARGING) dropDemoCharge()
        demoSeeded = false; demoRidesLoaded = false
        Demo.begin(scenario, history)
        seedDemoHistory(dataStore(), history, force = true)
    }

    /**
     * Fills the demo file with [history] on the storage thread ([force], or when it is empty), then has
     * every screen reload from it ([RideLive.invalidate]). Live values do not wait for this.
     */
    private fun seedDemoHistory(store: TelemetryStore, history: DemoHistory, force: Boolean) {
        ui.launch {
            val started = SystemClock.uptimeMillis()
            val result = withContext(io) {
                runCatching { if (force || store.rideCount() == 0L) { store.seedDemo(history); true } else false }
            }
            if (store !== demoStore || !Demo.active) return@launch
            result.onFailure {
                appendLog("Demo history could not be prepared: ${it.javaClass.simpleName}")
                showSnackbar("Couldn't prepare the demo history")
                return@launch
            }
            if (result.getOrDefault(false)) {
                appendLog("Demo history: ${history.rides.size} rides, ${history.charges.size} charging sessions (${SystemClock.uptimeMillis() - started} ms)")
            }
            demoSeeded = true
            demoChargeStart = 0L; demoChargeSavedAt = 0L
            RideLive.invalidate()
            loadRideData()
        }
    }

    /**
     * The charging scenario's live session goes into the demo history the way the real detector saves
     * one (every 30 s), so Insights lists it as charging now; removed when the scenario ends.
     */
    private fun saveDemoCharge() {
        val session = Demo.live?.charge ?: return
        val store = demoStore ?: return
        if (!demoSeeded) return
        val now = SystemClock.uptimeMillis()
        val restarted = demoChargeStart != 0L && demoChargeStart != session.start
        if (demoChargeStart != 0L && !restarted && now - demoChargeSavedAt < 30_000L) return
        val previous = demoChargeStart.takeIf { restarted }
        val first = demoChargeStart == 0L || restarted
        demoChargeStart = session.start
        demoChargeSavedAt = now
        ui.launch {
            withContext(io) { runCatching { previous?.let { store.deleteChargeSession(it) }; store.saveChargeSession(session) } }
            if (first && Demo.active) RideLive.invalidate()
        }
    }

    private fun dropDemoCharge() {
        val start = demoChargeStart
        demoChargeStart = 0L; demoChargeSavedAt = 0L
        val store = demoStore ?: return
        if (start == 0L) return
        ui.launch {
            withContext(io) { runCatching { store.deleteChargeSession(start) } }
            if (Demo.active) RideLive.invalidate()
        }
    }

    /**
     * The demo sheet (the "Demo" chip in every top bar): the six scenarios (the current one checked;
     * choosing it again starts it over) and Exit demo.
     */
    override fun showDemoSheet() {
        if (!Demo.active || isFinishing || isDestroyed) return
        if (demoSheet?.isShowing == true) return
        val current = Demo.scenario
        var sheet: BottomSheet? = null
        val content = column()
        content.addView(textView("A simulated scooter and history. Nothing reaches Bluetooth or your rides.", Typography.bodyMedium, Theme.onSurfaceVariant).apply {
            setPadding(dp(Spacing.S), 0, dp(Spacing.S), 0)
        }, params())
        val group = ListGroup(this)
        for (scenario in DemoScenario.entries) {
            val row = ListItem(this, scenario.label, scenario.detail, scenario.icon)
            if (scenario == current) {
                row.setIcon(scenario.icon, filled = true)
                row.setLeadingTone(Tone.PRIMARY)
                row.setTrailing(IconView(this, "check", tint = Theme.primary))
                row.isSelected = true
                row.stateDescription = "Current, tap to start over"
            }
            row.setOnClick {
                row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                sheet?.dismiss()
                setDemo(scenario)
            }
            group.addView(row)
        }
        content.addView(group, params(Spacing.L))
        content.addView(actionButton("Exit demo", ButtonVariant.TONAL, "close", ButtonSize.MEDIUM) {
            sheet?.dismiss()
            setDemo(null)
        }, params(Spacing.XL))
        sheet = showSheet(content, "Demo mode")
        demoSheet = sheet
    }

    // ================================================================ QA simulator (Sim, `--es sim …`)

    /**
     * `sim`, `sim_call`, `sim_music` and `sim_message` extras (see [EXTRA_SIM]). [fresh]: a new launch;
     * without the extras it ends a simulator left over in this process and drops its saved scooter.
     */
    private fun handleSimIntent(intent: Intent?, fresh: Boolean) {
        val extras = intent?.extras
        val keys = listOf(EXTRA_SIM, EXTRA_SIM_CALL, EXTRA_SIM_MUSIC, EXTRA_SIM_MESSAGE)
        if (extras == null || keys.none { extras.containsKey(it) }) {
            if (fresh) { if (Sim.active) endSim("new launch", reconnect = false) else forgetSimScooter() }
            return
        }
        @Suppress("DEPRECATION") fun text(key: String, max: Int) = extras.get(key)?.toString()?.trim()?.take(max)
        val value = text(EXTRA_SIM, 24)
        val call = text(EXTRA_SIM_CALL, 40)
        val music = text(EXTRA_SIM_MUSIC, 80)
        val message = text(EXTRA_SIM_MESSAGE, 80)
        keys.forEach { intent.removeExtra(it) }
        when {
            value == null -> {}
            value.equals("off", ignoreCase = true) -> if (Sim.active) endSim("intent") else appendLog("Sim intent: off (the simulator was not running)")
            else -> SimIqubeVariant.of(value)?.let { startSim(it) }
                ?: appendLog("Sim intent: unknown \"$value\" (${SimIqubeVariant.entries.joinToString(", ") { it.key }} or off)")
        }
        if (call != null || music != null || message != null) simCues(call, music, message)
    }

    /** Starts [variant] (or switches to it). Experimental is on while it runs; the rider's setting is untouched. */
    private fun startSim(variant: SimIqubeVariant) {
        if (Demo.active) {
            appendLog("Simulator not started: demo mode is on (--es demo off first)")
            showSnackbar("Exit demo mode to use the simulator", "Exit demo") { setDemo(null) }
            return
        }
        if (Sim.key == variant.key) { appendLog("Simulator: ${variant.label} is already running"); return }
        if (Sim.active) endSim("switching to ${variant.key}", reconnect = false)
        active?.mac?.takeIf { !Sim.isSimAddress(it) }?.let { simPrevious = it }
        // Its own main-thread handler: the simulated scooter is process-wide and outlives this activity's posts.
        val simHandler = Handler(Looper.getMainLooper())
        val timers = object : IqubeTimers {
            override fun now(): Long = SystemClock.elapsedRealtime()
            override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
                val runnable = Runnable(task)
                simHandler.postDelayed(runnable, delayMs)
                return { simHandler.removeCallbacks(runnable) }
            }
        }
        Sim.start(SimIqube(timers, variant), variant.key)
        appendLog("Simulator on: ${variant.label} (${variant.detail}). Experimental is on for this session; nothing uses Bluetooth")
        pushFeatures()
        val savedSim = saved.firstOrNull { Sim.isSimAddress(it.mac) }
        when {
            onboarding != null || saved.isEmpty() -> {} // Onboarding's Find step lists it (on its next scan: "Scan again").
            savedSim != null -> showSnackbar("Simulator on", "Connect") { connect(savedSim.mac) }
            else -> showSnackbar("Simulator on: add its scooter", "Add") { addScooter() }
        }
        scheduleRender()
    }

    /**
     * Ends the simulator: its link, its stand-in phone cues and its saved scooter go. The scooter
     * active again is as after a normal disconnect: its last-known values come back ([forgetSimScooter]).
     * [reconnect]: it also follows the launch auto-connect rule ([autoConnect]). False when another
     * simulator or the demo replaces it at once, or Ruta is closing / launching (onResume auto-connects then).
     */
    private fun endSim(reason: String, reconnect: Boolean = true) {
        val simLink = iqube?.takeIf { Sim.isSimAddress(it.address) }
        // Reconnecting: its end must not stop RideService (that STOP would end the next link, see
        // releaseForSwitch); onEnded runs below if nothing replaces it.
        var released = false
        if (Sim.active) {
            simLink?.takeIf { it.phase != LinkPhase.IDLE || it.reconnecting }?.let { link ->
                if (reconnect && !isFinishing && current === link) { releaseForSwitch(link); released = true }
                else link.disconnect(showStatus = false)
            }
            Sim.end()
            appendLog("Simulator off ($reason)")
        }
        simCall = null
        simMusic = null
        simSheet?.dismiss()
        simSheet = null
        forgetSimScooter()
        // Its live values (range, odometer, drive state) never show as the next scooter's "last known",
        // and the next session on the same address starts from its own frames.
        simLink?.forgetScooter()
        if (simLink != null && current === simLink && active?.brand != Brand.TVS_IQUBE) {
            current = adapter
            RideInputs.link(current.phase)
            appendLog("Link: ${adapter.profile.brand.displayName}")
        }
        // R3: the restored scooter follows the normal auto-connect rule (setting, Bluetooth, bond/PIN).
        if (reconnect && !isFinishing) autoConnect("simulator ended")
        if (released && current.phase == LinkPhase.IDLE && !current.reconnecting) onEnded(linkLost = false)
        scheduleRender()
    }

    /** The simulated scooter never stays in the rider's list; the scooter active before it is active again. */
    private fun forgetSimScooter() {
        val sim = saved.firstOrNull { Sim.isSimAddress(it.mac) }
        if (sim != null) {
            runCatching { Scooters.forget(this, sim.mac) }
            simPrevious?.let { previous -> runCatching { Scooters.setActive(this, previous) } }
            appendLog("Simulated scooter removed from the saved list")
        }
        simPrevious = null
        reloadSaved()
        if (Sim.isSimAddress(dataMac) || Sim.isSimAddress(prefs.getString(DATA_MAC, null))) {
            analytics.clear(); vehicleState = null; tcu = null; lastReadingAt = 0
            // R2: the scooter active again owns the history's readings, as before the simulator ran:
            // its last-known values come back from the store, like after a normal disconnect or a launch.
            dataMac = active?.mac?.takeUnless { Sim.isSimAddress(it) }
            dataMac?.let { prefs.edit().putString(DATA_MAC, it).apply() } ?: prefs.edit().remove(DATA_MAC).apply()
            RideInputs.vehicle(null)
            // New rows (a ride recorded before the next connect) are the active scooter's again.
            telemetry.useScooter(null)
            loadLastKnown()
        }
    }

    /** Stand-ins for the phone (`sim_call`, `sim_music`, `sim_message`): into the same display path as PhoneBridge. Names are never logged. */
    private fun simCues(call: String?, music: String?, message: String?) {
        if (!Sim.active) { appendLog("Sim cues ignored: the simulator is off (--es sim iqube first)"); return }
        fun off(value: String) = value.isEmpty() || value.equals("off", ignoreCase = true)
        call?.let {
            simCall = if (off(it)) null else CallState(CallPhase.RINGING, name = it, startedAt = SystemClock.elapsedRealtime())
            appendLog(if (simCall == null) "Sim cue: call ended" else "Sim cue: incoming call")
        }
        music?.let {
            simMusic = if (off(it)) null else it.split(" - ", limit = 2).let { parts ->
                MusicCue(parts[0].trim(), parts.getOrNull(1)?.trim(), playing = true, volumePercent = null, progress = null)
            }
            appendLog(if (simMusic == null) "Sim cue: music stopped" else "Sim cue: music playing")
        }
        feedCluster()
        message?.takeIf { it.isNotBlank() }?.let {
            // The same sender-only rule as PhoneBridge's notices: a number or a summary becomes "New message".
            val app = MessageAlerts.fit(it.substringBefore(':', "SMS")).ifEmpty { "SMS" }
            val sender = MessageAlerts.sender(it.substringAfter(':'), null, group = false, app = app)
            appendLog("Sim cue: message ($app)")
            if (!Alerts.enabled(this, AlertKind.MESSAGE_SENDER)) appendLog("Sim cue: turn on More › Alerts › Show who messaged to send the card")
            // Only ever to the simulated scooter: a real iQube never gets an intent's text.
            val link = iqube?.takeIf { current === it && Sim.owns(it.address) }
            if (link?.phase != LinkPhase.READY) appendLog("Sim cue: connect the simulated scooter first")
            else onIqubeMessage(MessageNotice(app, sender))
        }
        scheduleRender()
    }

    /** The "Sim" chip: what the simulated scooter is doing and shows, and a way out. */
    private fun showSimSheet() {
        if (!Sim.active || isFinishing || isDestroyed) return
        if (simSheet?.isShowing == true) return
        val peripheral = Sim.peripheral ?: return
        val variant = SimIqubeVariant.of(Sim.key)
        var sheet: BottomSheet? = null
        val content = column()
        content.addView(textView("${variant?.detail ?: "Simulated scooter"}. Ruta's real link runs against it; nothing reaches Bluetooth or a real scooter.",
            Typography.bodyMedium, Theme.onSurfaceVariant).apply { setPadding(dp(Spacing.S), 0, dp(Spacing.S), 0) }, params())
        val group = ListGroup(this)
        group.addView(ListItem(this, variant?.label ?: "Scooter", peripheral.summary, "electric_moped"))
        (peripheral as? SimIqube)?.display?.let { shown ->
            val lines = listOfNotNull(shown.clock?.let { "Clock $it" }, shown.call?.let { "Call: $it" }, shown.message?.let { "Card: $it" }, shown.music?.let { "Music: $it" })
            group.addView(ListItem(this, "Its display", lines.joinToString(" · ").ifEmpty { "Nothing yet" }, "speed"))
        }
        group.addView(ListItem(this, "Frames it received", "More › Diagnostics › Simulator", "bug_report"))
        content.addView(group, params(Spacing.L))
        content.addView(actionButton("End simulator", ButtonVariant.TONAL, "close", ButtonSize.MEDIUM) {
            sheet?.dismiss()
            endSim("rider")
        }, params(Spacing.XL))
        sheet = showSheet(content, "Simulator")
        simSheet = sheet
    }

    // ================================================================ rendering

    private fun scheduleRender() {
        if (renderPosted) return
        renderPosted = true
        handler.post(renderTask)
    }

    private fun tick() {
        // Ride tracking samples the link phase; feed it even while Ruta is in the background.
        RideInputs.link(current.phase)
        if (current.phase == LinkPhase.READY) RideInputs.range(scooterRangeKm())
        if (Demo.active) { Demo.update(); saveDemoCharge() }
        if (!visible) return
        render()
    }

    private fun render() {
        // Stopped: no view work (and no spring frames) in the background; onStart renders again.
        if (!visible || !::current.isInitialized || !::root.isInitialized) return
        val now = System.currentTimeMillis()
        // A small dot on Navigate while a route is active and another tab is in front.
        val routing = if (Demo.active) Demo.live?.nav != null else NavBridge.cue != null
        nav.setBadge(Destination.NAVIGATE.ordinal, if (routing && tab != Destination.NAVIGATE) 0 else null)
        foreground()?.let { (name, screen) -> screenCall(name, "render", Unit) { screen.render(now) } }
    }

    private fun hideKeyboard() {
        currentFocus?.clearFocus()
        window.insetsController?.hide(WindowInsets.Type.ime())
    }
}
