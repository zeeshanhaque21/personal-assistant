package app.notebuddy.core.device

import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.os.ParcelUuid
import java.util.UUID

/** UUIDs and constants from docs/PHONE_LINK_PROTOCOL.md (v1). */
object BleProtocol {
    val SERVICE: UUID = UUID.fromString("7b3e0001-8c4a-4e0f-9d7a-2f1c5a6b9e10")
    val INFO: UUID = UUID.fromString("7b3e0002-8c4a-4e0f-9d7a-2f1c5a6b9e10")
    val STATUS: UUID = UUID.fromString("7b3e0003-8c4a-4e0f-9d7a-2f1c5a6b9e10")
    val COMMAND: UUID = UUID.fromString("7b3e0004-8c4a-4e0f-9d7a-2f1c5a6b9e10")
    val RESPONSE: UUID = UUID.fromString("7b3e0005-8c4a-4e0f-9d7a-2f1c5a6b9e10")

    /** Manufacturer-data company id in the advertising packet. */
    const val COMPANY_ID = 0xFFFF
    const val PROTOCOL_VERSION = 1

    const val FLAG_PENDING = 0x01
    const val FLAG_RECORDING = 0x02
    const val FLAG_WIFI_UP = 0x04
    const val FLAG_PAIRING = 0x08

    const val NAME_PREFIX = "NoteBuddy-"
    const val REQUEST_MTU = 247
    const val COMMAND_TIMEOUT_MS = 20_000L

    /**
     * Scan filter for Note Buddy adverts. Filters on the manufacturer data (company id plus the protocol
     * version byte), not the 128-bit service UUID: on the Galaxy Note 10+ (Android 12) a service UUID
     * filter never matched although the UUID is in the advert, while this filter did (spike 2026-09-26).
     * 0xFFFF is a shared test company id, so results must still pass [isNoteBuddyDevice].
     */
    fun scanFilter(): ScanFilter = ScanFilter.Builder()
        .setManufacturerData(COMPANY_ID, byteArrayOf(PROTOCOL_VERSION.toByte()), byteArrayOf(0xFF.toByte()))
        .build()

    /**
     * Like [scanFilter] but only matches adverts with the pending flag set, so a background scan wakes
     * the app when notes are waiting rather than on every advert.
     */
    fun pendingScanFilter(): ScanFilter = ScanFilter.Builder()
        .setManufacturerData(
            COMPANY_ID,
            byteArrayOf(PROTOCOL_VERSION.toByte(), FLAG_PENDING.toByte()),
            byteArrayOf(0xFF.toByte(), FLAG_PENDING.toByte()),
        )
        .build()

    /**
     * True when the advert is a Note Buddy.
     *
     * The protocol byte in the manufacturer data is the only signal that is
     * reliably present: the firmware puts the service UUID and the manufacturer
     * data in the ADVERTISING packet but the NAME in the SCAN RESPONSE only, so
     * `ScanRecord.deviceName` is null for this device. The previous version
     * returned false whenever the name was absent, which silently discarded
     * every real Note Buddy after the platform delivered it.
     */
    fun isNoteBuddyDevice(result: ScanResult): Boolean {
        val record = result.scanRecord ?: return false
        val mf = record.getManufacturerSpecificData(COMPANY_ID)
        if (mf != null && mf.isNotEmpty() && (mf[0].toInt() and 0xff) == PROTOCOL_VERSION) {
            return true
        }
        if (record.serviceUuids?.contains(ParcelUuid(SERVICE)) == true) return true
        val name = record.deviceName ?: result.device.name ?: return false
        return hasDeviceName(name)
    }

    /** True for a device whose name follows the Note Buddy naming convention. */
    fun hasDeviceName(name: String): Boolean = name.startsWith(NAME_PREFIX)

    /** Flags byte from the advert payload [version, flags, pending, battery], or null if absent. */
    fun flags(result: ScanResult): Int? {
        val mf = result.scanRecord?.getManufacturerSpecificData(COMPANY_ID) ?: return null
        return if (mf.size >= 2) mf[1].toInt() and 0xff else null
    }

    /** Pending-note count from the advert payload [version, flags, pending, battery], or null if absent. */
    fun pendingCount(result: ScanResult): Int? {
        val mf = result.scanRecord?.getManufacturerSpecificData(COMPANY_ID) ?: return null
        return if (mf.size >= 3) mf[2].toInt() and 0xff else null
    }
}
