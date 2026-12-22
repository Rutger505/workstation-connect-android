// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.Diag
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.plugins.mousepad.KeyListenerView
import org.kde.kdeconnect.plugins.mousepad.MousePadPlugin
import org.kde.kdeconnect_tp.R
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Full-screen trackpad. 1 finger moves, tap = left click, 2-finger drag scrolls, 2-finger tap =
 * right click, fast 2-finger swipe right/left = back/forward ([SwipeNav], sent as Alt+Left/Right).
 * Volume up = left button (held while pressed, so it drags), volume down = right click.
 * Volume keys only reach apps in the foreground, so this only works while this screen is open.
 * 3-finger tap = calibrate: the next swipe marks "up" (snapped to 90°, saved), so the phone can be
 * held any way round, e.g. sideways with the volume keys under a finger. Screen locked to portrait
 * (manifest) so auto-rotate can't shift the calibration.
 * Keyboard button (bottom right) toggles the phone keyboard; upstream's [KeyListenerView] turns IME
 * input into mousepad key packets (text, Enter, Backspace, arrows, Tab, Esc) for the laptop's
 * focused field. The pad shrinks above the keyboard and keeps working. Back hides the keyboard (IME).
 */
class TrackpadActivity : Activity() {

    private val log = AppLog.tag("ui.trackpad")
    private lateinit var deviceId: String
    /** Every send goes through here: counts, and logs when the plugin appears/disappears (sends dropped). */
    private val plugin: MousePadPlugin?
        get() = KdeConnect.getInstance().getDevicePlugin(deviceId, MousePadPlugin::class.java).also { p ->
            if (p != null) sent++ else dropped++
            if ((p != null) != pluginSeen) {
                pluginSeen = p != null
                if (p != null) log.i("mousepad plugin available, sending") else log.w("input dropped: ${pluginState()}")
            }
        }
    private var pluginSeen: Boolean? = null
    private var sent = 0
    private var dropped = 0
    private var keys = 0
    private lateinit var keyListener: KeyListenerView
    private lateinit var keyboardButton: ImageButton
    private var keyboardShown = false
    private val imm by lazy { getSystemService(InputMethodManager::class.java) }
    private var leftHeld = false
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    /** Quarter turns clockwise from portrait to the user's "up": 0 = top edge, 1 = right edge, … */
    private var upEdge = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceId = intent.getStringExtra(EXTRA_DEVICE_ID) ?: return finish().also { log.w("opened without a device id: closed") }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        upEdge = prefs.getInt(KEY_UP_EDGE, 0)
        // Edge-to-edge on every API level, so the IME inset below is the single source of truth for layout.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        setContentView(buildLayout())
        pluginSeen = KdeConnect.getInstance().getDevicePlugin(deviceId, MousePadPlugin::class.java) != null
        log.i("open (${pluginState()}, up edge $upEdge, pointer speed $POINTER_SPEED)")
    }

    override fun onDestroy() {
        if (::deviceId.isInitialized) log.i("close ($sent sent, $dropped dropped, $keys keyboard keys)")
        super.onDestroy()
    }

    private fun pluginState(): String {
        val d = KdeConnect.getInstance().getDevice(deviceId) ?: return "device $deviceId unknown"
        return "${d.name}: reachable=${d.isReachable} mousepad=${Diag.plugin(d, MousePadPlugin::class.java)}"
    }

    private fun buildLayout(): View {
        val dp = resources.displayMetrics.density
        val root = FrameLayout(this)
        root.addView(Pad(this))
        // Upstream's IME sink: focus + soft keyboard → mousepad packets. Draws nothing; 1 px so it can hold focus.
        keyListener = KeyListenerView(this).apply { setDeviceId(deviceId) }
        root.addView(keyListener, FrameLayout.LayoutParams(1, 1))
        keyboardButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_action_keyboard_24dp)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(60, 255, 255, 255)) }
            contentDescription = "Toetsenbord"
            isFocusable = false // focus must stay on keyListener
            setOnClickListener { toggleKeyboard() }
        }
        val size = (56 * dp).toInt()
        val margin = (16 * dp).toInt()
        root.addView(keyboardButton, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END).apply { setMargins(margin, margin, margin, margin) })
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // IME inset includes the nav bar; without it only the button avoids the bars, the pad stays full-screen.
            v.setPadding(0, 0, 0, ime)
            (keyboardButton.layoutParams as FrameLayout.LayoutParams).let {
                it.bottomMargin = margin + if (ime > 0) 0 else bars.bottom
                it.marginEnd = margin + bars.right
                keyboardButton.layoutParams = it
            }
            val shown = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (shown != keyboardShown) {
                keyboardShown = shown
                log.i(if (shown) "keyboard open (${pluginState()})" else "keyboard closed")
            }
            insets
        }
        return root
    }

    private fun toggleKeyboard() {
        if (keyboardShown) {
            log.d("keyboard button: hide")
            imm.hideSoftInputFromWindow(keyListener.windowToken, 0)
            return
        }
        val p = KdeConnect.getInstance().getDevicePlugin(deviceId, MousePadPlugin::class.java)
        if (p != null && !p.isKeyboardEnabled) {
            log.w("keyboard not opened: laptop reports keyboard input unsupported")
            Toast.makeText(this, "Laptop ondersteunt geen toetsenbordinvoer", Toast.LENGTH_SHORT).show()
            return
        }
        if (p == null) log.w("keyboard opened without mousepad plugin, keys will drop: ${pluginState()}")
        log.d("keyboard button: show")
        if (!keyListener.requestFocus()) log.w("keyboard: key listener refused focus")
        if (!imm.showSoftInput(keyListener, 0)) log.w("keyboard: showSoftInput refused")
    }

    /**
     * Volume keys go straight to [onKeyDown]/[onKeyUp]: the focused [KeyListenerView] would otherwise
     * consume their key-up as a keystroke (no right click, left button stuck). Other keys while the
     * keyboard is up reach [KeyListenerView]; key-ups are counted through [plugin] (drop logging).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN ->
                return event.dispatch(this, window.decorView.keyDispatcherState, this)
            KeyEvent.KEYCODE_BACK -> {}
            else -> if (event.action == KeyEvent.ACTION_UP && ::keyListener.isInitialized && keyListener.isFocused) {
                keys++
                plugin // counts sent/dropped, logs plugin (dis)appearing; KeyListenerView itself drops silently
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.repeatCount == 0 && !leftHeld) { leftHeld = true; log.d("volume up: left button down"); plugin?.sendSingleHold() }
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { releaseLeft(); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { log.d("volume down: right click"); plugin?.sendRightClick(); return true }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onPause() {
        releaseLeft() // never leave the laptop's left button stuck down
        super.onPause()
    }

    private fun releaseLeft() {
        if (leftHeld) { leftHeld = false; log.d("left button up"); plugin?.sendSingleRelease() }
    }

    @SuppressLint("ViewConstructor")
    private inner class Pad(context: Context) : View(context) {
        private val scale = STANDARD_DPI / resources.displayMetrics.xdpi * POINTER_SPEED
        private val slop = 12 * resources.displayMetrics.density
        private var lastX = 0f
        private var lastY = 0f
        private var downAt = 0L
        private var maxPointers = 0
        private var travelled = 0f
        private var scrollX = 0.0
        private var scrollY = 0.0
        private var calibrating = false
        private var startX = 0f
        private var startY = 0f
        private val minSwipe = 60 * resources.displayMetrics.density
        private val density = resources.displayMetrics.density
        private val swipeNav = SwipeNav()
        /** Pointer ids + start positions (screen px) of the two fingers [swipeNav] follows. */
        private var navIdA = -1
        private var navIdB = -1
        private var navAx = 0f; private var navAy = 0f; private var navBx = 0f; private var navBy = 0f
        private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 255, 255, 255)
            textAlign = Paint.Align.CENTER
            textSize = 15 * resources.displayMetrics.scaledDensity
        }

        init { setBackgroundColor(Color.rgb(18, 18, 20)) }

        override fun onDraw(canvas: Canvas) {
            val lines = if (calibrating) listOf("Veeg één keer naar jouw boven", "tik = annuleren")
            else listOf("Trackpad", "tik = klik · 2 vingers = scroll / rechtsklik", "2 vingers snel opzij = terug / vooruit", "volume + = linkerknop · volume − = rechterknop", "3 vingers tik = boven instellen")
            // Text upright in the user's frame.
            canvas.save()
            canvas.rotate(90f * upEdge, width / 2f, height / 2f)
            lines.forEachIndexed { i, s -> canvas.drawText(s, width / 2f, height / 2f + (i - (lines.size - 1) / 2f) * hint.textSize * 1.8f, hint) }
            canvas.restore()
        }

        /** Screen delta → user's frame (rotated by [upEdge] quarter turns). */
        private fun toUser(dx: Float, dy: Float): Pair<Float, Float> = when (upEdge) {
            1 -> dy to -dx
            2 -> -dx to -dy
            3 -> -dy to dx
            else -> dx to dy
        }

        private fun calibrate(sx: Float, sy: Float) {
            calibrating = false
            if (hypot(sx, sy) >= minSwipe) {
                upEdge = if (abs(sx) > abs(sy)) { if (sx > 0) 1 else 3 } else { if (sy < 0) 0 else 2 }
                prefs.edit().putInt(KEY_UP_EDGE, upEdge).apply()
                log.i("up edge set to $upEdge")
                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            } else log.d("calibration cancelled (swipe too short)")
            invalidate()
        }

        /** Cumulative user-frame displacement of the two tracked fingers (dp) → [swipeNav]; fires nav once. */
        private fun trackSwipe(e: MotionEvent) {
            if (swipeNav.state != SwipeNav.State.PENDING) return
            val ia = e.findPointerIndex(navIdA)
            val ib = e.findPointerIndex(navIdB)
            if (ia < 0 || ib < 0) return endPending(swipeNav.cancel("finger lost"))
            val (ax, ay) = toUser(e.getX(ia) - navAx, e.getY(ia) - navAy)
            val (bx, by) = toUser(e.getX(ib) - navBx, e.getY(ib) - navBy)
            endPending(swipeNav.update(ax / density, ay / density, bx / density, by / density, e.eventTime))
        }

        /** Acts on a fresh decision; call only on the PENDING → decided transition. */
        private fun endPending(s: SwipeNav.State) {
            when (s) {
                SwipeNav.State.BACK, SwipeNav.State.FORWARD -> {
                    val back = s == SwipeNav.State.BACK
                    log.d("two-finger swipe: ${if (back) "back" else "forward"} (${swipeNav.reason})")
                    scrollX = 0.0; scrollY = 0.0 // buffered while pending: never sent
                    sendNav(back)
                    performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                }
                SwipeNav.State.SCROLL -> {
                    if (swipeNav.nearMiss) log.d("two-finger swipe rejected: ${swipeNav.reason}")
                    flushScroll()
                }
                else -> {}
            }
        }

        /** Sends scroll buffered while [swipeNav] was pending (below [MIN_SCROLL] = tap jitter, dropped). */
        private fun flushScroll() {
            if (abs(scrollX) > MIN_SCROLL || abs(scrollY) > MIN_SCROLL) plugin?.sendScroll(-scrollX, scrollY)
            scrollX = 0.0; scrollY = 0.0
        }

        /** Alt+Left / Alt+Right: a virtual pointer can't emit libinput swipes, and mousepad has no buttons 8/9. */
        private fun sendNav(back: Boolean) {
            val key = if (back) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            plugin?.sendPacket(NetworkPacket(MousePadPlugin.PACKET_TYPE_MOUSEPAD_REQUEST).apply {
                this["specialKey"] = KeyListenerView.SpecialKeysMap.get(key)
                this["alt"] = true
            })
        }

        private fun centroid(e: MotionEvent): Pair<Float, Float> {
            var x = 0f; var y = 0f
            for (i in 0 until e.pointerCount) { x += e.getX(i); y += e.getY(i) }
            return x / e.pointerCount to y / e.pointerCount
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val p = plugin
            val (x, y) = centroid(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = SystemClock.uptimeMillis(); maxPointers = 1; travelled = 0f
                    startX = x; startY = y
                    scrollX = 0.0; scrollY = 0.0
                    swipeNav.reset()
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    maxPointers = maxOf(maxPointers, e.pointerCount)
                    if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2 && swipeNav.state == SwipeNav.State.IDLE && !calibrating) {
                        navIdA = e.getPointerId(0); navAx = e.getX(0); navAy = e.getY(0)
                        navIdB = e.getPointerId(1); navBx = e.getX(1); navBy = e.getY(1)
                        swipeNav.start(e.eventTime)
                    } else if (swipeNav.state == SwipeNav.State.PENDING) {
                        // Only an undecided gesture: endPending on an already fired swipe sends it again (lift = 2nd nav).
                        endPending(swipeNav.cancel(if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) "third finger" else "finger lifted"))
                    }
                    // Centroid jumps when a finger lands/lifts: restart from the new one, don't move.
                    val pointers = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.pointerCount - 1 else e.pointerCount
                    var nx = 0f; var ny = 0f
                    for (i in 0 until e.pointerCount) if (e.actionMasked != MotionEvent.ACTION_POINTER_UP || i != e.actionIndex) { nx += e.getX(i); ny += e.getY(i) }
                    lastX = nx / pointers; lastY = ny / pointers
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (dx, dy) = toUser(x - lastX, y - lastY)
                    travelled += hypot(dx, dy)
                    trackSwipe(e)
                    val nav = swipeNav.state
                    if (nav == SwipeNav.State.BACK || nav == SwipeNav.State.FORWARD) {
                        // Swipe fired: rest of this gesture neither scrolls nor moves.
                    } else if (e.pointerCount >= 2) {
                        scrollX += -dx * SCROLL_FACTOR
                        scrollY += -dy * SCROLL_FACTOR
                        // Pending: buffer, flushed once it turns out to be a scroll.
                        if (nav != SwipeNav.State.PENDING && (abs(scrollX) > MIN_SCROLL || abs(scrollY) > MIN_SCROLL)) {
                            // Same sign convention as upstream MousePadActivity (non-reversed).
                            p?.sendScroll(-scrollX, scrollY)
                            scrollX = 0.0; scrollY = 0.0
                        }
                    } else if (maxPointers == 1 && !calibrating) {
                        p?.sendMouseDelta(dx * scale, dy * scale)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val tap = travelled < slop && SystemClock.uptimeMillis() - downAt < TAP_MS
                    when {
                        calibrating && maxPointers == 1 -> calibrate(x - startX, y - startY)
                        calibrating -> {}
                        tap && maxPointers >= 3 -> { calibrating = true; log.d("calibration started"); performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); invalidate() }
                        tap && maxPointers == 2 -> p?.sendRightClick()
                        tap -> p?.sendLeftClick()
                    }
                }
            }
            lastX = x; lastY = y
            return true
        }
    }

    companion object {
        const val EXTRA_DEVICE_ID = "deviceId"
        private const val STANDARD_DPI = 240f
        private const val POINTER_SPEED = 2.5f // pointer only, scroll has SCROLL_FACTOR
        private const val SCROLL_FACTOR = 0.35
        private const val MIN_SCROLL = 2.5
        private const val TAP_MS = 220L
        private const val PREFS = "workstation_connect_trackpad"
        private const val KEY_UP_EDGE = "up_edge"

        fun intent(c: Context, deviceId: String) =
            Intent(c, TrackpadActivity::class.java).putExtra(EXTRA_DEVICE_ID, deviceId)
    }
}
