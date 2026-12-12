package com.mousetether.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Параметры тачпада (читаются на каждом жесте, так что настройки применяются сразу). */
data class PadConfig(
    val sensitivity: Float = 1f,
    val acceleration: Float = 0.6f,
    val scrollSpeed: Float = 1f,
    val naturalScroll: Boolean = true,
    val tapToClick: Boolean = true,
)

/** Что тачпад делает с компьютером. */
interface PadActions {
    fun move(dx: Float, dy: Float)
    fun scroll(vertical: Float, horizontal: Float)
    fun click(button: String)
    fun buttonDown()
    fun buttonUp()
    fun keyDown(k: String)
    fun keyUp(k: String)
    fun key(k: String, mods: List<String> = emptyList())
    /** Тактильный отклик: true — сильный (начало перетаскивания), false — лёгкий (клик). */
    fun feedback(strong: Boolean)
}

private enum class Mode { Idle, Drag }

private const val TAP_MS = 280L
private const val LONG_PRESS_MS = 380L

/**
 * Жесты как у тачпада ноутбука:
 * 1 палец — курсор (с ускорением), касание — левый клик, удержание — перетаскивание;
 * 2 пальца — прокрутка с инерцией, касание — правый клик; 3 пальца — касание — средний клик,
 * влево/вправо — Alt+Tab, вверх — все окна (Win+Tab), вниз — рабочий стол (Win+D).
 */
fun Modifier.touchpad(scope: CoroutineScope, config: () -> PadConfig, actions: PadActions): Modifier = pointerInput(Unit) {
    val dp = density
    val tapSlop = 10f * dp
    var fling: Job? = null

    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false)
        fling?.cancel()
        val cfg = config()
        val start = first.uptimeMillis
        var lastTime = start
        var maxPointers = 1
        var travel = 0f
        var moved = false
        var mode = Mode.Idle
        var speed = 0f // dp/мс, сглаженная

        // прокрутка
        var scrollAxis = 0 // 0 — не решено, 1 — вертикаль, 2 — горизонталь, 3 — свободно
        var scrollAcc = Offset.Zero
        var velV = 0f; var velH = 0f
        var lastScrollTime = 0L

        // три пальца
        var swipe = Offset.Zero
        var swipeAxis = 0
        var altHeld = false
        var swipeDone = false

        first.consume()

        while (true) {
            val waitLong = mode == Mode.Idle && maxPointers == 1 && !moved
            val ev = if (waitLong) {
                val left = LONG_PRESS_MS - (lastTime - start)
                withTimeoutOrNull(max(left, 1L)) { awaitPointerEvent() }
            } else awaitPointerEvent()

            if (ev == null) {
                // удержание без движения — начинаем перетаскивание
                mode = Mode.Drag
                actions.buttonDown()
                actions.feedback(true)
                continue
            }

            val now = ev.changes.maxOf { it.uptimeMillis }
            val dt = (now - lastTime).coerceAtLeast(1L).toFloat()
            lastTime = now
            val pressed = ev.changes.count { it.pressed }
            maxPointers = max(maxPointers, pressed)

            // средний сдвиг пальцев, которые были на экране и до, и после события
            var sx = 0f; var sy = 0f; var n = 0
            for (c in ev.changes) {
                if (c.pressed && c.previousPressed) {
                    sx += c.position.x - c.previousPosition.x
                    sy += c.position.y - c.previousPosition.y
                    n++
                }
                c.consume()
            }
            if (pressed == 0) break
            if (n == 0) continue
            val dx = sx / n; val dy = sy / n
            travel += sqrt(dx * dx + dy * dy)
            if (!moved && travel > tapSlop) moved = true
            if (!moved && mode != Mode.Drag) continue

            when {
                mode == Mode.Drag || maxPointers == 1 -> {
                    val v = sqrt(dx * dx + dy * dy) / dp / dt
                    speed = speed * 0.6f + v * 0.4f
                    val g = gain(speed, cfg)
                    actions.move(dx / dp * g, dy / dp * g)
                }
                maxPointers == 2 -> {
                    val k = 6f * cfg.scrollSpeed / dp // 20 dp ≈ один щелчок колеса (120)
                    var v = (if (cfg.naturalScroll) dy else -dy) * k
                    var h = (if (cfg.naturalScroll) -dx else dx) * k
                    if (scrollAxis == 0) {
                        scrollAcc += Offset(dx, dy)
                        if (scrollAcc.getDistance() > 12f * dp) {
                            val ax = abs(scrollAcc.x); val ay = abs(scrollAcc.y)
                            scrollAxis = when { ay > ax * 1.8f -> 1; ax > ay * 1.8f -> 2; else -> 3 }
                        }
                    }
                    if (scrollAxis == 1) h = 0f
                    if (scrollAxis == 2) v = 0f
                    actions.scroll(v, h)
                    velV = velV * 0.5f + v / dt * 0.5f
                    velH = velH * 0.5f + h / dt * 0.5f
                    lastScrollTime = now
                }
                else -> if (!swipeDone) {
                    swipe += Offset(dx / dp, dy / dp)
                    if (swipeAxis == 0 && swipe.getDistance() > 45f) swipeAxis = if (abs(swipe.x) > abs(swipe.y)) 2 else 1
                    if (swipeAxis == 2) {
                        // каждые ~70 dp — следующее окно
                        while (abs(swipe.x) > (if (altHeld) 70f else 45f)) {
                            val right = swipe.x > 0
                            if (!altHeld) { actions.keyDown("alt"); altHeld = true }
                            actions.key("tab", if (right) emptyList() else listOf("shift"))
                            actions.feedback(false)
                            swipe = Offset(swipe.x - (if (right) 70f else -70f), 0f)
                        }
                    } else if (swipeAxis == 1) {
                        if (swipe.y < 0) actions.key("tab", listOf("win")) else actions.key("d", listOf("win"))
                        actions.feedback(false)
                        swipeDone = true
                    }
                }
            }
        }

        // все пальцы сняты
        val duration = lastTime - start
        when {
            mode == Mode.Drag -> { actions.buttonUp(); actions.feedback(false) }
            !moved && cfg.tapToClick && duration < TAP_MS -> {
                actions.click(when (maxPointers) { 1 -> "left"; 2 -> "right"; else -> "middle" })
                actions.feedback(false)
            }
        }
        if (altHeld) actions.keyUp("alt")

        // инерция прокрутки
        if (maxPointers == 2 && moved && lastTime - lastScrollTime < 60 && (abs(velV) > 0.25f || abs(velH) > 0.25f)) {
            var vv = velV; var vh = velH
            fling = scope.launch {
                while (isActive && (abs(vv) > 0.03f || abs(vh) > 0.03f)) {
                    actions.scroll(vv * 16f, vh * 16f)
                    vv *= 0.94f; vh *= 0.94f
                    delay(16)
                }
            }
        }
    }
}

/** Ускорение: медленно — точно, быстро — далеко. Возвращает пиксели ПК на 1 dp пальца. */
private fun gain(speed: Float, cfg: PadConfig): Float {
    val t = ((speed - 0.05f) / (1.4f - 0.05f)).coerceIn(0f, 1f)
    val smooth = t * t * (3 - 2 * t)
    return 1.3f * cfg.sensitivity * (1f + cfg.acceleration * 3.5f * smooth)
}
