package com.mousetether.app

import kotlin.math.abs
import kotlin.math.hypot

internal fun String.textChunks() = sequence {
    var from = 0
    while (from < length) {
        var end = from + minOf(4096, length - from)
        if (end < length && this@textChunks[end - 1].isHighSurrogate()) end--
        yield(substring(from, end))
        from = end
    }
}

// Only count active windows. Idle time alone says nothing about UDP delivery.
internal class DeliveryMonitor {
    private var sent = 0L
    private var received = 0L
    private var missed = 0

    fun lost(tx: Long, rx: Long): Boolean {
        if (tx < sent || rx < received) return false
        if (rx > received) missed = 0
        else if (tx > sent) missed++
        sent = tx
        received = rx
        return missed >= 2
    }
}

// Work in dp. Subtract the dead zone once, independent of event frequency.
internal class ScrollGesture {
    private var x = 0f
    private var y = 0f
    private var axis = 0

    fun step(dx: Float, dy: Float): Pair<Float, Float>? {
        x += dx
        y += dy
        if (axis == 0) {
            val distance = hypot(x, y)
            if (distance <= 10f) return null
            axis = when {
                abs(y) > 1.8f * abs(x) -> 1
                abs(x) > 1.8f * abs(y) -> 2
                else -> 3
            }
            x *= 1 - 10 / distance
            y *= 1 - 10 / distance
        }
        val delta = (if (axis == 1) 0f else x) to (if (axis == 2) 0f else y)
        x = 0f
        y = 0f
        return delta
    }
}
