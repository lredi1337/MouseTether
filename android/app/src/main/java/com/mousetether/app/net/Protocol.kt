package com.mousetether.app.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Протокол MouseTether v1 (см. protocol/PROTOCOL.md). */
object Proto {
    const val VERSION = 1
    const val MAGIC: Byte = 0xB7.toByte()
    const val PACKET_SIZE = 18

    const val TYPE_MOVE: Byte = 1
    const val TYPE_SCROLL: Byte = 2

    const val FRAME_JSON = 1
    const val FRAME_PACKET = 2

    const val DEFAULT_PORT = 59120
    const val DEFAULT_DISCOVERY_PORT = 59121
    const val DISCOVER_REQUEST = "MOUSETETHER_DISCOVER 1"

    fun packet(type: Byte, session: Int, seq: Int, a: Float, b: Float): ByteArray {
        val p = ByteArray(PACKET_SIZE)
        ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC).put(type).putInt(session).putInt(seq).putFloat(a).putFloat(b)
        return p
    }
}
