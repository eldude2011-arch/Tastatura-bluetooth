package ro.tastatura.bt

/**
 * Where the touchpad and keys go: the Bluetooth connection (HidManager)
 * or the Wi-Fi connection to the Windows companion app (WifiClient).
 * The screen talks only to this, so both modes use the same buttons.
 */
interface Output {
    val isConnected: Boolean
    val lastStatus: String

    /** Mouse movement in HID counts; wheel > 0 = scroll up. */
    fun move(dx: Int, dy: Int, wheel: Int)

    /** 1 = left, 2 = right. */
    fun setButton(button: Int, down: Boolean)
    fun click(button: Int)

    /** HID usage code (KeyMap constants) + modifier. */
    fun key(code: Int, mod: Int)
    fun typeText(text: String)

    /** HidManager.MEDIA_* bit. */
    fun media(bit: Int)

    /** Horizontal scroll; steps > 0 = finger moved right (content follows the finger). */
    fun hScroll(steps: Int)

    fun disconnect()
}
