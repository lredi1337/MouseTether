package com.mousetether.app.input

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/** Куда уходит набранное. */
interface KeySink {
    /** Обычный текст (может содержать \n). */
    fun text(s: String)
    /** Удалить n символов слева. */
    fun backspace(n: Int)
    /** Отдельная клавиша (enter, tab, стрелки…). */
    fun key(name: String)
    /** Символ, набранный при активных Ctrl/Alt/Win: true — обработан как сочетание. */
    fun comboChar(c: Char): Boolean
}

/**
 * Невидимое поле, которое принимает системную клавиатуру (Gboard, Samsung, SwiftKey…) со всеми её
 * возможностями: подсказки, свайп-набор, голосовой ввод, любая раскладка.
 *
 * Клавиатура правит свой внутренний текст (составление слова, автозамена), а мы после каждой правки
 * сравниваем его с тем, что уже ушло на ПК, и досылаем разницу: «стёрто N символов + новый хвост».
 */
class KeyboardCapture(context: Context) : View(context) {
    var sink: KeySink? = null
    private val handler = Handler(Looper.getMainLooper())
    private var editable: Editable = SpannableStringBuilder()
    private var sent = ""
    private var connection: Conn? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = editable.length
        outAttrs.initialSelEnd = editable.length
        return Conn().also { connection = it }
    }

    private val imm get() = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    fun show() {
        requestFocus()
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hide() {
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    /** Забыть набранное (после Enter, сочетания клавиш, слишком длинного буфера). */
    private fun reset() {
        editable.clear()
        sent = ""
        connection?.let { imm.restartInput(this) }
    }

    private var resetPosted = false
    private fun postReset() {
        if (resetPosted) return
        resetPosted = true
        handler.post { resetPosted = false; reset() }
    }

    /** Сравнить текст поля с отправленным и дослать разницу. */
    private fun sync() {
        val now = editable.toString()
        if (now == sent) return
        val s = sink ?: run { sent = now; return }
        var p = 0
        val max = minOf(now.length, sent.length)
        while (p < max && now[p] == sent[p]) p++
        // не режем суррогатную пару пополам
        if (p > 0 && Character.isHighSurrogate(now[p - 1])) p--
        val removed = sent.length - p
        val added = now.substring(p)
        // сочетание: один новый символ при активном модификаторе
        if (removed == 0 && added.length == 1 && s.comboChar(added[0])) {
            sent = now
            postReset()
            return
        }
        if (removed > 0) s.backspace(removed)
        if (added.isNotEmpty()) s.text(added)
        sent = now
        if (added.contains('\n') || now.length > 200) postReset()
    }

    private inner class Conn : BaseInputConnection(this@KeyboardCapture, true) {
        override fun getEditable(): Editable = this@KeyboardCapture.editable

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val r = super.commitText(text, newCursorPosition); sync(); return r
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val r = super.setComposingText(text, newCursorPosition); sync(); return r
        }

        override fun finishComposingText(): Boolean {
            val r = super.finishComposingText(); sync(); return r
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            val r = super.setComposingRegion(start, end); sync(); return r
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            // поле пустое (или стираем больше, чем знаем) — недостающее стираем прямо на ПК
            val cursor = Selection.getSelectionStart(editable).coerceAtLeast(0)
            val extra = (beforeLength - cursor).coerceAtLeast(0)
            val r = super.deleteSurroundingText(beforeLength, afterLength)
            sync()
            if (extra > 0) sink?.backspace(extra)
            return r
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> {
                    val cursor = Selection.getSelectionStart(editable)
                    if (cursor > 0) { editable.delete(cursor - 1, cursor); sync() } else sink?.backspace(1)
                }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { sink?.key("enter"); postReset() }
                KeyEvent.KEYCODE_FORWARD_DEL -> sink?.key("delete")
                KeyEvent.KEYCODE_TAB -> sink?.key("tab")
                KeyEvent.KEYCODE_ESCAPE -> sink?.key("esc")
                KeyEvent.KEYCODE_DPAD_LEFT -> sink?.key("left")
                KeyEvent.KEYCODE_DPAD_RIGHT -> sink?.key("right")
                KeyEvent.KEYCODE_DPAD_UP -> sink?.key("up")
                KeyEvent.KEYCODE_DPAD_DOWN -> sink?.key("down")
                KeyEvent.KEYCODE_MOVE_HOME -> sink?.key("home")
                KeyEvent.KEYCODE_MOVE_END -> sink?.key("end")
                else -> {
                    val c = event.unicodeChar
                    if (c != 0) {
                        val ch = c.toChar()
                        if (sink?.comboChar(ch) != true) sink?.text(ch.toString())
                    }
                }
            }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            sink?.key("enter"); postReset(); return true
        }
    }
}
