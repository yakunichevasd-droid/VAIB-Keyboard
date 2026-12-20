package com.lev.expressive

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.io.File

// Экран PRIMM: включение клавиатуры, выбор, проверка, фон. Дизайн — assets/app.html
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var loaded = false
    private var fromKeyboard = false
    private val prefs by lazy { getSharedPreferences("kb", Context.MODE_PRIVATE) }
    private val sound by lazy { KeySound(this) }
    private val main = Handler(Looper.getMainLooper())

    private val night get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = Color.parseColor(Palette.colors(this, night)["bg"])
        paintSystemBars(bg)

        web = WebView(this)
        web.setBackgroundColor(bg)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.isVerticalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.addJavascriptInterface(AppBridge(), "App")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                loaded = true; refresh()
                // открыли кнопкой настроек на клавиатуре — сразу вкладка "Настройки"
                if (startTab != null) { web.evaluateJavascript("openTab('$startTab', true)", null); startTab = null }
            }
        }
        web.loadUrl("file:///android_asset/app.html")
        setContentView(web)

        // открыли из настроек клавиатуры — сразу показываем выбор фото
        if (savedInstanceState == null) {
            val pick = intent.getStringExtra("pick") ?: if (intent.getBooleanExtra("pickBg", false)) "bg" else null
            if (pick == "settings") startTab = "settings"
            else if (pick != null) {
                fromKeyboard = true
                when (pick) {
                    "font" -> pickFile(REQ_FONT); "sound" -> pickFile(REQ_SOUND)
                    "mic" -> requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    else -> pickImage()
                }
            }
        }
    }

    // «назад»: сначала листаем внутри приложения (раздел настроек → настройки → главная), потом выходим
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!loaded) { super.onBackPressed(); return }
        web.evaluateJavascript("(window.appBack && appBack()) ? 'y' : 'n'") { r -> if (r != "\"y\"") finish() }
    }

    // статус-бар и панель навигации в цвет фона
    @Suppress("DEPRECATION")
    private fun paintSystemBars(bg: Int) {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility = if (night) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onDestroy() { sound.release(); super.onDestroy() }

    // закрылось окно выбора клавиатуры — обновляем шаги
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { refresh(); main.postDelayed({ refresh() }, 400) }
    }

    private var startTab: String? = null

    private fun refresh() { if (loaded) web.evaluateJavascript("refresh()", null) }

    private fun isEnabled(): Boolean =
        getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }

    private fun isDefault(): Boolean {
        // Android 14+: спрашиваем систему напрямую; на старых — через настройку
        if (Build.VERSION.SDK_INT >= 34) {
            val cur = getSystemService(InputMethodManager::class.java).currentInputMethodInfo
            if (cur != null) return cur.packageName == packageName
        }
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
        return id.startsWith("$packageName/")
    }

    inner class AppBridge {
        @JavascriptInterface
        fun theme(): String = JSONObject()
            .put("light", JSONObject(Palette.colors(this@MainActivity, false)))
            .put("dark", JSONObject(Palette.colors(this@MainActivity, true)))
            .put("night", night).toString()

        @JavascriptInterface fun enabled(): Boolean = isEnabled()
        @JavascriptInterface fun isDefault(): Boolean = this@MainActivity.isDefault()
        @JavascriptInterface fun hasBg(): Boolean = File(filesDir, "bg.jpg").exists()
        @JavascriptInterface fun version(): String =
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""

        @JavascriptInterface
        fun openEnable() { main.post { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) } }

        @JavascriptInterface
        fun openPicker() { main.post { getSystemService(InputMethodManager::class.java).showInputMethodPicker() } }

        @JavascriptInterface
        fun pickBg() { main.post { pickImage() } }

        @JavascriptInterface
        fun clearBg() {
            File(filesDir, "bg.jpg").delete()
            getSharedPreferences("kb", Context.MODE_PRIVATE).edit().putLong("bgVer", System.currentTimeMillis()).apply()
            main.post { refresh() }
        }

        // показать клавиатуру для поля "Попробуй" (на некоторых телефонах сама не открывается)
        @JavascriptInterface
        fun showKeyboard() {
            main.post {
                web.requestFocus()
                getSystemService(InputMethodManager::class.java).showSoftInput(web, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        // ---- общее хранилище (статистика и т.п.): видно и клавиатуре, и приложению ----
        @JavascriptInterface fun getKV(k: String): String = prefs.getString("kv_$k", "") ?: ""
        @JavascriptInterface fun setKV(k: String, v: String) { prefs.edit().putString("kv_$k", v).apply() }
        @JavascriptInterface fun copyText(t: String) {
            runOnUiThread {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("PRIMM", t))
                Toast.makeText(this@MainActivity, "Код темы скопирован", Toast.LENGTH_SHORT).show()
            }
        }
        @JavascriptInterface fun readClip(): String = try {
            getSystemService(android.content.ClipboardManager::class.java).primaryClip
                ?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        } catch (e: Exception) { "" }
        // ссылка на GitHub (предложить тему в галерею)
        @JavascriptInterface fun openUrl(u: String) {
            if (!u.startsWith("https://github.com/NFT-BOBRS/")) return
            try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
        }
        @JavascriptInterface fun share(t: String) {
            runOnUiThread {
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), "Поделиться темой PRIMM"))
            }
        }

        // ---- настройки: общие для клавиатуры и приложения ----
        @JavascriptInterface fun getCfg(): String = prefs.getString("cfg", "") ?: ""
        @JavascriptInterface fun setCfg(v: String) { prefs.edit().putString("cfg", v).apply() }

        // ---- то же, что у клавиатуры: настройки внутри приложения работают так же ----
        @JavascriptInterface fun bgVersion(): Long = prefs.getLong("bgVer", 0)
        @JavascriptInterface fun getBg(): String = UserFiles.dataUrl(this@MainActivity, "bg.jpg", "image/jpeg")
        @JavascriptInterface fun fontVersion(): Long = prefs.getLong("fontVer", 0)
        @JavascriptInterface fun fontName(): String = prefs.getString("fontName", "") ?: ""
        @JavascriptInterface fun getFont(): String = UserFiles.dataUrl(this@MainActivity, UserFiles.FONT, "font/ttf")
        @JavascriptInterface fun soundName(): String = prefs.getString("soundName", "") ?: ""
        @JavascriptInterface fun pickFont() { main.post { pickFile(REQ_FONT) } }
        @JavascriptInterface fun pickSound() { main.post { pickFile(REQ_SOUND) } }
        @JavascriptInterface fun setSound(pack: String, vol: Float) { main.post { sound.set(pack, vol) } }
        @JavascriptInterface fun click(kind: Int, force: Boolean) { sound.play(kind, force) }
        @JavascriptInterface
        fun clearFont() {
            File(filesDir, UserFiles.FONT).delete()
            prefs.edit().putLong("fontVer", System.currentTimeMillis()).remove("fontName").apply()
            main.post { refresh() }
        }
        @JavascriptInterface
        fun clearSound() {
            File(filesDir, KeySound.CUSTOM).delete()
            prefs.edit().remove("soundName").apply()
            main.post { refresh() }
        }

        @JavascriptInterface
        fun haptic() { main.post { web.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) } }
    }

    // выбрать файл шрифта (.ttf/.otf) или звука
    private fun pickFile(req: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
        if (req == REQ_SOUND) i.type = "audio/*" else {
            i.type = "*/*"
            i.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf",
                "application/vnd.ms-opentype", "application/font-sfnt", "application/octet-stream"))
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, req)
    }

    private fun pickImage() {
        val i = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
        else Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_BG)
    }

    @Deprecated("Deprecated in Java")
    // разрешили микрофон для голосового ввода — возвращаемся туда, где печатали
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        val ok = grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        android.widget.Toast.makeText(this, if (ok) "Микрофон готов — нажми 🎤 на клавиатуре" else "Без микрофона голосовой ввод не работает",
            android.widget.Toast.LENGTH_LONG).show()
        if (fromKeyboard) finish()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FONT || requestCode == REQ_SOUND) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                val name = UserFiles.displayName(this, uri)
                if (requestCode == REQ_FONT) {
                    val ok = UserFiles.copy(this, uri, UserFiles.FONT, 10 shl 20) && UserFiles.isFont(this)
                    if (ok) {
                        prefs.edit().putLong("fontVer", System.currentTimeMillis()).putString("fontName", name).apply()
                        Toast.makeText(this, "Шрифт «$name» добавлен", Toast.LENGTH_SHORT).show()
                    } else {
                        File(filesDir, UserFiles.FONT).delete()
                        Toast.makeText(this, "Это не шрифт или он больше 10 МБ (нужен .ttf или .otf)", Toast.LENGTH_LONG).show()
                    }
                } else {
                    val ok = UserFiles.copy(this, uri, KeySound.CUSTOM, 1 shl 20)
                    if (ok) {
                        prefs.edit().putString("soundName", name).apply()
                        Toast.makeText(this, "Звук «$name» добавлен", Toast.LENGTH_SHORT).show()
                    } else Toast.makeText(this, "Звук должен быть коротким — до 1 МБ", Toast.LENGTH_LONG).show()
                }
            }
            if (fromKeyboard) finish() else refresh()
            return
        }
        if (requestCode != REQ_BG) return
        val uri = data?.data
        if (resultCode == RESULT_OK && uri != null) {
            try {
                saveBackground(this, uri)
                Toast.makeText(this, "Фон установлен", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Не получилось открыть фото", Toast.LENGTH_SHORT).show()
            }
        }
        if (fromKeyboard) finish() else refresh()
    }

    companion object {
        private const val REQ_BG = 7
        private const val REQ_FONT = 8
        private const val REQ_SOUND = 9
        private const val REQ_MIC = 10

        // уменьшаем фото (до 1440px) и сохраняем в память приложения
        fun saveBackground(ctx: Context, uri: Uri) {
            val src = ImageDecoder.createSource(ctx.contentResolver, uri)
            val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val scale = minOf(1f, 1440f / maxOf(w, h))
                decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            }
            File(ctx.filesDir, "bg.jpg").outputStream().use {
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, it)
            }
            ctx.getSharedPreferences("kb", Context.MODE_PRIVATE).edit()
                .putLong("bgVer", System.currentTimeMillis()).apply()
        }
    }
}
