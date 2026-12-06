package dev.codesurgen.ruta

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.Calendar

/*
 * Rider alerts (2.2 F-RANGE, F-CHARGE, F-PARK switches). Notifications go to their own channel
 * "Ride alerts" (IMPORTANCE_DEFAULT: sound, no pop-up), separate from the quiet "Scooter connection"
 * channel of RideService. Every alert is also handed to [Alerts.inApp] (MainActivity shows it as a
 * snackbar while Ruta is visible), which is how alerts still reach the rider when notifications are
 * off. Nothing is posted while the demo runs. Wording: [AlertText] (Range.kt, host-tested).
 */

/**
 * The rider alerts and features with a switch in More › Alerts. [MESSAGE_SENDER] ("Show who
 * messaged", [MessageAlerter]) posts no notification: it writes the sender to the scooter display.
 */
enum class AlertKind { RANGE, CHARGE_TARGET, CHARGE_STOPPED, NOT_CHARGING, PARKING, MESSAGE_SENDER }

/**
 * Whether alerts reach the notification shade: [ON]; [ASK] = the notification permission can be
 * requested (dialog); [SETTINGS] = turned off in Android settings (app, channel, or the permission
 * is blocked) — only the settings page can turn it back on.
 */
enum class AlertAccess { ON, ASK, SETTINGS }

object Alerts {
    /** Notification channel id of "Ride alerts". */
    const val CHANNEL = "ride_alerts"
    /** Silent high-priority channel for "Not charging alert" (audio comes from the user's ringtone). */
    const val NOT_CHARGING_CHANNEL = "not_charging_alerts"
    /** Action on MainActivity's PendingIntent when opened from the not-charging alert notification. */
    const val ACTION_OPEN_FROM_NOT_CHARGING = "dev.codesurgen.ruta.OPEN_NOT_CHARGING"
    /** The charge targets More offers ("Notify at" 80 / 90 / 100 %). */
    val TARGETS = listOf(80, 90, 100)
    const val DEFAULT_TARGET = 80

    private const val PREFS = "companion"
    private const val KEY_TARGET = "alert_charge_target"
    private const val KEY_NOT_CHARGING_START = "alert_not_charging_start_min"
    private const val KEY_NOT_CHARGING_END = "alert_not_charging_end_min"
    private const val KEY_NOT_CHARGING_IGNORE_UNTIL = "alert_not_charging_ignore_until"
    /** MainActivity's "blocked_<group>" flag for the notification permission (set when Android stops asking). */
    private const val KEY_BLOCKED = "blocked_notifications"
    /** One notification per kind: a newer one of the same kind replaces it. */
    private const val ID_RANGE = 7101
    private const val ID_CHARGE = 7102
    private const val ID_STOPPED = 7103
    private const val ID_NOT_CHARGING = 7104
    private const val ID_NOT_CHARGING_WAKE = 7105
    private const val RING_DURATION_MS = 60_000L
    const val THIRTY_MINUTES_MS = 1_800_000L

    /**
     * In-app echo of every alert (one short line). MainActivity sets it and shows a snackbar while
     * Ruta is visible; called on the main thread.
     */
    @Volatile var inApp: ((String) -> Unit)? = null
    @Volatile var isRingingNotCharging = false; private set
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeRingtone: Ringtone? = null
    private val autoStopRing = Runnable { stopNotChargingRing(null) }

    // ------------------------------------------------------------------ settings

    /** The switch for [kind]. Defaults: range warning, charge alert and parking on; charging stopped, not charging alert and show who messaged off. */
    fun enabled(context: Context, kind: AlertKind): Boolean =
        prefs(context).getBoolean(
            key(kind),
            kind != AlertKind.CHARGE_STOPPED && kind != AlertKind.NOT_CHARGING && kind != AlertKind.MESSAGE_SENDER
        )

    fun setEnabled(context: Context, kind: AlertKind, on: Boolean) {
        prefs(context).edit().putBoolean(key(kind), on).apply()
        if (kind == AlertKind.NOT_CHARGING) {
            clearNotChargingIgnore(context)
            scheduleNotChargingWake(context)
            if (!on) stopNotChargingRing(context)
        }
        DiagLog.append("Alerts: ${label(kind)} ${if (on) "on" else "off"}")
    }

