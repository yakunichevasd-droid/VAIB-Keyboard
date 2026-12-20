package com.lev.expressive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import java.io.File

// Звук клавиш: SoundPool — самая маленькая задержка звука в Android.
// Наборы лежат в assets/sounds, свой звук — в памяти приложения (sound_custom).
class KeySound(private val ctx: Context) {
    private val pool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        ).build()
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private var id = 0
    private var pack = ""
    private var customVer = 0L
    private var volume = 0.6f

    fun set(newPack: String, vol: Float) {
        volume = vol.coerceIn(0f, 1f)
        val ver = File(ctx.filesDir, CUSTOM).lastModified()
        if (newPack == pack && (newPack != "custom" || ver == customVer)) return
        pack = newPack
        if (id != 0) pool.unload(id)
        id = 0
        try {
            id = when {
                newPack == "off" -> 0
                newPack == "custom" -> {
                    customVer = ver
                    val f = File(ctx.filesDir, CUSTOM)
                    if (f.exists()) pool.load(f.path, 1) else 0
                }
                else -> ctx.assets.openFd("sounds/$newPack.wav").use { pool.load(it, 1) }
            }
        } catch (e: Exception) { id = 0 }
    }

    // kind: 0 — буква, 1 — пробел (ниже), 2 — стирание (выше)
    fun play(kind: Int, force: Boolean = false) {
        if (id == 0 || volume <= 0f) return
        // в беззвучном режиме телефона молчим (кроме проверки звука в настройках)
        if (!force && audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val rate = when (kind) { 1 -> 0.86f; 2 -> 1.14f; else -> 1f }
        pool.play(id, volume, volume, 1, 0, rate)
    }

    fun release() = pool.release()

    companion object { const val CUSTOM = "sound_custom" }
}
