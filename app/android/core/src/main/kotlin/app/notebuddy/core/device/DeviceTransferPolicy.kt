package app.notebuddy.core.device

/** Private-hotspot sockets need an explicit Network binding, which non-bypassable VPNs reject. */
internal fun shouldUseDeviceHotspot(hotspotCapable: Boolean, vpnActive: Boolean): Boolean =
    hotspotCapable && !vpnActive