    /** Start time of "Not charging alert" in minutes since midnight (default 22:00). */
    fun notChargingStartMinutes(context: Context): Int =
        NightWindow.clampMinute(prefs(context).getInt(KEY_NOT_CHARGING_START, NightWindow.DEFAULT_START_MINUTE))

    fun setNotChargingStartMinutes(context: Context, minutes: Int) {
        val clamped = NightWindow.clampMinute(minutes)
        prefs(context).edit().putInt(KEY_NOT_CHARGING_START, clamped).apply()
        clearNotChargingIgnore(context)
        scheduleNotChargingWake(context)
        DiagLog.append("Alerts: not charging start ${clamped / 60}:${"%02d".format(clamped % 60)}")
    }

    /** End time of "Not charging alert" in minutes since midnight (default 06:00). */
    fun notChargingEndMinutes(context: Context): Int =
        NightWindow.clampMinute(prefs(context).getInt(KEY_NOT_CHARGING_END, NightWindow.DEFAULT_END_MINUTE))

    fun setNotChargingEndMinutes(context: Context, minutes: Int) {
        val clamped = NightWindow.clampMinute(minutes)
        prefs(context).edit().putInt(KEY_NOT_CHARGING_END, clamped).apply()
        clearNotChargingIgnore(context)
        scheduleNotChargingWake(context)
        DiagLog.append("Alerts: not charging end ${clamped / 60}:${"%02d".format(clamped % 60)}")
    }

    /** Schedules an inexact Doze-friendly wake alarm 5 min before the start time (no special permission). */
    fun scheduleNotChargingWake(context: Context) {
        val app = context.applicationContext
        val alarm = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            app, ID_NOT_CHARGING_WAKE,
            Intent(app, NotChargingWakeReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        if (!enabled(app, AlertKind.NOT_CHARGING)) {
            runCatching { alarm.cancel(pi) }
            return
        }
        val wakeMin = NightWindow.clampMinute(notChargingStartMinutes(app) - 5)
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, wakeMin / 60)
            set(Calendar.MINUTE, wakeMin % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        runCatching { alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi) }
    }

    /** Fallback notification if Android blocks background FGS start when Ruta wasn't opened beforehand. */
    fun notifyMonitorPrompt(context: Context) {
        val app = context.applicationContext
        if (!allowed(app, AlertKind.NOT_CHARGING) || access(app) != AlertAccess.ON) return
        val msg = AlertMessage("Not charging alert ready", "Tap to start background monitoring for your scooter", "Not charging alert ready")
        post(app, ID_NOT_CHARGING_WAKE, msg)
    }

    /** Epoch ms until which "Not charging alert" is ignored (0 = active). */
    fun notChargingIgnoreUntil(context: Context): Long =
        prefs(context).getLong(KEY_NOT_CHARGING_IGNORE_UNTIL, 0L)

    fun clearNotChargingIgnore(context: Context) {
        prefs(context).edit().remove(KEY_NOT_CHARGING_IGNORE_UNTIL).apply()
    }

    /** Stops ringing, dismisses the notification, and snoozes "Not charging alert" for 30 minutes. */
    fun ignoreNotChargingFor30Min(context: Context, nowMs: Long = System.currentTimeMillis()) {
        stopNotChargingRing(context)
        prefs(context).edit().putLong(KEY_NOT_CHARGING_IGNORE_UNTIL, nowMs + THIRTY_MINUTES_MS).apply()
        DiagLog.append("Alerts: not charging snoozed for 30 min")
    }

    /** Stops ringing, dismisses the notification, and ignores "Not charging alert" until this window ends. */
    fun ignoreNotChargingForToday(context: Context, nowMs: Long = System.currentTimeMillis()) {
        stopNotChargingRing(context)
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val secondOfMinute = cal.get(Calendar.SECOND)
        val until = NightWindow.ignoreTodayUntilMs(
            nowMs, minuteOfDay, secondOfMinute,
            notChargingStartMinutes(context), notChargingEndMinutes(context)
        )
        if (until > nowMs) prefs(context).edit().putLong(KEY_NOT_CHARGING_IGNORE_UNTIL, until).apply()
        DiagLog.append("Alerts: not charging ignored for today")
    }

