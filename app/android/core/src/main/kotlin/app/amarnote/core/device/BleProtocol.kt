package app.amarnote.core.device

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

    const val NAME_PREFIX = "AmarNote-"
    const val REQUEST_MTU = 247
    const val COMMAND_TIMEOUT_MS = 20_000L
}
