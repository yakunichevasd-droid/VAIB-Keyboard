package com.lev.expressive

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.util.Base64
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import java.io.File
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.os.HandlerThread
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

class KeyboardService : InputMethodService() {

    private var web: WebView? = null
    private var loaded = false
    private val main = Handler(Looper.getMainLooper())
    private lateinit var clipboard: ClipboardManager
    private val clips = mutableListOf<String>()
    private var lastSeen: String? = null
    private var lastClipTime = 0L
    private val prefs by lazy { getSharedPreferences("kb", Context.MODE_PRIVATE) }
    private val sound by lazy { KeySound(this) }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { grabClip() }

    override fun onCreate() {
        super.onCreate()
        clipboard = getSystemService(ClipboardManager::class.java)
        loadClips()
        clipboard.addPrimaryClipChangedListener(clipListener)
        // клавиатура рисуется видеокартой (на некоторых прошивках, например MIUI, это не всегда включено само)
        window.window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        edgeToEdge()
        // готовим клавиатуру заранее, чтобы при первом открытии она уже была нарисована
        web = buildWeb()
    }

    private val bkPending = java.util.concurrent.atomic.AtomicInteger(0)

    // Вопросы приложению ("что перед курсором") задаём в отдельном потоке и не чаще раза в 25 мс.
    // Раньше это делалось 2 раза на каждую букву прямо в главном потоке — если приложение было занято
    // (Telegram грузит чат, браузер — страницу), клавиатура "зависала" до 2 секунд.
    private val readerThread = HandlerThread("primm-read").apply { start() }
    private val reader = Handler(readerThread.looper)
    private val wordRe = Regex("[\\p{L}'-]+$")
    private val prevRe = Regex("([\\p{L}'-]+)[ ,;:]+$")
    private val refreshTask = Runnable {
        val ic = currentInputConnection
        val ei = currentInputEditorInfo
        val before = try { ic?.getTextBeforeCursor(64, 0)?.toString() ?: "" } catch (e: Exception) { "" }
        val word = wordRe.find(before)?.value ?: ""
        val prev = prevRe.find(before.substring(0, before.length - word.length))?.groupValues?.get(1) ?: ""
        val caps = ic != null && ei != null && ei.inputType != 0 &&
            TextUtils.getCapsMode(before, before.length, ei.inputType) != 0
        main.post {
            js("onWord(${JSONObject.quote(word)},${JSONObject.quote(prev)},${JSONObject.quote(before)})")
            js("autoCaps($caps)")
        }
    }
    private fun refreshField(delay: Long = 25) {
        reader.removeCallbacks(refreshTask)
        reader.postDelayed(refreshTask, delay)
    }
    private var translator: Translator? = null
    private var trPair = ""

    override fun onDestroy() {
        tiltStop()
        voiceStop(); sr?.destroy(); sr = null
        sound.release()
        main.removeCallbacksAndMessages(null)
        web?.destroy()
        readerThread.quitSafely()
        translator?.close()
        clipboard.removePrimaryClipChangedListener(clipListener)
        super.onDestroy()
    }

    // ---------- вид клавиатуры: WebView с keyboard.html ----------