    /** The charge alert's target: 80, 90 or 100 (default 80). */
    fun chargeTarget(context: Context): Int = snap(prefs(context).getInt(KEY_TARGET, DEFAULT_TARGET))

    /** Stores [percent] as the nearest of [TARGETS]. */
    fun setChargeTarget(context: Context, percent: Int) {
        val target = snap(percent)
        prefs(context).edit().putInt(KEY_TARGET, target).apply()
        DiagLog.append("Alerts: charge target $target %")
    }

    // ------------------------------------------------------------------ alerts

    /**
     * "Short by 4 km — charge before you arrive" / "Range is tight · 3 km spare" for a TIGHT or SHORT
     * [verdict] (OK posts nothing). The caller decides when (RangeTrip: once per trip, again only when
     * it worsens to SHORT). Needs the range warning switch.
     */
    fun rangeWarning(context: Context, verdict: RangeVerdict) {
        if (verdict.level == RangeLevel.OK || !allowed(context, AlertKind.RANGE)) return
        val short = verdict.level == RangeLevel.SHORT
        val whole = if (short) verdict.shortWholeKm else verdict.spareWholeKm
        post(context, ID_RANGE, AlertText.range(short, whole, verdict.remainingKm, verdict.rangeKm, verdict.estimated))
    }

    /** "Charged to 80 % · range 90 km est." ([percent] ≥ 100: "Fully charged"). Needs the charge alert switch. */
    fun chargeReached(context: Context, percent: Int, rangeKm: Double?, estimated: Boolean = true) {
        if (!allowed(context, AlertKind.CHARGE_TARGET)) return
        post(context, ID_CHARGE, AlertText.chargeReached(percent, rangeKm, estimated))
    }

    /** "Charging stopped at 63 %". Needs the charging stopped switch. */
    fun chargeStopped(context: Context, percent: Int) {
        if (!allowed(context, AlertKind.CHARGE_STOPPED)) return
        post(context, ID_STOPPED, AlertText.chargeStopped(percent))
    }

    /**
     * Rings the user's default ringtone and posts a high-priority notification with a "Stop ring"
     * action when the scooter is not charging during the configured night window at <= 90 %.
     */
    fun notCharging(context: Context, percent: Int) {
        if (!allowed(context, AlertKind.NOT_CHARGING)) return
        val app = context.applicationContext
        val message = AlertText.notCharging(percent)
        Ui.run {
            startRingtone(app)
            if (!Demo.active) inApp?.invoke(message.line)
        }
        val canPost = canPostNotCharging(app)
        if (!canPost) {
            DiagLog.append("Alert (ringing, notifications off): ${message.line}")
            return
        }
        DiagLog.append("Alert (ringing): ${message.line}")
        runCatching {
            val manager = manager(app) ?: return
            notChargingChannel(manager)
            manager.notify(ID_NOT_CHARGING, buildNotCharging(app, message))
        }.onFailure { DiagLog.append("Not charging alert notification failed: ${it.javaClass.simpleName}") }
    }

    /** Stops the active night not-charging ringtone and optionally dismisses its notification. */
    fun stopNotChargingRing(context: Context? = null) {
        val app = context?.applicationContext
        Ui.run {
            mainHandler.removeCallbacks(autoStopRing)
            runCatching { activeRingtone?.stop() }
            activeRingtone = null
            isRingingNotCharging = false
        }
        if (app != null) runCatching { manager(app)?.cancel(ID_NOT_CHARGING) }
    }

    /** Removes [kind]'s posted notification, if any (e.g. "Charging stopped" once charging resumes). */
    fun clear(context: Context, kind: AlertKind) {
        if (kind == AlertKind.NOT_CHARGING) { stopNotChargingRing(context); return }
        val id = when (kind) {
            AlertKind.RANGE -> ID_RANGE
            AlertKind.CHARGE_TARGET -> ID_CHARGE
            AlertKind.CHARGE_STOPPED -> ID_STOPPED
            AlertKind.NOT_CHARGING, AlertKind.PARKING, AlertKind.MESSAGE_SENDER -> return
        }
        runCatching { manager(context)?.cancel(id) }
    }

