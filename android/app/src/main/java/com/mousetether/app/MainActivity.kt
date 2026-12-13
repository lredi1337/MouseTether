package com.mousetether.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
    /** Автоподключение к последнему ПК — один раз за запуск и только пока пользователь сам ничего не выбрал. */
    private val auto = mutableStateOf(true)
    /** Ссылка mousetether://, которую нужно подтвердить. */
    private val pendingLink = mutableStateOf<ServerInfo?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // приложение всегда тёмное — значки строки состояния светлые и в светлой теме телефона
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        settings = Settings(this)
        auto.value = savedInstanceState?.getBoolean("auto") ?: true
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) handleIntent(intent)

        setContent {
            MouseTetherTheme {
                val state by Remote.state.collectAsState()
                var showSettings by rememberSaveable { mutableStateOf(false) }
                var autoConnect by auto
                val link by pendingLink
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
                        settings, autoConnect = autoConnect,
                        onConnectStarted = { autoConnect = false },
                        onOpenSettings = { showSettings = true },
                    )
                }

                link?.let { l ->
                    AlertDialog(
                        onDismissRequest = { pendingLink.value = null },
                        title = { Text("Подключиться к компьютеру?") },
                        text = {
                            Text(
                                "${l.host}:${l.port}\n\nОткрывайте такие ссылки только из QR-кода вашей программы MouseTether: " +
                                    "всё, что вы наберёте, получит этот компьютер.",
                            )
                        },
                        confirmButton = { TextButton(onClick = { pendingLink.value = null; connectLink(l) }) { Text("Подключиться") } },
                        dismissButton = { TextButton(onClick = { pendingLink.value = null }) { Text("Отмена") } },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("auto", auto.value)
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
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return
        val port = if (uri.port in 1..65535) uri.port else Proto.DEFAULT_PORT
        val key = uri.getQueryParameter("k")?.takeIf { it.isNotBlank() }
        val s = ServerInfo(host, host, port, source = ServerInfo.Source.Manual, pairKey = key)
        auto.value = false
        // QR-код с ключом — это сопряжение, его подтверждает сам ключ. Ссылку без ключа или смену
        // уже подключённого компьютера (её мог подсунуть любой сайт) — спрашиваем.
        val switching = Remote.isConnected && (Remote.state.value as? Remote.State.Connected)?.server?.key != s.key
        if (key == null || switching) pendingLink.value = s else connectLink(s)
    }

    private fun connectLink(s: ServerInfo) {
        settings.addManual(s.copy(pairKey = null))
        Remote.connect(settings, s)
    }

    /** Кнопки громкости телефона управляют громкостью ПК, пока открыт тачпад. */
    @SuppressLint("RestrictedApi") // ложное срабатывание lint на ComponentActivity.dispatchKeyEvent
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
