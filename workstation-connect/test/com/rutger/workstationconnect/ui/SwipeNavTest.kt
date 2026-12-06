// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.ui

import com.rutger.workstationconnect.ui.SwipeNav.State
import org.junit.Assert.assertEquals
import org.junit.Test

class SwipeNavTest {
    /** Both fingers move together along (dx, dy) in [steps] equal moves over [ms]; returns the final state. */
    private fun swipe(dx: Float, dy: Float, ms: Long, steps: Int = 10, nav: SwipeNav = SwipeNav()): SwipeNav {
        nav.start(1000)
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            nav.update(dx * f, dy * f, dx * f, dy * f, 1000 + ms * i / steps)
        }
        return nav
    }

    @Test
    fun fastRightSwipeIsBack() = assertEquals(State.BACK, swipe(140f, 10f, 200).state)

    @Test
    fun fastLeftSwipeIsForward() = assertEquals(State.FORWARD, swipe(-140f, -15f, 250).state)

    @Test
    fun verticalScrollDecidesEarly() {
        val nav = SwipeNav()
        nav.start(0)
        assertEquals(State.PENDING, nav.update(1f, 10f, 1f, 10f, 30))
        assertEquals(State.SCROLL, nav.update(2f, 25f, 2f, 25f, 60))
    }

    @Test
    fun slowHorizontalIsScroll() = assertEquals(State.SCROLL, swipe(300f, 0f, 1500).state)

    @Test
    fun slowHorizontalDecidesAtWindowBeforeDistance() {
        val nav = SwipeNav()
        nav.start(0)
        assertEquals(State.PENDING, nav.update(40f, 0f, 40f, 0f, 300))
        assertEquals(State.SCROLL, nav.update(60f, 0f, 60f, 0f, 450))
    }

    @Test
    fun diagonalIsScroll() = assertEquals(State.SCROLL, swipe(140f, 80f, 200).state)

    @Test
    fun pinchIsScroll() {
        val nav = SwipeNav()
        nav.start(0)
        assertEquals(State.SCROLL, nav.update(-60f, 0f, 60f, 0f, 100))
    }

    @Test
    fun oneFingerLaggingIsScroll() {
        val nav = SwipeNav()
        nav.start(0)
        assertEquals(State.SCROLL, nav.update(190f, 0f, 15f, 0f, 200))
    }

    @Test
    fun shortFlickStaysPendingThenNothing() {
        val nav = swipe(60f, 0f, 100)
        assertEquals(State.PENDING, nav.state)
        nav.reset()
        assertEquals(State.IDLE, nav.state)
    }

    @Test
    fun decisionIsFinal() {
        val nav = swipe(140f, 0f, 200)
        assertEquals(State.BACK, nav.update(-300f, 0f, -300f, 0f, 1300))
        assertEquals(State.BACK, nav.cancel("finger lifted"))
    }

    @Test
    fun cancelWhilePendingIsScroll() {
        val nav = SwipeNav()
        nav.start(0)
        assertEquals(State.SCROLL, nav.cancel("third finger"))
        assertEquals("third finger", nav.reason)
    }

    @Test
    fun idleIgnoresUpdates() = assertEquals(State.IDLE, SwipeNav().update(200f, 0f, 200f, 0f, 10))
}
