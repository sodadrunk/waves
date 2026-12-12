package io.waves.refresh

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MacIdleTest {
    @Test
    fun theSystemSaysHowLongTheMacHasBeenLeftAlone() {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return
        val seconds = assertNotNull(MacIdle.seconds(), "CoreGraphics answers")
        assertTrue(seconds >= 0.0, "seconds: $seconds")
        // Whatever the time is, a limit above it counts as attended and one below as away.
        assertTrue(MacIdle.attended(withinSeconds = seconds + 60))
        assertTrue(!MacIdle.attended(withinSeconds = -1.0))
    }
}
