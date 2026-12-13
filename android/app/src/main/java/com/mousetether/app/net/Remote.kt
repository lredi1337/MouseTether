package com.mousetether.app.net

import android.os.Build
import android.os.SystemClock
import com.mousetether.app.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Соединение с компьютером. Одно на всё приложение (переживает поворот экрана).
 * Клики и клавиши идут по TCP, движение и прокрутка — по UDP (или по TCP, если UDP не доходит).
 */
object Remote {

    sealed interface State {
        data object Idle : State
        data class Connecting(val server: ServerInfo, val attempt: Int = 0) : State
        data class Pending(val server: ServerInfo) : State
        data class Connected(val server: ServerInfo, val pcName: String, val udp: Boolean) : State
        /** retryable = false: компьютер сам отказал/отключил — без автоповтора. */
        data class Failed(val server: ServerInfo, val message: String, val retryable: Boolean = true) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private val _rtt = MutableStateFlow(-1)
    val rttMs: StateFlow<Int> = _rtt

    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MouseTether-io").apply { priority = Thread.MAX_PRIORITY } }

    // всё ниже меняется только в потоке io
    private var gen = 0
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var udp: DatagramSocket? = null
    private var session = 0
    private var motionOverTcp = false
    private var udpSent = 0L
    private var lastRx = 0L
    private var pinger: ScheduledFuture<*>? = null
    private var userClosed = false
    private var attemptNow = 0
    private val pingUdp = HashMap<Long, Long>() // ts пинга → сколько UDP было отправлено к тому моменту
    private var udpZeroPongs = 0
    private val queued = AtomicInteger(0)       // движений в очереди: если сеть встала, лишнее отбрасываем
    private val seq = AtomicInteger(0)
    private lateinit var settings: Settings

    val isConnected get() = _state.value is State.Connected

    fun connect(settings: Settings, server: ServerInfo) {
        this.settings = settings
        io.execute {
            closeLocked()
            userClosed = false
            open(server, 0)
        }
    }

    fun disconnect() {
        io.execute {
            userClosed = true
            sendJsonLocked(JSONObject().put("t", "releaseAll"))
            sendJsonLocked(JSONObject().put("t", "bye"))
            closeLocked()
            _state.value = State.Idle
        }
    }

    /** Переподключиться к последнему серверу, если связь пропала (например, после возврата в приложение). */
    fun reconnectIfLost() {
        val st = _state.value
        val server = when (st) { is State.Failed -> if (st.retryable) st.server else null; else -> null } ?: return
        if (::settings.isInitialized) connect(settings, server)
    }

    // ───────── ввод ─────────

    fun move(dx: Float, dy: Float) = motion(Proto.TYPE_MOVE, dx, dy)
    fun scroll(vertical: Float, horizontal: Float) = motion(Proto.TYPE_SCROLL, vertical, horizontal)

    private fun motion(type: Byte, a: Float, b: Float) {
        if (!isConnected) return
        if (queued.get() > 120) return
        queued.incrementAndGet()
        io.execute {
            queued.decrementAndGet()
            val p = Proto.packet(type, session, seq.incrementAndGet(), a, b)
            val u = udp
            if (!motionOverTcp && u != null) {
                try { u.send(DatagramPacket(p, p.size)); udpSent++ } catch (_: Exception) { switchToTcp() }
            } else sendFrameLocked(Proto.FRAME_PACKET, p)
        }
    }

    fun click(button: String = "left") = json(JSONObject().put("t", "btn").put("b", button).put("a", "click"))
    fun buttonDown(button: String = "left") = json(JSONObject().put("t", "btn").put("b", button).put("a", "down"))
    fun buttonUp(button: String = "left") = json(JSONObject().put("t", "btn").put("b", button).put("a", "up"))
    fun text(s: String) { if (s.isNotEmpty()) json(JSONObject().put("t", "text").put("s", s)) }
    fun key(k: String, mods: Collection<String> = emptyList()) =
        json(JSONObject().put("t", "key").put("k", k).put("m", JSONArray(mods.toList())))
    fun keyDown(k: String) = json(JSONObject().put("t", "keydown").put("k", k))
    fun keyUp(k: String) = json(JSONObject().put("t", "keyup").put("k", k))
    fun releaseAll() = json(JSONObject().put("t", "releaseAll"))

