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
import com.mousetether.app.DeliveryMonitor
import com.mousetether.app.textChunks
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
        /** code — код сверки: тот же должен быть в окне на ПК, иначе соединение подменено. */
        data class Pending(val server: ServerInfo, val code: String) : State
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
    @Volatile private var gen = 0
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
    private var delivery = DeliveryMonitor()
    private data class Motion(val generation: Int, val type: Byte, var a: Float, var b: Float)
    private val motionLock = Any()
    private var pending: Motion? = null
    private val seq = AtomicInteger(0)
    private lateinit var settings: Settings

    // рукопожатие и шифрование (протокол v2)
    private var ecdh: EcdhKey? = null
    private var nc: ByteArray? = null
    private var helloBytes: ByteArray? = null
    private var tx: FrameCipher? = null
    @Volatile private var rx: FrameCipher? = null // читает поток чтения
    private var packets: PacketCipher? = null
    private var sas = ""
    private var authMode = ""
    /** Вход по токену не прошёл — следующая попытка как новое устройство (с подтверждением на ПК). */
    private var skipToken = false

    val isConnected get() = _state.value is State.Connected

    fun connect(settings: Settings, server: ServerInfo) {
        this.settings = settings
        io.execute {
            closeLocked()
            userClosed = false
            skipToken = false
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
        synchronized(motionLock) {
            val previous = pending
            val limit = if (type == Proto.TYPE_MOVE) 4000f else 12000f
            if (previous != null && previous.generation == gen && previous.type == type &&
                kotlin.math.abs(previous.a + a) <= limit && kotlin.math.abs(previous.b + b) <= limit) {
                previous.a += a
                previous.b += b
                return
            }
            val item = Motion(gen, type, a, b)
            pending = item
            io.execute {
                synchronized(motionLock) { if (pending === item) pending = null }
                if (item.generation == gen && isConnected) sendMotion(type, item.a, item.b)
            }
        }
    }

    private fun sendMotion(type: Byte, a: Float, b: Float) {
        val pc = packets ?: return
        val n = seq.incrementAndGet()
        if (n == 0) { socket?.close(); return }
        val packet = pc.seal(type, session, n, a, b)
        val u = udp
        if (!motionOverTcp && u != null) {
            try {
                u.send(DatagramPacket(packet, packet.size))
                udpSent++
                return
            } catch (_: Exception) { switchToTcp() }
        }
        sendFrameLocked(Proto.FRAME_PACKET, packet)
    }

    fun click(button: String = "left") = json(JSONObject().put("t", "btn").put("b", button).put("a", "click"))
    fun buttonDown(button: String = "left") = json(JSONObject().put("t", "btn").put("b", button).put("a", "down"))
    fun buttonUp(button: String = "left") = json(JSONObject().put("t", "btn").put("b", button).put("a", "up"))
    fun text(s: String) { s.textChunks().forEach { json(JSONObject().put("t", "text").put("s", it)) } }
    fun key(k: String, mods: Collection<String> = emptyList()) =
        json(JSONObject().put("t", "key").put("k", k).put("m", JSONArray(mods.toList())))
    fun keyDown(k: String) = json(JSONObject().put("t", "keydown").put("k", k))
    fun keyUp(k: String) = json(JSONObject().put("t", "keyup").put("k", k))
    fun releaseAll() = json(JSONObject().put("t", "releaseAll"))

    private fun json(o: JSONObject) {
        if (!isConnected) return
        synchronized(motionLock) {
            pending = null // preserve ordering across clicks and keys
            val expected = gen
            io.execute { if (gen == expected && isConnected) sendJsonLocked(o) }
        }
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
        delivery = DeliveryMonitor()
        pingUdp.clear()
        val input = DataInputStream(BufferedInputStream(s.getInputStream(), 16384))
        Thread({ readLoop(my, server, input) }, "MouseTether-read").start()

        // hello несёт только обязательство на ключ ECDH; токен и ключ из QR по сети не идут никогда
        val key = EcdhKey()
        val nonce = Handshake.random(Handshake.NONCE_LEN)
        ecdh = key; nc = nonce
        val hello = JSONObject()
            .put("t", "hello").put("proto", Proto.VERSION).put("app", "MouseTether-Android").put("ver", "2.0")
            .put("device", deviceName()).put("id", settings.deviceId)
            .put("commit", Proto.b64(Handshake.commit(key.public, nonce)))
            .toString().toByteArray(Charsets.UTF_8)
        helloBytes = hello
        sendFrameLocked(Proto.FRAME_JSON, hello)

        pinger = io.scheduleWithFixedDelay({
            if (gen != my) return@scheduleWithFixedDelay
            if (SystemClock.elapsedRealtime() - lastRx > 5000) { connectionLost(my, server, "нет ответа от компьютера"); return@scheduleWithFixedDelay }
            if (tx == null) return@scheduleWithFixedDelay // до рукопожатия пингов нет
            val ts = SystemClock.elapsedRealtime()
            pingUdp[ts] = udpSent
            if (pingUdp.size > 20) pingUdp.remove(pingUdp.keys.min())
            sendJsonLocked(JSONObject().put("t", "ping").put("ts", ts))
        }, 1000, 1000, TimeUnit.MILLISECONDS)
    }

    private fun readLoop(my: Int, server: ServerInfo, input: DataInputStream) {
        val buf = ByteArray(65536)
        var reason = "соединение закрыто"
        var sealedSeen = false
        try {
            while (true) {
                val kind = input.readUnsignedByte()
                val len = input.readUnsignedShort()
                input.readFully(buf, 0, len)
                val data: ByteArray
                if (kind == Proto.FRAME_SEALED) {
                    val head = byteArrayOf(kind.toByte(), (len shr 8).toByte(), len.toByte())
                    val opened = rx?.open(head, buf, len) ?: throw java.io.IOException("кадр не прошёл проверку подлинности")
                    sealedSeen = true
                    if (opened.first != Proto.FRAME_JSON) continue
                    data = opened.second
                } else {
                    // открытые кадры — только до первого зашифрованного (challenge, error)
                    if (sealedSeen) throw java.io.IOException("незашифрованный кадр")
                    if (kind != Proto.FRAME_JSON) continue
                    data = buf.copyOf(len)
                }
                val msg = try { JSONObject(String(data, Charsets.UTF_8)) } catch (_: Exception) { continue }
                io.execute { if (gen == my) onMessage(my, server, msg, data) }
            }
        } catch (e: Exception) {
            reason = e.message ?: reason
        }
        io.execute { if (gen == my) connectionLost(my, server, reason) }
    }

    private fun onMessage(my: Int, server: ServerInfo, m: JSONObject, raw: ByteArray) {
        lastRx = SystemClock.elapsedRealtime()
        val t = m.optString("t")
        // до рукопожатия принимаем только challenge и error; всё остальное — лишь зашифрованным
        if (tx == null && t != "challenge" && t != "error") return
        when (t) {
            "challenge" -> onChallenge(my, server, m, raw)
            "pending" -> _state.value = State.Pending(server, sas)
            "welcome" -> {
                session = m.optLong("session").toInt()
                seq.set(0)
                skipToken = false
                val serverId = m.optString("id")
                val token = m.optString("token")
                if (token.isNotEmpty() && serverId.isNotEmpty()) settings.setToken(serverId, token)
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
                if (!motionOverTcp && sentBefore != null && delivery.lost(sentBefore, m.optLong("udp", -1))) {
                    switchToTcp()
                }
            }
            "error" -> {
                val code = m.optString("code")
                // токен не подошёл (устройство забыто на ПК или ключ сменён) — один раз пробуем как новое устройство
                if (code == "auth" && authMode == Handshake.MODE_TOKEN && !skipToken) {
                    skipToken = true
                    closeLocked()
                    open(server, attemptNow)
                    return
                }
                val msg = when (code) {
                    "auth" -> if (authMode == Handshake.MODE_PAIR) "QR-код устарел. Откройте QR-код на компьютере заново и отсканируйте его."
                              else "Не удалось установить защищённое соединение с компьютером."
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

    /**
     * Ответ сервера на hello: его ключ ECDH и nonce. Раскрываем свой ключ и доказываем знание секрета —
     * токена этого компьютера (по его id), ключа из QR или ничего (новое устройство: сверка кода на экранах).
     * Сразу после auth всё идёт зашифрованным.
     */
    private fun onChallenge(my: Int, server: ServerInfo, m: JSONObject, raw: ByteArray) {
        val key = ecdh ?: return
        val nonce = nc ?: return
        val hello = helloBytes ?: return
        ecdh = null
        val serverId = m.optString("id")
        val epkS = Proto.fromB64(m.optString("epk"), Handshake.PUB_LEN)
        if (m.optInt("proto") != Proto.VERSION || serverId.isEmpty() || epkS == null) {
            closeLocked()
            _state.value = State.Failed(server, "Компьютер ответил непонятно. Обновите MouseTether на ПК.")
            return
        }
        val token = if (skipToken) null else settings.token(serverId)
        val pairKey = server.pairKey?.takeIf { m.optBoolean("pair") }
        val (mode, psk) = when {
            token != null -> Handshake.MODE_TOKEN to token
            pairKey != null -> Handshake.MODE_PAIR to pairKey
            else -> Handshake.MODE_NEW to null
        }
        val keys = try {
            Handshake.derive(key.agree(epkS), mode, psk, Handshake.transcript(hello, raw, key.public, nonce))
        } catch (_: Exception) {
            closeLocked()
            _state.value = State.Failed(server, "Не удалось установить защищённое соединение с компьютером.")
            return
        }
        authMode = mode
        sas = keys.sas
        rx = FrameCipher(keys.s2c) // до отправки auth: ответ сервера уже будет зашифрован
        sendJsonLocked(JSONObject().put("t", "auth").put("mode", mode)
            .put("epk", Proto.b64(key.public)).put("nc", Proto.b64(nonce)).put("proof", Proto.b64(keys.proof)))
        tx = FrameCipher(keys.c2s)
        packets = PacketCipher(keys.udp)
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

    /** После рукопожатия кадр уходит зашифрованным (kind=3), до него — как есть (только hello и auth). */
    private fun sendFrameLocked(kind: Int, data: ByteArray) {
        val o = out ?: return
        if (data.size > 65535 - 17) return
        val c = tx
        val f = if (c != null) c.seal(kind, data) else ByteArray(3 + data.size).also {
            it[0] = kind.toByte(); it[1] = (data.size shr 8).toByte(); it[2] = data.size.toByte()
            System.arraycopy(data, 0, it, 3, data.size)
        }
        try { o.write(f); o.flush() } catch (_: Exception) { val g = gen; io.execute { if (gen == g) socket?.close() } }
    }

    private fun closeLocked() {
        gen++
        pinger?.cancel(false); pinger = null
        try { socket?.close() } catch (_: Exception) {}
        try { udp?.close() } catch (_: Exception) {}
        socket = null; out = null; udp = null
        ecdh = null; nc = null; helloBytes = null; tx = null; rx = null; packets = null
        _rtt.value = -1
    }

    private fun deviceName(): String {
        val m = Build.MODEL ?: "Android"
        val b = Build.MANUFACTURER ?: ""
        return if (m.startsWith(b, ignoreCase = true)) m else "${b.replaceFirstChar { it.uppercase() }} $m"
    }
}
