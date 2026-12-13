package com.mousetether.app

import android.content.Context
import com.mousetether.app.net.Proto
import com.mousetether.app.net.ServerInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Настройки приложения (SharedPreferences). */
class Settings(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("mousetether", Context.MODE_PRIVATE)

    /** Скорость курсора, множитель 0.3…3. */
    var sensitivity: Float
        get() = sp.getFloat("sens", 1f)
        set(v) = sp.edit().putFloat("sens", v.coerceIn(0.3f, 3f)).apply()
    /** Ускорение: 0 — линейно, 1 — сильно. */
    var acceleration: Float
        get() = sp.getFloat("accel", 0.6f)
        set(v) = sp.edit().putFloat("accel", v.coerceIn(0f, 1f)).apply()
    var scrollSpeed: Float
        get() = sp.getFloat("scroll", 1f)
        set(v) = sp.edit().putFloat("scroll", v.coerceIn(0.3f, 3f)).apply()
    /** «Естественная» прокрутка, как на тачпаде: пальцы тянут содержимое. */
    var naturalScroll: Boolean
        get() = sp.getBoolean("natural", true)
        set(v) = sp.edit().putBoolean("natural", v).apply()
    var tapToClick: Boolean
        get() = sp.getBoolean("tap", true)
        set(v) = sp.edit().putBoolean("tap", v).apply()
    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()
    /** Кнопки громкости телефона меняют громкость ПК. */
    var volumeKeys: Boolean
        get() = sp.getBoolean("volKeys", true)
        set(v) = sp.edit().putBoolean("volKeys", v).apply()
    var keepScreenOn: Boolean
        get() = sp.getBoolean("screenOn", true)
        set(v) = sp.edit().putBoolean("screenOn", v).apply()
    var port: Int
        get() = sp.getInt("port", Proto.DEFAULT_PORT)
        set(v) = sp.edit().putInt("port", v).apply()
    val discoveryPort get() = port + 1

    /** Постоянный идентификатор телефона для сервера. */
    val deviceId: String
        get() = sp.getString("deviceId", null) ?: UUID.randomUUID().toString().also { sp.edit().putString("deviceId", it).apply() }

    var lastServerKey: String?
        get() = sp.getString("lastServer", null)
        set(v) = sp.edit().putString("lastServer", v).apply()

    var lastServerId: String?
        get() = sp.getString("lastServerId", null)
        set(v) = sp.edit().putString("lastServerId", v).apply()

    /** Токен доступа, выданный сервером (по id сервера). */
    fun token(serverId: String): String? = sp.getString("token:$serverId", null)
    fun setToken(serverId: String, token: String) = sp.edit().putString("token:$serverId", token).apply()

    var manualServers: List<ServerInfo>
        get() = try {
            val arr = JSONArray(sp.getString("manual", "[]"))
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                ServerInfo(o.optString("name"), o.getString("host"), o.optInt("port", Proto.DEFAULT_PORT), o.optString("id"), ServerInfo.Source.Manual)
            }
        } catch (_: Exception) { emptyList() }
        set(list) {
            val arr = JSONArray()
            list.forEach { arr.put(JSONObject().put("name", it.name).put("host", it.host).put("port", it.port).put("id", it.id)) }
            sp.edit().putString("manual", arr.toString()).apply()
        }

    fun addManual(s: ServerInfo) {
        manualServers = (manualServers.filter { it.key != s.key } + s.copy(source = ServerInfo.Source.Manual, pairKey = null)).takeLast(20)
    }

    fun removeManual(key: String) {
        manualServers = manualServers.filter { it.key != key }
    }

    /** Запомнить имя и id сервера для ручной записи (после успешного подключения). */
    fun updateManual(key: String, name: String, id: String) {
        val list = manualServers
        if (list.none { it.key == key }) return
        manualServers = list.map { if (it.key == key) it.copy(name = name, id = id) else it }
    }
}
