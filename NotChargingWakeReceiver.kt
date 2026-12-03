package dev.codesurgen.ruta

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Fires around the configured "Not charging alert" start time to make sure [RideService] is
 * running even if Ruta has not been opened yet that day.
 */
class NotChargingWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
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
}