    private fun json(o: JSONObject) {
        if (!isConnected) return
        io.execute { sendJsonLocked(o) }
    }

    // ───────── соединение (поток io) ─────────

    private fun open(server: ServerInfo, attempt: Int) {
        val my = ++gen
        attemptNow = attempt
        _state.value = State.Connecting(server, attempt)
        _rtt.value = -1
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(server.host, server.port), 3000)
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            failOrRetry(my, server, attempt, "Компьютер не отвечает (${server.host}:${server.port}). Запущен ли MouseTether на ПК и в одной ли вы сети?")
            return
        }
        socket = s
        out = s.getOutputStream()
        lastRx = SystemClock.elapsedRealtime()
        motionOverTcp = server.host == "127.0.0.1" || server.host == "localhost"
        udpSent = 0
        udpZeroPongs = 0
        pingUdp.clear()
        val input = DataInputStream(BufferedInputStream(s.getInputStream(), 16384))
        Thread({ readLoop(my, server, input) }, "MouseTether-read").start()

        // токен отдаём только тому компьютеру, которому он выдан: по id, а по адресу — лишь если id неизвестен
        val token = if (server.id.isNotEmpty()) settings.token(server.id) else settings.token("addr:${server.key}")
        val hello = JSONObject()
            .put("t", "hello").put("proto", Proto.VERSION).put("app", "MouseTether-Android").put("ver", "1.1")
            .put("device", deviceName()).put("id", settings.deviceId)
        token?.let { hello.put("token", it) }
        server.pairKey?.let { hello.put("pair", it) }
        sendJsonLocked(hello)