    // ------------------------------------------------------------------ notification access

    /** See [AlertAccess]. Cheap (no I/O beyond in-memory preferences); fine to call from render. */
    fun access(context: Context): AlertAccess {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return if (prefs(app).getBoolean(KEY_BLOCKED, false)) AlertAccess.SETTINGS else AlertAccess.ASK
        }
        val manager = manager(app) ?: return AlertAccess.SETTINGS
        if (!manager.areNotificationsEnabled()) return AlertAccess.SETTINGS
        val channel = runCatching { manager.getNotificationChannel(CHANNEL) }.getOrNull()
        return if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) AlertAccess.SETTINGS else AlertAccess.ON
    }

    /** The settings page that turns alerts back on: the "Ride alerts" channel when only it is off, else the app's notifications. */
    fun settingsIntent(context: Context): Intent {
        val app = context.applicationContext
        val manager = manager(app)
        val channelOff = manager != null && manager.areNotificationsEnabled() &&
            runCatching { manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE }.getOrDefault(false)
        return if (channelOff) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL)
        else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
    }

    // ------------------------------------------------------------------ internals

    private fun allowed(context: Context, kind: AlertKind): Boolean = !Demo.active && enabled(context, kind)

    private fun post(context: Context, id: Int, message: AlertMessage) {
        val app = context.applicationContext
        Ui.run { if (!Demo.active) inApp?.invoke(message.line) }
        val access = access(app)
        if (access != AlertAccess.ON) { DiagLog.append("Alert (notifications off, in-app only): ${message.line}"); return }
        DiagLog.append("Alert: ${message.line}")
        runCatching {
            val manager = manager(app) ?: return
            channel(manager)
            manager.notify(id, build(app, id, message))
        }.onFailure { DiagLog.append("Alert not posted: ${it.javaClass.simpleName}") }
    }

    private fun build(app: Context, id: Int, message: AlertMessage): Notification {
        val open = PendingIntent.getActivity(
            app, id, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(app, CHANNEL)
            .setSmallIcon(drawable(app, "ic_notification").takeIf { it != 0 } ?: android.R.drawable.stat_sys_warning)
            .setContentTitle(message.title)
            .apply { message.text?.let { setContentText(it) } }
            .setContentIntent(open)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC) // Charge and route distance only: fine on the lock screen.
            .apply { if (Build.VERSION.SDK_INT >= 31) runCatching { setColor(app.getColor(android.R.color.system_accent1_300)) } }
            .build()
    }

    /** Registers "Ride alerts" and "Not charging alert" channels before the first alert (RideService start). */
    fun ensureChannel(context: Context) {
        runCatching {
            val mgr = manager(context) ?: return
            channel(mgr)
            notChargingChannel(mgr)
        }
    }

    /** Creates "Ride alerts" once (Android keeps the user's changes to an existing channel). */
    private fun channel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Ride alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Range on a Maps route, charge target reached, charging stopped"
        })
    }

    /** Silent high-importance channel so the alert shows clearly while the phone's ringtone plays. */
    private fun notChargingChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(NOT_CHARGING_CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(NOT_CHARGING_CHANNEL, "Not charging alert", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Alerts at night when charging stops or is disconnected below 90 %"
            setSound(null, null)
            enableVibration(true)
        })
    }

    private fun canPostNotCharging(app: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val manager = manager(app) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = runCatching { manager.getNotificationChannel(NOT_CHARGING_CHANNEL) }.getOrNull()
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun startRingtone(app: Context) {
        mainHandler.removeCallbacks(autoStopRing)
        runCatching { activeRingtone?.stop() }
        activeRingtone = null
        val candidates = listOfNotNull(
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull(),
            runCatching { RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_RINGTONE) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }.getOrNull()
        ).distinct()
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        for (uri in candidates) {
            val ringtone = runCatching { RingtoneManager.getRingtone(app, uri) }.getOrNull() ?: continue
            val started = runCatching {
                ringtone.audioAttributes = attrs
                runCatching { ringtone.isLooping = true }
                ringtone.play()
                true
            }.getOrElse {
                DiagLog.append("Not charging ringtone failed (${it.javaClass.simpleName})")
                false
            }
            if (started) {
                activeRingtone = ringtone
                isRingingNotCharging = true
                mainHandler.postDelayed(autoStopRing, RING_DURATION_MS)
                return
            }
        }
        isRingingNotCharging = false
        DiagLog.append("Not charging ringtone unavailable")
    }

    private fun buildNotCharging(app: Context, message: AlertMessage): Notification {
        val open = PendingIntent.getActivity(
            app, ID_NOT_CHARGING,
            Intent(app, MainActivity::class.java).setAction(ACTION_OPEN_FROM_NOT_CHARGING).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getBroadcast(
            app, ID_NOT_CHARGING + 1,
            Intent(app, NotChargingWakeReceiver::class.java).setAction(NotChargingWakeReceiver.ACTION_STOP_RING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val after30Min = PendingIntent.getBroadcast(
            app, ID_NOT_CHARGING + 2,
            Intent(app, NotChargingWakeReceiver::class.java).setAction(NotChargingWakeReceiver.ACTION_IGNORE_30M),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notToday = PendingIntent.getBroadcast(
            app, ID_NOT_CHARGING + 3,
            Intent(app, NotChargingWakeReceiver::class.java).setAction(NotChargingWakeReceiver.ACTION_IGNORE_TODAY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val okIcon = drawable(app, "ic_check").takeIf { it != 0 }?.let { Icon.createWithResource(app, it) }
        val timerIcon = drawable(app, "ic_timer").takeIf { it != 0 }?.let { Icon.createWithResource(app, it) }
        val todayIcon = drawable(app, "ic_close").takeIf { it != 0 }?.let { Icon.createWithResource(app, it) }
        return Notification.Builder(app, NOT_CHARGING_CHANNEL)
            .setSmallIcon(drawable(app, "ic_notification").takeIf { it != 0 } ?: android.R.drawable.stat_sys_warning)
            .setContentTitle(message.title)
            .apply { message.text?.let { setContentText(it) } }
            .setContentIntent(open)
            .setDeleteIntent(stop)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .apply { if (Build.VERSION.SDK_INT >= 31) runCatching { setColor(app.getColor(android.R.color.system_accent1_300)) } }
            .addAction(Notification.Action.Builder(okIcon, "OK", stop).build())
            .addAction(Notification.Action.Builder(timerIcon, "After 30 min", after30Min).build())
            .addAction(Notification.Action.Builder(todayIcon, "Not today", notToday).build())
            .build()
    }

    private fun manager(context: Context): NotificationManager? =
        context.applicationContext.getSystemService(NotificationManager::class.java)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(kind: AlertKind): String = when (kind) {
        AlertKind.RANGE -> "alert_range"
        AlertKind.CHARGE_TARGET -> "alert_charge_target_on"
        AlertKind.CHARGE_STOPPED -> "alert_charge_stopped"
        AlertKind.NOT_CHARGING -> "alert_not_charging"
        AlertKind.PARKING -> "alert_parking"
        AlertKind.MESSAGE_SENDER -> "alert_message_sender"
    }

    private fun label(kind: AlertKind): String = when (kind) {
        AlertKind.RANGE -> "range warning"
        AlertKind.CHARGE_TARGET -> "charge alert"
        AlertKind.CHARGE_STOPPED -> "charging stopped"
        AlertKind.NOT_CHARGING -> "not charging alert"
        AlertKind.PARKING -> "remember where I park"
        AlertKind.MESSAGE_SENDER -> "show who messaged"
    }

    private fun snap(percent: Int): Int = TARGETS.minByOrNull { kotlin.math.abs(it - percent) } ?: DEFAULT_TARGET

    /** A res/drawable by name (no R class); 0 when absent. */
    @SuppressLint("DiscouragedApi")
    private fun drawable(app: Context, name: String): Int = app.resources.getIdentifier(name, "drawable", app.packageName)
}
