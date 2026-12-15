package com.carriez.flutter_hbb

import android.content.Context
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Keyboard-cover trackpads such as Honor's report TOOL_TYPE_FINGER on a mouse source (#17320), so
 * the embedding sees touches: the system pointer stays visible and the session drops the events.
 * Turns them into mouse events, a tap into a left click and a two-finger swipe into wheel scrolls.
 */
class TouchpadMouse(context: Context) {
    private class Stream(val tap: Boolean, val scroll: Boolean = false, var x: Float = 0f, var y: Float = 0f)

    private val streams = HashMap<Int, Stream>()
    private val notchY = scrollFactor(context, vertical = true)
    private val notchX = scrollFactor(context, vertical = false)

    /** Calls [send] for what should reach Flutter instead of [event]; returns what [send] did. */
    fun dispatch(event: MotionEvent, send: (MotionEvent) -> Boolean): Boolean {
        var handled = false
        for (adapted in adapt(event)) {
            handled = send(adapted) || handled
            if (adapted !== event) {
                adapted.recycle()
            }
        }
        return handled
    }

    private fun adapt(event: MotionEvent): List<MotionEvent> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            (event.source and InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE ||
            event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) {
            return listOf(event)
        }
        return when (event.classification) {
            CLASSIFICATION_NONE -> mouseOrTap(event)
            CLASSIFICATION_TWO_FINGER_SWIPE -> scroll(event)
            // A pinch, or a swipe with three or more fingers.
            else -> listOf(event)
        }
    }

    private fun mouseOrTap(event: MotionEvent): List<MotionEvent> {
        val action = event.actionMasked
        val stream = streams[event.deviceId]
        val ends = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        if (ends) {
            streams.remove(event.deviceId)
        }
        // Nothing was sent for a two-finger swipe, nor for a stream whose DOWN went elsewhere.
        if (stream?.scroll == true || (stream == null && ends)) {
            return emptyList()
        }
        val tap = when (action) {
            MotionEvent.ACTION_DOWN -> event.pointerCount == 1 && event.buttonState == 0
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stream?.tap == true
            else -> false
        }
        if (action == MotionEvent.ACTION_DOWN) {
            streams[event.deviceId] = Stream(tap)
        }
        // A tap reports no button at all, so the left one is held for its DOWN and MOVE.
        val held = tap && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE)
        return listOf(mouse(event, buttonState = if (held) MotionEvent.BUTTON_PRIMARY else event.buttonState))
    }

    private fun mouse(event: MotionEvent, buttonState: Int = event.buttonState): MotionEvent {
        val pointers = event.pointerCount
        val properties = arrayOfNulls<MotionEvent.PointerProperties>(pointers)
        val coordinates = arrayOfNulls<MotionEvent.PointerCoords>(pointers)
        for (i in 0 until pointers) {
            properties[i] = MotionEvent.PointerProperties().also {
                event.getPointerProperties(i, it)
                it.toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
            coordinates[i] = MotionEvent.PointerCoords().also { event.getPointerCoords(i, it) }
        }
        val out = MotionEvent.obtain(
            event.downTime, event.eventTime, event.action, pointers, properties, coordinates,
            event.metaState, buttonState, event.xPrecision, event.yPrecision, event.deviceId,
            event.edgeFlags, event.source, event.flags
        )
        // Flutter reads the batched samples too, so a hover stays as smooth as before.
        for (sample in 0 until event.historySize) {
            val history = arrayOfNulls<MotionEvent.PointerCoords>(pointers)
            for (i in 0 until pointers) {
                history[i] = MotionEvent.PointerCoords().also {
                    event.getHistoricalPointerCoords(sample, i, it)
                }
            }
            out.addBatch(event.getHistoricalEventTime(sample), history, event.metaState)
        }
        return out
    }

    /** Replaces a two-finger swipe by wheel scrolls; the swipe itself is not forwarded. */
    private fun scroll(event: MotionEvent): List<MotionEvent> {
        val action = event.actionMasked
        var stream = streams[event.deviceId]
        if (action == MotionEvent.ACTION_DOWN || (action == MotionEvent.ACTION_MOVE && stream?.scroll != true)) {
            stream = Stream(tap = false, scroll = true, x = event.x, y = event.y)
            streams[event.deviceId] = stream
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            streams.remove(event.deviceId)
        }
        if (action != MotionEvent.ACTION_MOVE) {
            return emptyList()
        }
        val origin = stream ?: return emptyList()
        val dy = (event.y - origin.y).toDouble()
        val dx = (event.x - origin.x).toDouble()
        origin.x = event.x
        origin.y = event.y
        if (dy == 0.0 && dx == 0.0) {
            return emptyList()
        }
        // The wheel accumulator on Android sends an event of a whole notch as one step and drops
        // the rest, so no scroll here carries more than one.
        val steps = maxOf(1.0, ceil(abs(dy / notchY)), ceil(abs(dx / notchX))).toInt()
        val scrolls = ArrayList<MotionEvent>(steps)
        repeat(steps) {
            // Fingers move the content with them: down scrolls what a mouse wheel calls up, and to
            // the left is what it calls right.
            scrolls.add(
                wheel(
                    event,
                    vertical = (dy / notchY / steps).toFloat(),
                    horizontal = (-dx / notchX / steps).toFloat()
                )
            )
        }
        return scrolls
    }

    private fun wheel(event: MotionEvent, vertical: Float, horizontal: Float): MotionEvent {
        val properties = MotionEvent.PointerProperties().also {
            event.getPointerProperties(0, it)
            it.toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coordinates = MotionEvent.PointerCoords().also { event.getPointerCoords(0, it) }
        coordinates.setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
        coordinates.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
        return MotionEvent.obtain(
            event.downTime, event.eventTime, MotionEvent.ACTION_SCROLL, 1, arrayOf(properties),
            arrayOf(coordinates), event.metaState, 0, event.xPrecision, event.yPrecision,
            event.deviceId, event.edgeFlags, InputDevice.SOURCE_MOUSE, event.flags
        )
    }

    private fun scrollFactor(context: Context, vertical: Boolean): Double {
        val factor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val configuration = ViewConfiguration.get(context)
            if (vertical) configuration.scaledVerticalScrollFactor else configuration.scaledHorizontalScrollFactor
        } else {
            0f
        }
        return if (factor > 0f) factor.toDouble() else 64 * context.resources.displayMetrics.density.toDouble()
    }

    private companion object {
        // MotionClassification, which the SDK does not expose.
        const val CLASSIFICATION_NONE = 0
        const val CLASSIFICATION_TWO_FINGER_SWIPE = 3
    }
}
