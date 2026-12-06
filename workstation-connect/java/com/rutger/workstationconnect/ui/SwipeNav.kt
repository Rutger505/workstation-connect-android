// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.ui

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sign

/**
 * Tells a two-finger back/forward swipe apart from two-finger scrolling (pure, JVM-tested).
 * Nav only when fast, mostly horizontal and both fingers move the same way: centroid travels
 * [NAV_DISTANCE_DP] sideways within [NAV_WINDOW_MS] of the second finger landing, at least
 * [NAV_MIN_RATIO]× more sideways than vertical, each finger at least [FINGER_MIN_SHARE] of that.
 * Anything else becomes [State.SCROLL] as early as it can no longer qualify, so vertical scrolling
 * starts after [DECIDE_SLOP_DP]. Distances in dp, in the user's frame (after "up" calibration).
 * Swipe right = back, left = forward (touchpad/Firefox convention). Decides once per gesture.
 */
class SwipeNav {
    enum class State { IDLE, PENDING, SCROLL, BACK, FORWARD }

    var state = State.IDLE
        private set
    /** Why the last decision was made (for logging; no content). */
    var reason = ""
        private set
    /** Rejected only after reaching [NAV_DISTANCE_DP]: worth logging (tuning), unlike every scroll. */
    var nearMiss = false
        private set
    private var startMs = 0L

    /** Second finger landed: start classifying. */
    fun start(nowMs: Long) {
        state = State.PENDING; reason = ""; nearMiss = false; startMs = nowMs
    }

    /** Gesture over (all fingers up). */
    fun reset() {
        state = State.IDLE; reason = ""; nearMiss = false
    }

    /** Gesture can't be a nav swipe anymore (third finger, finger lifted). No-op once decided. */
    fun cancel(why: String): State {
        if (state == State.PENDING) decide(State.SCROLL, why)
        return state
    }

    /** Cumulative displacement of both fingers since [start], dp, user frame. Returns the (new) state. */
    fun update(ax: Float, ay: Float, bx: Float, by: Float, nowMs: Long): State {
        if (state != State.PENDING) return state
        val cx = (ax + bx) / 2
        val cy = (ay + by) / 2
        val elapsed = nowMs - startMs
        val opposite = sign(ax) != sign(bx) && abs(ax) >= DECIDE_SLOP_DP && abs(bx) >= DECIDE_SLOP_DP
        when {
            opposite -> decide(State.SCROLL, "fingers apart")
            abs(cx) >= NAV_DISTANCE_DP -> when {
                elapsed > NAV_WINDOW_MS -> decide(State.SCROLL, "too slow ($elapsed ms)", nearMiss = true)
                abs(cx) < NAV_MIN_RATIO * abs(cy) -> decide(State.SCROLL, "not horizontal", nearMiss = true)
                sign(ax) != sign(bx) || min(abs(ax), abs(bx)) < NAV_DISTANCE_DP * FINGER_MIN_SHARE ->
                    decide(State.SCROLL, "one finger lagging", nearMiss = true)
                else -> decide(if (cx > 0) State.BACK else State.FORWARD, "${abs(cx).toInt()} dp in $elapsed ms")
            }
            elapsed > NAV_WINDOW_MS -> decide(State.SCROLL, "too slow ($elapsed ms)")
            abs(cy) * NAV_MIN_RATIO > NAV_DISTANCE_DP -> decide(State.SCROLL, "not horizontal")
            hypot(cx, cy) >= DECIDE_SLOP_DP && abs(cy) >= abs(cx) -> decide(State.SCROLL, "vertical")
        }
        return state
    }

    private fun decide(s: State, why: String, nearMiss: Boolean = false) {
        state = s; reason = why; this.nearMiss = nearMiss
    }

    companion object {
        /** Sideways centroid travel for a nav swipe (~¼ of a portrait Pixel width). */
        const val NAV_DISTANCE_DP = 100f
        /** Must reach [NAV_DISTANCE_DP] this fast after the second finger lands (≥ 250 dp/s). */
        const val NAV_WINDOW_MS = 400L
        /** Sideways : vertical travel at least this (≤ ~22° off horizontal). */
        const val NAV_MIN_RATIO = 2.5f
        /** Each finger moves at least this share of [NAV_DISTANCE_DP] the same way (no pinch/rotate). */
        const val FINGER_MIN_SHARE = 0.5f
        /** Travel after which a mostly vertical gesture is scroll for sure. */
        const val DECIDE_SLOP_DP = 20f
    }
}