        pinger = io.scheduleWithFixedDelay({
            if (gen != my) return@scheduleWithFixedDelay
            if (SystemClock.elapsedRealtime() - lastRx > 5000) { connectionLost(my, server, "нет ответа от компьютера"); return@scheduleWithFixedDelay }
            val ts = SystemClock.elapsedRealtime()
            pingUdp[ts] = udpSent
            if (pingUdp.size > 20) pingUdp.remove(pingUdp.keys.min())
            sendJsonLocked(JSONObject().put("t", "ping").put("ts", ts))
        }, 1000, 1000, TimeUnit.MILLISECONDS)
    }

    private fun readLoop(my: Int, server: ServerInfo, input: DataInputStream) {
        val buf = ByteArray(65536)
        var reason = "соединение закрыто"
        try {
            while (true) {
                val kind = input.readUnsignedByte()
                val len = input.readUnsignedShort()
                input.readFully(buf, 0, len)
                if (kind != Proto.FRAME_JSON) continue
                val msg = try { JSONObject(String(buf, 0, len, Charsets.UTF_8)) } catch (_: Exception) { continue }
                io.execute { if (gen == my) onMessage(my, server, msg) }
            }
        } catch (e: Exception) {
            reason = e.message ?: reason
        }
        io.execute { if (gen == my) connectionLost(my, server, reason) }
    }

    private fun onMessage(my: Int, server: ServerInfo, m: JSONObject) {
        lastRx = SystemClock.elapsedRealtime()
        when (m.optString("t")) {
            "pending" -> _state.value = State.Pending(server)
            "welcome" -> {
                session = m.optLong("session").toInt()
                val serverId = m.optString("id")
                val token = m.optString("token")
                if (token.isNotEmpty()) {
                    if (serverId.isNotEmpty()) settings.setToken(serverId, token)
                    settings.setToken("addr:${server.key}", token)
                }
                settings.lastServerKey = server.key
                if (serverId.isNotEmpty()) settings.lastServerId = serverId
                settings.updateManual(server.key, m.optString("name", server.name), serverId)
                if (!motionOverTcp) {
                    try {
                        udp = DatagramSocket().apply { connect(InetAddress.getByName(server.host), m.optInt("udpPort", server.port)) }
                    } catch (_: Exception) { motionOverTcp = true }
                }
                val pcName = m.optString("name", server.name)
                _state.value = State.Connected(server.copy(name = pcName, id = serverId, pairKey = null), pcName, !motionOverTcp)
            }
            "pong" -> {
                val ts = m.optLong("ts")
                _rtt.value = (SystemClock.elapsedRealtime() - ts).toInt().coerceAtLeast(0)
                // UDP режется (брандмауэр, изоляция клиентов) — движение по TCP.
                // Сравниваем с числом пакетов, отправленных ДО этого пинга, и ждём двух подтверждений подряд.
                val sentBefore = pingUdp.remove(ts)
                if (!motionOverTcp && sentBefore != null && sentBefore >= 15) {
                    if (m.optLong("udp", -1) == 0L) { if (++udpZeroPongs >= 2) switchToTcp() } else udpZeroPongs = 0
                }
            }
            "error" -> {
                val msg = when (m.optString("code")) {
                    "denied" -> "Компьютер не разрешил подключение."
                    "kicked" -> "Отключено на компьютере."
                    "proto" -> "Версии приложения и программы на ПК не совпадают. Обновите обе."
                    else -> m.optString("msg", "Ошибка")
                }
                userClosed = true
                closeLocked()
                _state.value = State.Failed(server, msg, retryable = false)
            }
        }
    }

    private fun connectionLost(my: Int, server: ServerInfo, reason: String) {
        if (gen != my) return
        val st = _state.value
        val wasConnected = st is State.Connected
        // переподключаемся к актуальным данным (имя и id из welcome)
        val target = if (st is State.Connected) st.server else server.copy(pairKey = null)
        closeLocked() // меняет gen, поэтому дальше передаём уже новый
        if (userClosed) return
        if (wasConnected) open(target, 1)
        else failOrRetry(gen, server, attemptNow, "Связь прервалась: $reason")
    }

    private fun switchToTcp() {
        if (motionOverTcp) return
        motionOverTcp = true
        (_state.value as? State.Connected)?.let { _state.value = it.copy(udp = false) }
    }

    /** Автоповтор: после обрыва — до 4 попыток с паузой. */
    private fun failOrRetry(my: Int, server: ServerInfo, attempt: Int, msg: String) {
        if (gen != my) return
        if (attempt in 1..3 && !userClosed) {
            _state.value = State.Connecting(server, attempt)
            io.schedule({ if (gen == my && !userClosed) open(server, attempt + 1) }, 1000L * attempt, TimeUnit.MILLISECONDS)
        } else _state.value = State.Failed(server, msg)
    }

    private fun sendJsonLocked(o: JSONObject) {
        val b = o.toString().toByteArray(Charsets.UTF_8)
        sendFrameLocked(Proto.FRAME_JSON, b)
    }

    private fun sendFrameLocked(kind: Int, data: ByteArray) {
        val o = out ?: return
        if (data.size > 65535) return
        val f = ByteArray(3 + data.size)
        f[0] = kind.toByte(); f[1] = (data.size shr 8).toByte(); f[2] = data.size.toByte()
        System.arraycopy(data, 0, f, 3, data.size)
        try { o.write(f); o.flush() } catch (_: Exception) { val g = gen; io.execute { if (gen == g) socket?.close() } }
    }

    private fun closeLocked() {
        gen++
        pinger?.cancel(false); pinger = null
        try { socket?.close() } catch (_: Exception) {}
        try { udp?.close() } catch (_: Exception) {}
        socket = null; out = null; udp = null
        _rtt.value = -1
    }

    private fun deviceName(): String {
        val m = Build.MODEL ?: "Android"
        val b = Build.MANUFACTURER ?: ""
        return if (m.startsWith(b, ignoreCase = true)) m else "${b.replaceFirstChar { it.uppercase() }} $m"
    }
}
