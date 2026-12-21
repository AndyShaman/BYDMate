package com.bydmate.app.data.automation

/**
 * Bluetooth MAC addresses out of text that leaves the car: a device without a name is stored
 * under its address, so a condition's display name can be one.
 */
internal object BtMacRedaction {
    private val MAC_REGEX = Regex("(?i)\\b([0-9a-f]{2}:){5}[0-9a-f]{2}\\b")

    fun isMac(text: String): Boolean = MAC_REGEX.matches(text.trim())

    fun redactAll(text: String): String = MAC_REGEX.replace(text, "<bt>")
}
