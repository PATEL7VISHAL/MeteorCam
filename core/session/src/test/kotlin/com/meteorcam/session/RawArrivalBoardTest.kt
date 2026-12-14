package com.meteorcam.session

import com.meteorcam.session.capture.RawArrivalBoard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawArrivalBoardTest {
    private val board = RawArrivalBoard()

    @Test
    fun resultThenImageEmitsOneReadyFrame() {
        board.onStarted(100, frameNumber = 7, monoNs = 1, wallMs = 10)
        assertTrue(board.onResult(100, frameNumber = 7, monoNs = 2).isEmpty())
        val placed = board.onImage(100, monoNs = 3)
        assertFalse(placed.reject)
        assertEquals(1, placed.events.size)
        assertEquals(null, placed.events[0].failure)
        assertEquals(7L, placed.events[0].frameNumber)
        assertEquals(1L, placed.events[0].startedAtNs)
        assertEquals(3L, placed.events[0].imageAtNs)
    }

    @Test
    fun imageThenResultEmitsWhenBothArePresent() {
        board.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 10)
        val placed = board.onImage(100, monoNs = 2)
        assertTrue(placed.events.isEmpty())
        val ready = board.onResult(100, frameNumber = 1, monoNs = 4)
        assertEquals(1, ready.size)
        assertEquals(null, ready[0].failure)
        assertEquals(2L, ready[0].imageAtNs)
        assertEquals(4L, ready[0].resultAtNs)
    }

    @Test
    fun aLaterStartAloneDoesNotDropTheOpenFrame() {
        board.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 10)
        val second = board.onStarted(200, frameNumber = 2, monoNs = 2, wallMs = 11)
        assertTrue(second.isEmpty())
        assertTrue(board.holds(100))
        assertTrue(board.holds(200))
    }

    @Test
    fun aLaterBufferDropsTheMissingEarlierFrameAndKeepsGoing() {
        board.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 10)
        board.onStarted(200, frameNumber = 2, monoNs = 2, wallMs = 11)
        board.onResult(100, frameNumber = 1, monoNs = 3)
        val placed = board.onImage(200, monoNs = 4)
        assertEquals(1, placed.events.size)
        assertEquals(100L, placed.events[0].timestampNs)
        assertTrue(placed.events[0].failure!!.contains("did not arrive before the next frame"))
        val ready = board.onResult(200, frameNumber = 2, monoNs = 5)
        assertEquals(1, ready.size)
        assertEquals(null, ready[0].failure)
        assertEquals(200L, ready[0].timestampNs)
    }

    @Test
    fun framesLeaveInTimestampOrderWhenTheLaterResultArrivesFirst() {
        board.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 10)
        board.onStarted(200, frameNumber = 2, monoNs = 2, wallMs = 11)
        board.onImage(100, monoNs = 3)
        board.onImage(200, monoNs = 4)
        assertTrue(board.onResult(200, frameNumber = 2, monoNs = 5).isEmpty())
        val ready = board.onResult(100, frameNumber = 1, monoNs = 6)
        assertEquals(listOf(100L, 200L), ready.map { it.timestampNs })
        assertTrue(ready.all { it.failure == null })
    }

    @Test
    fun aCameraFailureDoesNotBlockTheNextFrame() {
        board.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 10)
        board.onStarted(200, frameNumber = 2, monoNs = 2, wallMs = 11)
        val failed = board.onFailed(frameNumber = 1, reason = "CAPTURE_FAILED")
        assertEquals("CAPTURE_FAILED", failed.single().failure)
        val late = board.onImage(100, monoNs = 3)
        assertTrue(late.reject)
        val ready = board.onResult(200, frameNumber = 2, monoNs = 4) +
            board.onImage(200, monoNs = 5).events
        assertEquals(1, ready.size)
        assertEquals(null, ready[0].failure)
        assertEquals(200L, ready[0].timestampNs)
    }

    @Test
    fun anImageForTheOnlyWaitingFrameJoinsItWhenTheTimestampDiffers() {
        board.onStarted(100, frameNumber = 4, monoNs = 1, wallMs = 10)
        val placed = board.onImage(999, monoNs = 2)
        assertFalse(placed.reject)
        assertEquals(100L, placed.timestampNs)
        val ready = board.onResult(100, frameNumber = 4, monoNs = 3)
        assertEquals(1, ready.size)
        assertEquals(null, ready[0].failure)
    }

    @Test
    fun expireDropsAFrameThatNeverDeliversABuffer() {
        board.onStarted(100, frameNumber = 1, monoNs = 1_000, wallMs = 10)
        assertTrue(board.expire(monoNs = 1_500, maxHoldNs = 1_000).isEmpty())
        val expired = board.expire(monoNs = 2_000, maxHoldNs = 1_000)
        assertEquals(1, expired.size)
        assertTrue(expired[0].failure!!.contains("did not arrive in time"))
        assertFalse(board.holds(100))
    }

    @Test
    fun stoppingDropsAStartedFrameQuietlyAndReportsOneThatAlreadyHasABuffer() {
        board.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 10)
        val quiet = board.abandon().single()
        assertEquals(100L, quiet.timestampNs)
        assertFalse(quiet.report)

        val held = RawArrivalBoard()
        held.onStarted(200, frameNumber = 2, monoNs = 2, wallMs = 11)
        held.onImage(200, monoNs = 3)
        val reported = held.abandon().single()
        assertTrue(reported.report)
        assertTrue(reported.failure!!.contains("stopped"))
    }

    @Test
    fun tooManyOpenFramesDropsTheOldest() {
        val narrow = RawArrivalBoard(maxOpen = 2)
        narrow.onStarted(100, frameNumber = 1, monoNs = 1, wallMs = 1)
        narrow.onStarted(200, frameNumber = 2, monoNs = 2, wallMs = 2)
        val third = narrow.onStarted(300, frameNumber = 3, monoNs = 3, wallMs = 3)
        assertEquals(100L, third.single().timestampNs)
        assertTrue(third.single().failure!!.contains("keep up"))
        assertFalse(narrow.holds(100))
        assertTrue(narrow.holds(300))
    }
}
