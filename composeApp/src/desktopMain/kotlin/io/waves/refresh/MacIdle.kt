package io.waves.refresh

import com.sun.jna.NativeLibrary

/**
 * How long the Mac has gone without a key or the pointer being touched, as the system counts it (CoreGraphics'
 * `CGEventSourceSecondsSinceLastEventType`). A window stays focused through a locked screen or a night away; this
 * tells whether anyone is there to look at it.
 */
internal object MacIdle {
    /** Seconds since the last input; null on other systems, or if the system can't be asked. */
    fun seconds(): Double? {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return null
        return runCatching { sinceLastEvent.invokeDouble(arrayOf(HID_SYSTEM_STATE, ANY_INPUT_EVENT)) }.getOrNull()
            ?.takeIf { it.isFinite() && it >= 0 }
    }

    /** Whether someone has been at the Mac within [withinSeconds]; taken as so where it can't be told. */
    fun attended(withinSeconds: Double = AWAY_AFTER_SECONDS): Boolean = (seconds() ?: 0.0) < withinSeconds

    private val sinceLastEvent by lazy {
        NativeLibrary.getInstance("CoreGraphics").getFunction("CGEventSourceSecondsSinceLastEventType")
    }

    /** `kCGEventSourceStateHIDSystemState`: input from the devices themselves. */
    private const val HID_SYSTEM_STATE = 1

    /** `kCGAnyInputEventType`, all bits set. */
    private const val ANY_INPUT_EVENT = -1

    /** Five minutes without input: nobody is reading the screen closely enough to make a banner redundant. */
    private const val AWAY_AFTER_SECONDS = 300.0
}