    private var container: FrameLayout? = null

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWeb(): WebView {
        loaded = false
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.setBackgroundColor(Color.TRANSPARENT)
        w.isVerticalScrollBarEnabled = false
        w.overScrollMode = View.OVER_SCROLL_NEVER
        // клавиатура важнее фоновых вкладок: система не "притормаживает" её процесс отрисовки
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        w.settings.offscreenPreRaster = false   // меньше памяти — меньше шансов, что система выгрузит клавиатуру
        w.addJavascriptInterface(Bridge(), "Android")
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (view !== web) return
                loaded = true
                container?.setBackgroundColor(Color.TRANSPARENT)
                syncState()
                sendNav()
            }
            // система выгрузила движок отрисовки (бывает на MIUI при нехватке памяти).
            // Раньше это роняло всю клавиатуру — теперь просто рисуем её заново.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === web) recreateWeb()
                else view.destroy()
                return true
            }
        }
        w.loadUrl("file:///android_asset/keyboard.html")
        return w
    }

    private fun openPicker(what: String) {
        main.post {
            requestHideSelf(0)
            startActivity(
                Intent(this, MainActivity::class.java).putExtra("pick", what)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
        }
    }

    // пересоздать клавиатуру (после сбоя или если она перестала отвечать)
    private fun recreateWeb() {
        main.post {
            val old = web
            (old?.parent as? ViewGroup)?.removeView(old)
            old?.destroy()
            val w = buildWeb()
            web = w
            container?.addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, heightPx(prefs.getInt("h", 292)) + navPx))
        }
    }

    override fun onCreateInputView(): View {
        val w = web ?: buildWeb().also { web = it }
        (w.parent as? ViewGroup)?.removeView(w)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return FrameLayout(this).apply {
            // пока клавиатура грузится — не прозрачная дыра, а фон в цвет темы (после загрузки фон рисует сама страница)
            if (!loaded) try { setBackgroundColor(Color.parseColor(colors(night)["bg"])) } catch (e: Exception) {}
            addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, heightPx(prefs.getInt("h", 292)) + navPx))
            container = this
            // полоска навигации снизу: клавиатура заходит под неё, а клавиши поднимаем на её высоту
            setOnApplyWindowInsetsListener { v, ins ->
                val nb = if (Build.VERSION.SDK_INT >= 30) ins.getInsets(WindowInsets.Type.navigationBars()).bottom else 0
                computeNav(nb)
                if (navPx > 0) checkGap(v, navPx)
                ins
            }
        }
    }

    // сторож: если клавиатура не ответила за 2.5 с (зависла) — рисуем её заново
    private fun watchdog() {
        val w = web ?: return
        if (!loaded) {
            main.postDelayed({ if (!loaded && web === w) recreateWeb() }, 10000)
            return
        }
        var answered = false
        w.evaluateJavascript("1") { answered = true }
        main.postDelayed({ if (!answered && web === w) recreateWeb() }, 2500)
    }

    // ---- без чёрной полоски снизу: клавиатура рисуется и под полоской навигации ----
    private var navPx = 0
    private var curDp = 0
    private fun edgeToEdge() {
        if (Build.VERSION.SDK_INT < 30) return
        val w = window.window ?: return
        w.setDecorFitsSystemWindows(false)
        w.navigationBarColor = Color.TRANSPARENT
        w.isNavigationBarContrastEnforced = false
        w.setFormat(PixelFormat.TRANSLUCENT)
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }
    private fun fitHeight() {
        val w = web ?: return
        val lp = w.layoutParams ?: return
        val px = heightPx(if (curDp > 0) curDp else prefs.getInt("h", 292)) + navPx
        if (lp.height != px) { lp.height = px; w.layoutParams = lp }
    }
    // если прошивка сама держит клавиатуру над полоской — не растягиваем (иначе снизу будет пустое место)
    private var sysPads = false
    private var navColor = 0
    private fun checkGap(v: View, nb: Int) {
        if (Build.VERSION.SDK_INT < 30) return
        v.postDelayed({
            if (!v.isAttachedToWindow || navPx == 0) return@postDelayed
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            val sh = (getSystemService(Context.WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds.height()
            if (sh - (loc[1] + v.height) >= nb / 2) { sysPads = true; navPx = 0; fitHeight(); sendNav(); if (navColor != 0) window.window?.navigationBarColor = navColor }
        }, 300)
    }
    // высота полоски снизу. Когда клавиатура открыта, Android рисует там свои кнопки (▽ и ⌨) —
    // их рамка выше, чем полоска жестов, поэтому берём максимум, чтобы клавиши их не задевали
    private fun computeNav(fromInsets: Int = 0) {
        if (Build.VERSION.SDK_INT < 30 || sysPads) { if (navPx != 0) { navPx = 0; fitHeight() }; sendNav(); return }
        var nb = fromInsets
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            nb = maxOf(nb, wm.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.navigationBars()).bottom)
        } catch (e: Exception) {}
        try { window.window?.decorView?.rootWindowInsets?.let { nb = maxOf(nb, it.getInsets(WindowInsets.Type.navigationBars()).bottom) } } catch (e: Exception) {}
        if (nb > 0) {
            val id = resources.getIdentifier("navigation_bar_frame_height", "dimen", "android")
            val frame = if (id > 0) resources.getDimensionPixelSize(id) else (48 * resources.displayMetrics.density).toInt()
            nb = maxOf(nb, frame)
        }
        if (nb != navPx) { navPx = nb; fitHeight() }
        sendNav()
    }
    private fun sendNav() {
        if (loaded) js("window.setNav&&setNav(${navPx / resources.displayMetrics.density})")
    }

    // ---- прозрачная клавиатура: настоящее размытие того, что за ней (Android 12+) ----
    private var blurDp = 0
    private fun applyBlur() {
        if (Build.VERSION.SDK_INT < 31) return
        val w = window.window ?: return
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.setBackgroundBlurRadius((blurDp * resources.displayMetrics.density).toInt())
    }

    // высота клавиатуры (в dp) — в горизонтальном режиме ниже
    private fun heightPx(dp: Int): Int {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return ((if (landscape) dp * 0.72f else dp.toFloat()) * resources.displayMetrics.density).toInt()
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        updateWord()
    }

    // слово перед курсором — для подсказок Т9 (+ предыдущее слово); читается в фоне
    private fun updateWord() = refreshField()

    // приложение просит не запоминать ввод (инкогнито в браузере и т.п.) — Т9 ничему не учится
    private fun learnAllowed(): Boolean {
        val ei = currentInputEditorInfo ?: return false
        return (ei.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0 && suggestAllowed()
    }

    // можно ли показывать подсказки (не в паролях, почте и ссылках)
    private fun suggestAllowed(): Boolean {
        val t = currentInputEditorInfo?.inputType ?: return false
        if ((t and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        return when (t and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_URI -> false
            else -> true
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        wakeWeb()
        grabClip()
        syncState()
        js("wake && wake()")       // сбросить зависшие нажатия и проверить, что клавиатура перерисовывается
        watchdog()
    }

    // переключились в другое приложение, не закрыв клавиатуру: WebView мог "уснуть" и перестать
    // перерисовываться (буквы печатаются, а язык/символы на экране не меняются) — будим его
    override fun onWindowShown() {
        super.onWindowShown()
        wakeWeb()
        tiltShown = true; tiltStart()
        computeNav()
    }

    override fun onWindowHidden() {
        tiltShown = false; tiltStop()
        voiceStop()
        super.onWindowHidden()
    }

    // ---- голосовой ввод: распознавание речи Android (Google), текст появляется прямо в поле, пока говоришь ----
    private var sr: SpeechRecognizer? = null
    private var voiceOn = false
    private var voiceLang = "ru-RU"
    private var silent = 0
    private var lastLvl = 0L
    private fun micOk() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun voiceStart(lang: String) {
        if (!micOk()) { js("voiceState('perm')"); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { js("voiceState('nosvc')"); return }
        voiceLang = lang; voiceOn = true; silent = 0
        listen()
    }
    private fun listen() {
        if (!voiceOn) return
        val r = sr ?: try {
            SpeechRecognizer.createSpeechRecognizer(this).also { sr = it; it.setRecognitionListener(vListener) }
        } catch (e: Exception) { js("voiceState('nosvc')"); voiceOn = false; return }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra("android.speech.extra.ENABLE_FORMATTING", "quality")      // Android 13+: сам ставит запятые и точки
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
        try { r.startListening(i) } catch (e: Exception) { js("voiceState('nosvc')"); voiceOn = false }
    }
    private fun voiceStop() {
        val was = voiceOn
        voiceOn = false
        try { sr?.cancel() } catch (e: Exception) {}
        if (was) { currentInputConnection?.finishComposingText(); js("voiceState('off')") }
    }
    private fun firstResult(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
    private val vListener = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) { js("voiceState('listen')") }
        override fun onBeginningOfSpeech() { silent = 0; js("voiceState('talk')") }
        override fun onRmsChanged(db: Float) {
            val now = System.currentTimeMillis()
            if (now - lastLvl < 60) return
            lastLvl = now
            js("voiceLevel(${"%.2f".format(java.util.Locale.US, ((db + 2f) / 12f).coerceIn(0f, 1f))})")
        }
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() { js("voiceState('think')") }
        override fun onPartialResults(b: Bundle?) {
            val t = firstResult(b)
            if (t.isNotEmpty() && voiceOn) js("voiceText(${JSONObject.quote(t)},false)")
        }
        override fun onResults(b: Bundle?) {
            val t = firstResult(b)
            if (t.isNotEmpty()) js("voiceText(${JSONObject.quote(t)},true)")
            else currentInputConnection?.finishComposingText()
            if (voiceOn) main.postDelayed({ listen() }, 80)           // говоришь дальше — слушаем дальше
        }
        override fun onError(e: Int) {
            if (!voiceOn) return
            when (e) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    currentInputConnection?.finishComposingText()
                    if (++silent >= 3) voiceStop() else main.postDelayed({ listen() }, 80)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                    try { sr?.cancel() } catch (x: Exception) {}
                    main.postDelayed({ listen() }, 300)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { voiceOn = false; js("voiceState('perm')") }
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                    voiceOn = false; currentInputConnection?.finishComposingText(); js("voiceState('net')")
                }
                12, 13 -> { voiceOn = false; js("voiceState('lang')") }        // язык не поддерживается / не скачан
                else -> { voiceOn = false; currentInputConnection?.finishComposingText(); js("voiceState('err')") }
            }
        }
        override fun onEvent(t: Int, p: Bundle?) {}
    }

    // ---- 3D-стекло: наклон телефона (датчик гравитации, только пока клавиатура на экране) ----
    private var tiltOn = false
    private var tiltShown = false
    private var tiltListener: SensorEventListener? = null
    private val sensors by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private fun tiltStart() {
        if (!tiltOn || !tiltShown || tiltListener != null) return
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        var bx = Float.NaN; var by = 0f; var fx = 0f; var fy = 0f; var last = 0L
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val gx = e.values[0]; val gy = e.values[1]
                if (bx.isNaN()) { bx = gx; by = gy }
                bx += (gx - bx) * 0.015f; by += (gy - by) * 0.015f      // как ты держишь телефон — это "ноль"
                fx += ((gx - bx) - fx) * 0.25f; fy += ((gy - by) - fy) * 0.25f
                val now = System.currentTimeMillis()
                if (now - last < 33) return
                last = now
                val x = (fx / 3.5f).coerceIn(-1f, 1f); val y = (fy / 3.5f).coerceIn(-1f, 1f)
                js("window.tilt&&tilt(${"%.3f".format(java.util.Locale.US, -x)},${"%.3f".format(java.util.Locale.US, y)})")
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        tiltListener = l
        sensors.registerListener(l, sensor, SensorManager.SENSOR_DELAY_GAME)
    }
    private fun tiltStop() {
        tiltListener?.let { sensors.unregisterListener(it) }
        tiltListener = null
        js("window.tilt&&tilt(0,0)")
    }

    private fun wakeWeb() {
        val w = web ?: return
        w.onResume()
        w.resumeTimers()
        w.invalidate()
    }

    private var stuckAt = 0L

    // JS сообщил, что кадры не рисуются: сначала "передёргиваем" WebView, при повторе — пересоздаём
    private fun onStuck() {
        val w = web ?: return
        if (!isInputViewShown) return            // клавиатура скрыта — кадров и не должно быть
        val now = System.currentTimeMillis()
        if (now - stuckAt < 5000) { stuckAt = 0L; recreateWeb(); return }
        stuckAt = now
        w.visibility = View.INVISIBLE
        w.onResume(); w.resumeTimers()
        main.post { w.visibility = View.VISIBLE; w.requestLayout(); w.invalidate(); js("wake && wake()") }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        js("releaseAll()")
        voiceStop()
        super.onFinishInputView(finishingInput)
    }

    private fun js(code: String) {
        if (loaded) web?.evaluateJavascript(code, null)
    }

    private fun syncState() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val theme = JSONObject()
            .put("light", JSONObject(colors(false)))
            .put("dark", JSONObject(colors(true)))
            .put("night", night)
        js("setTheme($theme)")
        js("setEnter('${enterKind()}')")
        js("setMode('${modeOf()}')")
        js("setSuggest(${suggestAllowed()})")
        js("setLearn(${learnAllowed()})")
        js("setIncogAuto && setIncogAuto(${incogAuto()})")
        updateWord()
        js("onClipsChanged()")
        js("loadBg()")
        js("reloadCfg && reloadCfg()")     // настройки могли поменять в приложении
        updateCaps()
    }

    // ---------- цвета Material You (из обоев) ----------

    // цвета Material You — общие с экраном приложения (Palette.kt)
    private fun colors(night: Boolean) = Palette.colors(this, night)

    // ---------- что за поле ввода ----------

    private fun enterKind(): String {
        val ei = currentInputEditorInfo ?: return "enter"
        if ((ei.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return "enter"
        return when (ei.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> "search"
            EditorInfo.IME_ACTION_SEND -> "send"
            EditorInfo.IME_ACTION_GO -> "go"
            EditorInfo.IME_ACTION_NEXT -> "next"
            EditorInfo.IME_ACTION_DONE -> "done"
            else -> "enter"
        }
    }

    private fun modeOf(): String {
        val cls = (currentInputEditorInfo?.inputType ?: 0) and InputType.TYPE_MASK_CLASS
        return when (cls) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> "sym"
            else -> "abc"
        }
    }

    // нужна ли заглавная — считаем по тексту перед курсором, без лишнего вопроса приложению
    private fun updateCaps() = refreshField()

    // ---------- буфер обмена ----------

    // инкогнито: включено вручную в настройках или поле само просит не запоминать (пароль, инкогнито в браузере)
    @Volatile private var incogManual = false
    private fun incogAuto(): Boolean {
        val ei = currentInputEditorInfo ?: return false
        if ((ei.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true
        val t = ei.inputType
        if ((t and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        return when (t and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> true
            else -> false
        }
    }

    private fun grabClip() {
        if (incogManual || incogAuto()) return            // в инкогнито буфер не запоминаем
        val clip = try { clipboard.primaryClip } catch (e: Exception) { null } ?: return
        if (clip.itemCount == 0) return
        // пароли и прочее "секретное" не сохраняем
        if (clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return
        if (clip.getItemAt(0).uri != null && clip.getItemAt(0).text == null) return   // картинки (стикеры) в историю не кладём
        val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
        if (text.isBlank() || text == lastSeen) return
        lastSeen = text
        lastClipTime = System.currentTimeMillis()
        synchronized(clips) {
            clips.remove(text)
            clips.add(0, text)
            while (clips.size > 30) clips.removeAt(clips.size - 1)
        }
        saveClips()
        js("onClipsChanged()")
    }

    private fun saveClips() {
        val s = synchronized(clips) { JSONArray(clips).toString() }
        prefs.edit().putString("clips", s).putString("last", lastSeen).apply()
    }

    private fun loadClips() {
        val a = JSONArray(prefs.getString("clips", "[]"))
        for (i in 0 until a.length()) clips.add(a.getString(i))
        lastSeen = prefs.getString("last", null)
    }

    // ---------- мост: эти функции вызывает JavaScript ----------

    inner class Bridge {
        @JavascriptInterface
        fun type(text: String) {
            main.post {
                currentInputConnection?.commitText(text, 1)
                updateCaps()
            }
        }

        @JavascriptInterface
        fun backspace() {
            // если приложение не успевает — не копим очередь стираний (иначе стирает и после отпускания)
            if (bkPending.get() > 2) return
            bkPending.incrementAndGet()
            main.post {
                bkPending.decrementAndGet()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                main.postDelayed({ updateCaps() }, 60)
            }
        }

        @JavascriptInterface
        fun enter() {
            main.post {
                val ic = currentInputConnection ?: return@post
                val ei = currentInputEditorInfo
                val action = ei.imeOptions and EditorInfo.IME_MASK_ACTION
                val noEnter = (ei.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                if (!noEnter && action != EditorInfo.IME_ACTION_NONE &&
                    action != EditorInfo.IME_ACTION_UNSPECIFIED
                ) {
                    ic.performEditorAction(action)
                } else {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                }
                main.postDelayed({ updateCaps() }, 60)
            }
        }

        @JavascriptInterface
        fun haptic() {
            main.post { web?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
        }

        @JavascriptInterface
        fun setNavColor(color: String) {
            main.post {
                try {
                    val c = Color.parseColor(color)
                    navColor = c
                    val w = window.window ?: return@post
                    if (Build.VERSION.SDK_INT >= 30) {
                        if (sysPads) w.navigationBarColor = c
                        // полоска прозрачная — только красим «палочку» жестов: тёмная на светлой теме, светлая на тёмной
                        val light = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000 > 150
                        w.insetsController?.setSystemBarsAppearance(
                            if (light) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0,
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
                    } else w.navigationBarColor = c
                } catch (e: Exception) {}
            }
        }

        // ссылка на GitHub (предложить тему в галерею)
        @JavascriptInterface fun openUrl(u: String) {
            if (!u.startsWith("https://github.com/NFT-BOBRS/")) return
            try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
        }
        // голосовой ввод
        @JavascriptInterface fun voice(on: Boolean, lang: String) { main.post { if (on) voiceStart(lang) else voiceStop() } }
        @JavascriptInterface fun micOk(): Boolean = this@KeyboardService.micOk()
        @JavascriptInterface fun askMic() { openPicker("mic") }
        // текст, пока говоришь, — подчёркнутый «черновик» в поле; в конце фразы — настоящий текст
        @JavascriptInterface fun voiceCompose(t: String) { main.post { if (voiceOn) currentInputConnection?.setComposingText(t, 1) } }
        @JavascriptInterface fun voiceCommit(t: String) { main.post { currentInputConnection?.commitText(t, 1); updateWord(); updateCaps() } }

        // прозрачная клавиатура: сила размытия того, что сзади (0 — выключено)
        @JavascriptInterface
        fun setBlur(dp: Int) { main.post { blurDp = dp.coerceIn(0, 120); applyBlur() } }

        @JavascriptInterface
        fun blurOk(): Boolean = Build.VERSION.SDK_INT >= 31 &&
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).isCrossWindowBlurEnabled

        // ---- свой фон ----
        @JavascriptInterface
        fun bgVersion(): Long = prefs.getLong("bgVer", 0)

        @JavascriptInterface
        fun getBg(): String {
            val f = File(filesDir, "bg.jpg")
            if (!f.exists()) return ""
            return "data:image/jpeg;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun pickBg() {
            main.post {
                requestHideSelf(0)
                startActivity(
                    Intent(this@KeyboardService, MainActivity::class.java)
                        .putExtra("pickBg", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
            }
        }

        // ---- общее хранилище (статистика и т.п.): видно и клавиатуре, и приложению ----
        @JavascriptInterface fun getKV(k: String): String = prefs.getString("kv_$k", "") ?: ""
        @JavascriptInterface fun setKV(k: String, v: String) { prefs.edit().putString("kv_$k", v).apply() }
        @JavascriptInterface fun copyText(t: String) {
            main.post { try { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("PRIMM", t)) } catch (e: Exception) {} }
        }

        @JavascriptInterface fun stuck() { main.post { onStuck() } }
        @JavascriptInterface fun hideKb() { main.post { requestHideSelf(0) } }
        @JavascriptInterface fun setIncog(on: Boolean) { incogManual = on }
        @JavascriptInterface fun setTilt(on: Boolean) { main.post { tiltOn = on; if (on) tiltStart() else tiltStop() } }

        // ---- настройки: общие для клавиатуры и приложения ----
        @JavascriptInterface fun getCfg(): String = prefs.getString("cfg", "") ?: ""
        @JavascriptInterface fun setCfg(v: String) { prefs.edit().putString("cfg", v).apply() }

        // ---- звук клавиш ----
        @JavascriptInterface
        fun setSound(pack: String, vol: Float) { main.post { sound.set(pack, vol) } }

        @JavascriptInterface
        fun click(kind: Int, force: Boolean) { sound.play(kind, force) }

        @JavascriptInterface
        fun soundName(): String = prefs.getString("soundName", "") ?: ""

        // ---- свой шрифт ----
        @JavascriptInterface
        fun fontVersion(): Long = prefs.getLong("fontVer", 0)

        @JavascriptInterface
        fun fontName(): String = prefs.getString("fontName", "") ?: ""

        @JavascriptInterface
        fun getFont(): String = UserFiles.dataUrl(this@KeyboardService, UserFiles.FONT, "font/ttf")

        // выбрать свой шрифт/звук — открывается приложение с выбором файла
        @JavascriptInterface
        fun openSettings() { openPicker("settings") }

        @JavascriptInterface
        fun pickFont() { openPicker("font") }

        @JavascriptInterface
        fun pickSound() { openPicker("sound") }

        @JavascriptInterface
        fun clearFont() {
            File(filesDir, UserFiles.FONT).delete()
            prefs.edit().putLong("fontVer", System.currentTimeMillis()).remove("fontName").apply()
        }

        @JavascriptInterface
        fun clearSound() {
            File(filesDir, KeySound.CUSTOM).delete()
            prefs.edit().remove("soundName").apply()
        }

        @JavascriptInterface
        fun clearBg() {
            File(filesDir, "bg.jpg").delete()
            prefs.edit().putLong("bgVer", System.currentTimeMillis()).apply()
            main.post { js("loadBg()") }
        }

        // ---- размер ----
        @JavascriptInterface
        fun setHeight(dp: Int, save: Boolean) {
            main.post {
                val safe = dp.coerceIn(170, 480)
                if (save) prefs.edit().putInt("h", safe).apply()
                val w = web ?: return@post
                val lp = w.layoutParams ?: return@post
                curDp = safe
                val px = heightPx(safe) + navPx
                if (lp.height != px) { lp.height = px; w.layoutParams = lp }
            }
        }

        // ---- курсор пробелом: двигаем стрелками (работает почти во всех приложениях) ----
        @JavascriptInterface
        fun moveCursor(dx: Int, dy: Int) {
            main.post {
                val h = if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                val v = if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                repeat(minOf(Math.abs(dx), 40)) { sendDownUpKeyEvents(h) }
                repeat(minOf(Math.abs(dy), 10)) { sendDownUpKeyEvents(v) }
            }
        }

        // ---- панель редактирования: стрелки (с выделением), выделить всё, копировать, вставить, вырезать, начало/конец ----
        @JavascriptInterface
        fun moveSel(dx: Int, dy: Int, select: Boolean) {
            main.post {
                val ic = currentInputConnection ?: return@post
                val meta = if (select) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
                fun key(code: Int) {
                    val t = android.os.SystemClock.uptimeMillis()
                    ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, meta))
                    ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0, meta))
                }
                val h = if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                val v = if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                repeat(minOf(Math.abs(dx), 40)) { key(h) }
                repeat(minOf(Math.abs(dy), 10)) { key(v) }
                updateWord(); updateCaps()
            }
        }

        @JavascriptInterface
        fun edit(a: String, select: Boolean) {
            main.post {
                val ic = currentInputConnection ?: return@post
                when (a) {
                    "all" -> ic.performContextMenuAction(android.R.id.selectAll)
                    "copy" -> ic.performContextMenuAction(android.R.id.copy)
                    "cut" -> ic.performContextMenuAction(android.R.id.cut)
                    "paste" -> ic.performContextMenuAction(android.R.id.paste)
                    "home", "end" -> {
                        val et = ic.getExtractedText(ExtractedTextRequest(), 0)
                        if (et?.text != null) {
                            val len = et.text.length + et.startOffset
                            val s0 = et.selectionStart + et.startOffset; val e0 = et.selectionEnd + et.startOffset
                            if (a == "home") { if (select) ic.setSelection(0, maxOf(s0, e0)) else ic.setSelection(0, 0) }
                            else { if (select) ic.setSelection(minOf(s0, e0), len) else ic.setSelection(len, len) }
                        } else {
                            val code = if (a == "home") KeyEvent.KEYCODE_MOVE_HOME else KeyEvent.KEYCODE_MOVE_END
                            val t = android.os.SystemClock.uptimeMillis()
                            ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, KeyEvent.META_CTRL_ON))
                            ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0, KeyEvent.META_CTRL_ON))
                        }
                    }
                }
                updateWord(); updateCaps()
            }
        }

        // ---- эмодзи-микс: отправить картинку-стикер в чат (если приложение умеет), иначе — в буфер ----
        @JavascriptInterface
        fun sendSticker(b64: String): String {
            return try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val dir = File(cacheDir, "stickers").apply { mkdirs() }
                dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(12)?.forEach { it.delete() }
                val f = File(dir, "mix_${System.currentTimeMillis()}.png")
                f.writeBytes(bytes)
                val uri = Uri.parse("content://$packageName.stickers/${f.name}")
                val types: Array<String> = currentInputEditorInfo?.contentMimeTypes ?: emptyArray<String>()
                if (types.any { ClipDescription.compareMimeTypes("image/png", it) }) {
                    main.post {
                        val info = InputContentInfo(uri, ClipDescription("PRIMM", arrayOf("image/png")), null)
                        currentInputConnection?.commitContent(info, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
                    }
                    "ok"
                } else {
                    clipboard.setPrimaryClip(ClipData.newUri(contentResolver, "Стикер PRIMM", uri))
                    "clip"
                }
            } catch (e: Exception) { "no" }
        }

        // ---- Т9: заменить слово перед курсором ----
        @JavascriptInterface
        fun replaceWord(len: Int, text: String) {
            main.post {
                val ic = currentInputConnection ?: return@post
                ic.beginBatchEdit()
                if (len > 0) ic.deleteSurroundingText(len, 0)
                ic.commitText(text, 1)
                ic.endBatchEdit()
                updateCaps()
            }
        }

        // ---- переводчик (ML Kit, на телефоне) ----
        @JavascriptInterface
        fun translate(id: Int, text: String, from: String, to: String) {
            main.post {
                val src = TranslateLanguage.fromLanguageTag(from)
                val dst = TranslateLanguage.fromLanguageTag(to)
                if (src == null || dst == null || src == dst) {
                    js("onTranslated($id, ${JSONObject.quote(text)})"); return@post
                }
                val pair = "$src-$dst"
                if (pair != trPair) {
                    translator?.close()
                    translator = Translation.getClient(
                        TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build()
                    )
                    trPair = pair
                }
                val tr = translator ?: return@post
                val dl = tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
                if (!dl.isComplete) js("onTrStatus('load')")
                dl.addOnSuccessListener {
                    tr.translate(text)
                        .addOnSuccessListener { out -> js("onTranslated($id, ${JSONObject.quote(out)})") }
                        .addOnFailureListener { js("onTrStatus('error')") }
                }.addOnFailureListener { js("onTrStatus('offline')") }
            }
        }

        // ---- ИИ-доработка текста: прочитать поле и заменить его исправленным ----
        @JavascriptInterface
        fun readField(id: Int) {
            reader.post {
                val ic = currentInputConnection ?: return@post
                val o = JSONObject().put("id", id).put("ok", suggestAllowed())
                try {
                    val sel = ic.getSelectedText(0)?.toString()
                    if (!sel.isNullOrEmpty()) o.put("sel", sel).put("before", "").put("after", "")
                    else o.put("before", ic.getTextBeforeCursor(4000, 0)?.toString() ?: "")
                        .put("after", ic.getTextAfterCursor(4000, 0)?.toString() ?: "")
                } catch (e: Exception) { o.put("ok", false) }
                main.post { js("onField($o)") }
            }
        }

        // стереть delBefore символов до курсора и delAfter после, вставить textBefore|курсор|textAfter
        @JavascriptInterface
        fun writeField(delBefore: Int, delAfter: Int, textBefore: String, textAfter: String) {
            main.post {
                val ic = currentInputConnection ?: return@post
                ic.beginBatchEdit()
                if (delBefore > 0 || delAfter > 0) ic.deleteSurroundingText(delBefore, delAfter)
                ic.commitText(textBefore, 1)
                if (textAfter.isNotEmpty()) ic.commitText(textAfter, 0)
                ic.endBatchEdit()
                updateCaps()
            }
        }

        @JavascriptInterface
        fun switchIme() {
            main.post { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
        }

        @JavascriptInterface
        fun getClips(): String = synchronized(clips) { JSONArray(clips).toString() }

        @JavascriptInterface
        fun lastClipAge(): Long = System.currentTimeMillis() - lastClipTime

        @JavascriptInterface
        fun pasteClip(i: Int) {
            main.post {
                val t = synchronized(clips) { clips.getOrNull(i) } ?: return@post
                currentInputConnection?.commitText(t, 1)
                updateCaps()
            }
        }

        @JavascriptInterface
        fun deleteClip(i: Int) {
            synchronized(clips) { if (i in clips.indices) clips.removeAt(i) }
            saveClips()
            main.post { js("onClipsChanged()") }
        }

        @JavascriptInterface
        fun clearClips() {
            synchronized(clips) { clips.clear() }
            saveClips()
            main.post { js("onClipsChanged()") }
        }
    }
}
