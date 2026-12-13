package com.mousetether.app.net

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Протокол MouseTether v2 (см. protocol/PROTOCOL.md). */
object Proto {
    const val VERSION = 2
    const val MAGIC: Byte = 0xB8.toByte()
    const val HEADER_SIZE = 9
    const val TAG_LEN = 16
    const val PACKET_SIZE = HEADER_SIZE + 9 + TAG_LEN // 34

    const val TYPE_MOVE: Byte = 1
    const val TYPE_SCROLL: Byte = 2

    const val FRAME_JSON = 1
    const val FRAME_PACKET = 2
    /** Зашифрованный кадр: внутри — kind 1 или 2. */
    const val FRAME_SEALED = 3

    const val DEFAULT_PORT = 59120
    const val DEFAULT_DISCOVERY_PORT = 59121
    const val DISCOVER_REQUEST = "MOUSETETHER_DISCOVER 1"

    fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun fromB64(s: String?, len: Int): ByteArray? =
        try { s?.let { Base64.getDecoder().decode(it) }?.takeIf { it.size == len } } catch (_: IllegalArgumentException) { null }
}

/** Ключи одной сессии: proof — доказательство знания секрета, sas — код сверки для первого сопряжения. */
class SessionKeys(val c2s: ByteArray, val s2c: ByteArray, val udp: ByteArray, val proof: ByteArray, val sas: String)

/** Рукопожатие v2: ECDH P-256 + HKDF-SHA256. Токен и ключ из QR по сети не передаются. */
object Handshake {
    const val NONCE_LEN = 32
    const val PUB_LEN = 65
    const val MODE_TOKEN = "token"
    const val MODE_PAIR = "pair"
    const val MODE_NEW = "new"

    private val rnd = SecureRandom()
    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    fun commit(epk: ByteArray, nc: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { update(epk); digest(nc) }

    fun transcript(hello: ByteArray, challenge: ByteArray, epk: ByteArray, nc: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ByteBuffer.allocate(4).putInt(hello.size).array()); md.update(hello)
        md.update(ByteBuffer.allocate(4).putInt(challenge.size).array()); md.update(challenge)
        md.update(epk)
        return md.digest(nc)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** HKDF: extract(salt = хеш рукопожатия, ikm = dh ‖ psk), expand(info = "MouseTether v2 <mode> <label>"), до 32 байт. */
    fun derive(dh: ByteArray, mode: String, psk: String?, th: ByteArray): SessionKeys {
        val prk = hmac(th, dh + (psk?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)))
        fun exp(label: String, n: Int) = hmac(prk, "MouseTether v2 $mode $label".toByteArray(Charsets.US_ASCII) + byteArrayOf(1)).copyOf(n)
        val sasNum = (ByteBuffer.wrap(exp("sas", 4)).int.toLong() and 0xFFFFFFFFL) % 1_000_000
        val sas = String.format(Locale.ROOT, "%06d", sasNum).let { it.substring(0, 3) + " " + it.substring(3) }
        return SessionKeys(exp("c2s", 32), exp("s2c", 32), exp("udp", 32), hmac(exp("proof", 32), th), sas)
    }
}

/** Временный ключ ECDH P-256, новый на каждое соединение. */
class EcdhKey {
    private val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    val public: ByteArray = (kp.public as ECPublicKey).w.let { byteArrayOf(4) + fixed32(it.affineX) + fixed32(it.affineY) }

    /** Общий секрет (координата X). Исключение, если ключ сервера негодный. */
    fun agree(peer: ByteArray): ByteArray {
        require(peer.size == Handshake.PUB_LEN && peer[0] == 4.toByte()) { "bad point" }
        val point = ECPoint(BigInteger(1, peer.copyOfRange(1, 33)), BigInteger(1, peer.copyOfRange(33, 65)))
        val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, (kp.public as ECPublicKey).params))
        return KeyAgreement.getInstance("ECDH").run { init(kp.private); doPhase(pub, true); generateSecret() }
    }

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }
}

/** AES-256-GCM для TCP-кадров одного направления; nonce — счётчик кадров, AAD — 3 байта заголовка. */
class FrameCipher(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    private fun nonce(c: Long) = ByteBuffer.allocate(12).putInt(0).putLong(c).array()

    /** Готовый кадр kind=3 с innerKind и данными внутри. */
    fun seal(innerKind: Int, data: ByteArray): ByteArray {
        val len = 1 + data.size + Proto.TAG_LEN
        val head = byteArrayOf(Proto.FRAME_SEALED.toByte(), (len shr 8).toByte(), len.toByte())
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(counter++)))
        cipher.updateAAD(head)
        return head + cipher.doFinal(byteArrayOf(innerKind.toByte()) + data)
    }

    /** (innerKind, данные) или null, если кадр подделан. */
    fun open(head: ByteArray, payload: ByteArray, len: Int): Pair<Int, ByteArray>? {
        if (len < 1 + Proto.TAG_LEN) return null
        val pt = try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(counter)))
            cipher.updateAAD(head)
            cipher.doFinal(payload, 0, len)
        } catch (_: AEADBadTagException) { return null }
        counter++
        return (pt[0].toInt() and 0xFF) to pt.copyOfRange(1, pt.size)
    }
}

/** Пакет ввода: [magic][session][seq] ‖ AES-GCM(type, a, b) ‖ тег. Nonce = 8 нулей ‖ seq. */
class PacketCipher(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    fun seal(type: Byte, session: Int, seq: Int, a: Float, b: Float): ByteArray {
        val head = ByteBuffer.allocate(Proto.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN).put(Proto.MAGIC).putInt(session).putInt(seq).array()
        val pt = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN).put(type).putFloat(a).putFloat(b).array()
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putLong(0).putInt(seq).array()))
        cipher.updateAAD(head)
        return head + cipher.doFinal(pt)
    }
}
