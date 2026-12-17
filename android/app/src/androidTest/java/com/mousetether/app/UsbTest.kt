package com.mousetether.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import com.mousetether.app.input.KeyboardCapture
import com.mousetether.app.net.Remote
import com.mousetether.app.net.ServerInfo

/** Run against MouseTether.SelfTest --usb via adb reverse. No real desktop input. */
class UsbTest : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    private fun capture(view: View): KeyboardCapture? {
        if (view is KeyboardCapture) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            capture(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val settings = Settings(targetContext)
            Remote.connect(settings, ServerInfo("USB", "127.0.0.1", 49160))
            for (i in 1..150) {
                if (Remote.isConnected) break
                Thread.sleep(100)
            }
            check(Remote.isConnected) { "USB connection failed: " + Remote.state.value.javaClass.simpleName }
            settings.activePc = "test-profile-1"
            settings.sensitivity = 1.5f
            settings.activePc = "test-profile-2"
            settings.sensitivity = .5f
            settings.activePc = "test-profile-1"
            check(settings.sensitivity == 1.5f)
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                var field: KeyboardCapture? = null
                for (attempt in 1..50) {
                    runOnMainSync { field = capture(activity.window.decorView) }
                    if (field != null) break
                    Thread.sleep(100)
                }
                val keyboard = checkNotNull(field) { "Touchpad did not open" }
                runOnMainSync {
                    val ime = keyboard.onCreateInputConnection(EditorInfo())
                    ime.setComposingText("x".repeat(501), 1)
                    ime.commitText("я".repeat(4095) + "😀Z", 1)
                }
                Remote.keyDown("ctrl")
                runOnMainSync { activity.moveTaskToBack(true) }
                for (attempt in 1..50) {
                    var stopped = false
                    runOnMainSync {
                        stopped = (activity as MainActivity).lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED
                    }
                    if (stopped) break
                    Thread.sleep(100)
                }
                // Ctrl must be released before this motion, even without disposal.
                Remote.move(27f, -3f)
            } finally {
                runOnMainSync { activity.finish() }
                waitForIdleSync()
            }
            Remote.scroll(120f, 0f)
            Remote.key("pgdn")
            Remote.disconnect()
            for (i in 1..50) {
                if (Remote.state.value is Remote.State.Idle) break
                Thread.sleep(100)
            }
            check(Remote.state.value is Remote.State.Idle)
            result.putString("stream", "USB input sent")
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            Remote.disconnect()
            result.putString("stream", e.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
