package dev.codesurgen.ruta

import android.content.Context

/** [VehicleEvents] plus the raw Hero types that screens not yet moved to [VehicleStatus] still read. */
interface HeroVidaEvents : VehicleEvents {
    /** Raw 0x0105 vehicle state, before [VehicleEvents.telemetry] gets it as [TelemetryEvent.Status]. */
    fun heroVehicle(state: VehicleState) {}
    /** Raw 0x0101 TCU info, before [VehicleEvents.telemetry] gets it as [TelemetryEvent.Info]. */
    fun heroInfo(info: TcuInfo) {}
}

/**
 * Hero Vida behind [VehicleAdapter] (strangler, MULTIBRAND-PLAN §3.7): builds today's
 * [ScooterConnection] and passes its callbacks straight through, synchronously and in the same
 * order, so frames, timings and the UI stay exactly as before. Hero-only members (feeds, tests,
 * probes, unit reset) are reached through [connection] until they move behind the interface.
 */
class HeroVidaAdapter(private val context: Context, private val events: HeroVidaEvents) : VehicleAdapter {
    val connection = ScooterConnection(
        context,
        status = events::status,
        log = events::log,
        received = { events.telemetry(TelemetryEvent.Battery(it)) },
        vehicle = { events.heroVehicle(it); events.telemetry(TelemetryEvent.Status(it.toStatus())) },
        info = { events.heroInfo(it); events.telemetry(TelemetryEvent.Info(it.toScooterInfo())) },
        connected = events::connected,
        ended = events::ended
    )

    override val profile: BrandProfile get() = HeroVidaProfile
    override val phase: LinkPhase get() = connection.phase
    override val reconnecting: Boolean get() = connection.reconnecting
    override var address: String? = null; private set

    /**
     * ScooterConnection follows PhoneBridge and NavBridge itself, so the cue calls change nothing
     * yet (P2 moves the Hero encoders behind [ClusterCodec]); [ClusterSink.feed] reports its state.
     */
    override val cluster: ClusterSink = object : ClusterSink {
        override fun phone(cue: PhoneCue) {}
        override fun nav(cue: NavCue?) {}
        override fun call(cue: CallCue?) {}
        override fun music(cue: MusicCue?) {}
        override fun message(cue: MessageCue?) {}
        override fun feed(channel: ClusterChannel): ClusterFeed = when (channel) {
            ClusterChannel.CALL -> connection.callFeed()
            // Sender alerts ride on the music line.
            ClusterChannel.MUSIC, ClusterChannel.MESSAGE -> connection.musicFeed()
            ClusterChannel.NAV -> navFeed()
        }
    }

    private fun navFeed(): ClusterFeed = when (connection.navigationDisplay()) {
        NavDisplay.UNAVAILABLE -> ClusterFeed.UNAVAILABLE
        NavDisplay.SHOWING -> ClusterFeed.SHOWING
        NavDisplay.REJECTED -> ClusterFeed.REJECTED
        NavDisplay.PREPARING -> when {
            !connection.navigationEnabled -> ClusterFeed.OFF
            connection.navigationSending -> ClusterFeed.SENDING
            else -> ClusterFeed.IDLE
        }
    }

    /**
     * Hero reads the saved PIN itself in its bond step; [pin] is not used. A saved scooter of another
     * brand is refused (logged, link ended) so Hero frames and bonding never reach it; an unsaved MAC
     * is a Hero Vida, as before.
     */
    override fun connect(mac: String, pin: String?) {
        val brand = Scooters.find(context, mac)?.brand ?: Brand.HERO_VIDA
        if (!adapterDrives(profile, brand)) {
            events.log("Not connecting: ${brand.displayName} is not a Hero Vida")
            events.ended(linkLost = false)
            return
        }
        address = mac
        connection.connect(mac)
    }

    override fun disconnect(showStatus: Boolean) = connection.disconnect(showStatus)

    override fun refresh() = connection.refresh()

    /** Each setter runs (and logs) only on a change. Message alerts are a separate setting (More › Alerts). */
    override fun setFeatures(nav: Boolean, music: Boolean, calls: Boolean, messages: Boolean, handlebar: Boolean) {
        if (connection.navigationEnabled != nav) connection.navigationEnabled = nav
        if (connection.musicEnabled != music) connection.musicEnabled = music
        if (connection.callsEnabled != calls) connection.callsEnabled = calls
        if (connection.handlebarControlsEnabled != handlebar) connection.handlebarControlsEnabled = handlebar
    }
}
