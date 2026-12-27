package com.aram.nexora

import org.junit.Assert.assertEquals
import org.junit.Test

class LatestScrollTest {
    @Test
    fun targetIsLastMessage() {
        assertEquals(59, LatestScroll.targetIndex(60))
        assertEquals(0, LatestScroll.targetIndex(1))
        assertEquals(-1, LatestScroll.targetIndex(0))
    }

    @Test
    fun offsetPinsBottomOfLastMessage() {
        assertEquals(Int.MAX_VALUE, LatestScroll.TARGET_OFFSET)
    }
}
