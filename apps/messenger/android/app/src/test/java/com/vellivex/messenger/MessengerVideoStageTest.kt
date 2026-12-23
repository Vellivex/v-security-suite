package com.vellivex.messenger

import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test

class MessengerVideoStageTest {
    @Test fun chromeAndCutoutsUseOutwardRoundedWebViewCoordinates() {
        assertEquals("window.callPreviewInsets?.(82,107,0,25)", videoInsetsScript(2.625f, 214, 279, 0, 65))
        assertEquals("window.callPreviewInsets?.(0,0,32,0)", videoInsetsScript(1f, -5, 0, 32, 0))
        assertThrows(IllegalArgumentException::class.java) { videoInsetsScript(0f, 1, 2, 3, 4) }
    }

    @Test fun tappingTheVideoOnlyRequestsAChangeToItsOwnOverlay() {
        val first = VideoOverlay(CompletableDeferred()) { fail("No media commands on a tap") }
        val other = VideoOverlay(CompletableDeferred()) { fail("Wrong call") }
        first.tap()
        assertEquals(1, first.taps)
        assertEquals(0, other.taps)
        assertFalse(first.ready.isCompleted)
    }
}
