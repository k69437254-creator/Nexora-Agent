package com.aram.nexora

import org.junit.Assert.assertEquals
import org.junit.Test

class WelcomeFlowTest {
    @Test
    fun savedCodeShowsWelcomeWithoutPairingForm() {
        assertEquals(
            WelcomeFlow.Screen.WELCOME_AUTO_ENTER,
            WelcomeFlow.screenFor("SAVEDCODE"),
        )
    }

    @Test
    fun missingOrBlankCodeShowsPairingForm() {
        assertEquals(WelcomeFlow.Screen.PAIRING_FORM, WelcomeFlow.screenFor(null))
        assertEquals(WelcomeFlow.Screen.PAIRING_FORM, WelcomeFlow.screenFor(""))
        assertEquals(WelcomeFlow.Screen.PAIRING_FORM, WelcomeFlow.screenFor("   "))
    }

    @Test
    fun autoEnterDelayIsAboutTwoSeconds() {
        assertEquals(2_000L, WelcomeFlow.AUTO_ENTER_DELAY_MS)
    }
}
