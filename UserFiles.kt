package com.lev.expressive

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.File

// Свои файлы пользователя: шрифт и звук клавиш (копируются в память приложения)
object UserFiles {
    const val FONT = "font_custom"

    // скопировать выбранный файл; false — если слишком большой или не прочитался
    fun copy(ctx: Context, uri: Uri, name: String, maxBytes: Int): Boolean {
        return try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                    if (buf.size() > maxBytes) return false
                }
                buf.toByteArray()
            } ?: return false
            val tmp = File(ctx.filesDir, "$name.tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(File(ctx.filesDir, name))
        } catch (e: Exception) { false }
    }

    fun displayName(ctx: Context, uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0).substringBeforeLast('.').take(24)
            }
        } catch (e: Exception) {}
        return "Мой"
    }

    // это правда шрифт?
    fun isFont(ctx: Context): Boolean =
        try { Typeface.Builder(File(ctx.filesDir, FONT)).build() != null } catch (e: Exception) { false }

    fun dataUrl(ctx: Context, name: String, mime: String): String {
        val f = File(ctx.filesDir, name)
        if (!f.exists()) return ""
        return "data:$mime;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
    }
}
