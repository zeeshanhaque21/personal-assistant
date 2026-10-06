package app.notebuddy.core.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTransferPolicyTest {
    @Test fun vpnUsesExistingSharedNetworkTransportRatherThanBindingOutsideVpn() {
        assertFalse(shouldUseDeviceHotspot(hotspotCapable = true, vpnActive = true))
    }

    @Test fun ordinaryHotspotTransfersRemainUnchanged() {
        assertTrue(shouldUseDeviceHotspot(hotspotCapable = true, vpnActive = false))
    }

    @Test fun olderDevicesAlwaysUseSharedNetworkTransport() {
        assertFalse(shouldUseDeviceHotspot(hotspotCapable = false, vpnActive = false))
        assertFalse(shouldUseDeviceHotspot(hotspotCapable = false, vpnActive = true))
    }
}
