package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import org.junit.Assert.*
import org.junit.Test

class FloatingBallPlacementTest {
    private val bounds = PixelBox(0, 30, 900, 1550)
    private val ball = PixelBox(777, 255, 900, 354)
    private fun avoid(vararg boxes: PixelBox) = FloatingBallPlacement.avoid(ball, bounds, boxes.toList(), 6)

    @Test fun leaveUnobstructedPositionAndRespectInsets() {
        assertEquals(ball, avoid(PixelBox(100, 300, 200, 350)))
        val text = PixelBox(820, 286, 881, 342)
        val next = avoid(text)
        assertEquals(ball.left, next.left)
        assertNull(text.expand(6, 6).intersect(next))
        assertEquals(next, bounds.intersect(next))
        assertEquals(next, FloatingBallPlacement.avoid(next, bounds, listOf(text), 6))
    }

    @Test fun stayOnEdgeWhenPossibleAndMoveAwayFromTheCloseButton() {
        val a = PixelBox(850, 252, 900, 300)
        val b = PixelBox(780, 300, 820, 1550)
        assertEquals(PixelBox(777, 147, 900, 246), avoid(a,b))
        assertEquals(0, avoid(PixelBox(767, 0, 900, 1600)).left)
    }

    @Test fun noRoomDoesNotDropTextOrMoveOffScreen() {
        assertEquals(ball, avoid(bounds))
        assertEquals(ball, FloatingBallPlacement.avoid(ball, PixelBox(0,0,20,20), listOf(ball), 0))
    }
}
