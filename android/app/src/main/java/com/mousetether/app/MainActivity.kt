package com.mousetether.app

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.mousetether.app.net.Proto
import com.mousetether.app.net.Remote
import com.mousetether.app.net.ServerInfo
import com.mousetether.app.ui.MouseTetherTheme
import com.mousetether.app.ui.PadScreen
import com.mousetether.app.ui.ServersScreen
import com.mousetether.app.ui.SettingsScreen

class MainActivity : ComponentActivity() {

    private lateinit var settings: Settings
    private var padVisible = false
    /** Автоподключение к последнему ПК — один раз за запуск. */
    private var autoConnectDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        settings = Settings(this)
        autoConnectDone = savedInstanceState?.getBoolean("auto") ?: false
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) handleIntent(intent)

        setContent {
            MouseTetherTheme {
                val state by Remote.state.collectAsState()
                var showSettings by rememberSaveable { mutableStateOf(false) }
                var auto by rememberSaveable { mutableStateOf(!autoConnectDone) }
                val onPad = state is Remote.State.Connected || (state as? Remote.State.Connecting)?.attempt?.let { it > 0 } == true

                BackHandler(enabled = showSettings) { showSettings = false }

                DisposableEffect(onPad, showSettings) {
                    padVisible = onPad && !showSettings
                    if (padVisible && settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { }
                }

                when {
                    showSettings -> SettingsScreen(settings, onBack = { showSettings = false })
                    onPad -> PadScreen(settings, onOpenSettings = { showSettings = true })
                    else -> ServersScreen(
                        settings, autoConnect = auto,
                        onAutoConnected = { auto = false; autoConnectDone = true },
                        onOpenSettings = { showSettings = true },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("auto", autoConnectDone)
    }

    override fun onResume() {
        super.onResume()
        Remote.reconnectIfLost()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** mousetether://host:port?k=ключ — из QR-кода программы на ПК. */
    private fun handleIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "mousetether") return
        val host = uri.host ?: return
        val port = if (uri.port > 0) uri.port else Proto.DEFAULT_PORT
        val s = ServerInfo(host, host, port, source = ServerInfo.Source.Manual, pairKey = uri.getQueryParameter("k"))
        settings.addManual(s)
        if (port != settings.port) settings.port = port
        autoConnectDone = true
        Remote.connect(settings, s)
    }

    /** Кнопки громкости телефона управляют громкостью ПК, пока открыт тачпад. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (padVisible && settings.volumeKeys && Remote.isConnected &&
            (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) Remote.key(if (code == KeyEvent.KEYCODE_VOLUME_UP) "volup" else "voldown")
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
