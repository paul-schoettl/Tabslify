package com.tabslify.core.logging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogThrottleTest {

    private val window = 15 * 60_000L

    @Test
    fun firstCallIsAlwaysAllowed() {
        assertTrue(LogThrottle.windowElapsed(0L, 0L, window))
    }

    @Test
    fun repeatedCallInsideWindowIsSilent() {
        assertFalse(LogThrottle.windowElapsed(1_000L, 1_000L + window - 1, window))
    }

    @Test
    fun callAfterWindowIsAllowedAgain() {
        assertTrue(LogThrottle.windowElapsed(1_000L, 1_000L + window, window))
    }

    @Test
    fun clockGoingBackwardsIsAllowed() {
        assertTrue(LogThrottle.windowElapsed(1_000L, 500L, window))
    }
}
