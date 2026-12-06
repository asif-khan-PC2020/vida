package dev.codesurgen.ruta

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles the scheduled pre-window wake alarm and the "Not charging alert" notification
 * actions ("Ignore for 1 hour", "Ignore for today", dismiss/stop) reliably in the background.
 */
class NotChargingWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_STOP_RING -> {
                Alerts.stopNotChargingRing(context)
                return
            }
            ACTION_IGNORE_1H -> {
                Alerts.ignoreNotChargingForOneHour(context)
                if (RideService.running) {
                    runCatching { context.startService(Intent(context, RideService::class.java).setAction(RideService.ACTION_RESET_NOT_CHARGING)) }
                }
                return
            }
            ACTION_IGNORE_TODAY -> {
                Alerts.ignoreNotChargingForToday(context)
                if (RideService.running) {
                    runCatching { context.startService(Intent(context, RideService::class.java).setAction(RideService.ACTION_RESET_NOT_CHARGING)) }
                }
                return
            }
        }
        if (!Alerts.enabled(context, AlertKind.NOT_CHARGING) || Demo.active || Sim.active) return
        Alerts.scheduleNotChargingWake(context)
        if (RideService.running) {
            runCatching {
                context.startService(Intent(context, RideService::class.java).setAction(RideService.ACTION_HANDOFF_BACKGROUND))
            }
            return
        }
        try {
            context.startForegroundService(Intent(context, RideService::class.java).setAction(RideService.ACTION_HANDOFF_BACKGROUND))
        } catch (_: Exception) {
            Alerts.notifyMonitorPrompt(context)
        }
    }

    companion object {
        const val ACTION_STOP_RING = "dev.codesurgen.ruta.NOT_CHARGING_STOP_RING"
        const val ACTION_IGNORE_1H = "dev.codesurgen.ruta.NOT_CHARGING_IGNORE_1H"
        const val ACTION_IGNORE_TODAY = "dev.codesurgen.ruta.NOT_CHARGING_IGNORE_TODAY"
    }
}
