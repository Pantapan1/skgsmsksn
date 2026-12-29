package com.example.screentranslator

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.roundToInt

class OverlayTranslateService : Service() {

    private lateinit var windowManager: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: OverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var controlBar: LinearLayout? = null
    private var controlParams: WindowManager.LayoutParams? = null
    private var captureBtn: TextView? = null
    private var autoBtn: TextView? = null

    private lateinit var recognizer: TextRecognizer
    private lateinit var translator: Translator

    private var screenW = 1080
    private var screenH = 1920
    private var modelReady = false
    private var autoMode = false
    private var isCapturing = false
    private var destroyed = false

    private val translationCache = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > 500
        }
    }

    private val autoRunnable = object : Runnable {
        override fun run() {
            if (destroyed || !autoMode) return
            if (!isCapturing && modelReady) {
                captureAndTranslate(showToastOnFail = false)
            }
            handler.postDelayed(this, AUTO_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.RUSSIAN)
            .build()
        translator = Translation.getClient(options)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        startForegroundSafe()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = intent?.let { extractDataIntent(it) }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        releaseOverlayAndCapture()

        val size = getRealScreenSize()
        screenW = size.first
        screenH = size.second

        val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpMgr.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        mediaProjection = mp

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }
        projectionCallback = cb
        mp.registerCallback(cb, handler)

        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenTranslatorCapture",
            screenW,
            screenH,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        addOverlayWindows()
        prepareTranslationModel()

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (destroyed || virtualDisplay == null) return

        handler.postDelayed({
            if (destroyed || virtualDisplay == null) return@postDelayed
            val (newW, newH) = getRealScreenSize()
            if (newW == screenW && newH == screenH) return@postDelayed
            if (newW <= 0 || newH <= 0) return@postDelayed

            screenW = newW
            screenH = newH
            overlayView?.setBoxes(emptyList())

            overlayParams?.let { params ->
                params.width = screenW
                params.height = screenH
                overlayView?.let { ov ->
                    try {
                        windowManager.updateViewLayout(ov, params)
                    } catch (_: Exception) {
                    }
                }
            }

            controlParams?.let { params ->
                params.x = params.x.coerceIn(0, (screenW - dp(120)).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (screenH - dp(64)).coerceAtLeast(0))
                controlBar?.let { bar ->
                    try {
                        windowManager.updateViewLayout(bar, params)
                    } catch (_: Exception) {
                    }
                }
            }

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
            imageReader = newReader
            try {
                virtualDisplay?.resize(screenW, screenH, resources.displayMetrics.densityDpi)
                virtualDisplay?.setSurface(newReader.surface)
            } catch (_: Exception) {
            }
            oldReader?.close()
        }, 200L)
    }

    private fun prepareTranslationModel() {
        toast("Подготовка офлайн-модели EN→RU...")
        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                if (destroyed) return@addOnSuccessListener
                modelReady = true
                toast("Готово! Нажми ⟳ или АВТО")
            }
            .addOnFailureListener { e ->
                if (destroyed) return@addOnFailureListener
                toast("Ошибка загрузки модели: ${e.message ?: "нужен интернет"}")
            }
    }

    private fun computeClickThroughAlpha(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return try {
                val inputMgr = getSystemService(Context.INPUT_SERVICE) as InputManager
                val maxAllowed = inputMgr.maximumObscuringOpacityForTouch
                min(0.78f, maxAllowed * 0.96f)
            } catch (_: Exception) {
                0.76f
            }
        }
        return 0.78f
    }

    private fun addOverlayWindows() {
        // 1. Полноэкранный слой перевода — полностью пропускает все тапы и свайпы
        val ov = OverlayView(this)
        val ovParams = WindowManager.LayoutParams(
            screenW,
            screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Прозрачность окна строго ниже лимита Android 12+, чтобы клики проходили сквозь перевод
            alpha = computeClickThroughAlpha()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Без смещения под статус-бар — координаты совпадают с кадром MediaProjection
                fitInsetsTypes = 0
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(ov, ovParams)
        overlayView = ov
        overlayParams = ovParams

        // 2. Компактная плавающая панель управления (перетаскивается за ⠿)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(225, 22, 22, 34))
                cornerRadius = dp(20).toFloat()
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(160)
        }

        val dragHandle = makeChip("⠿", Color.parseColor("#6E6E8A"))
        dragHandle.setOnTouchListener(createDragListener(params))

        val cBtn = makeChip("⟳", Color.parseColor("#2E6BE6"))
        cBtn.setOnClickListener {
            if (!modelReady) {
                prepareTranslationModel()
            } else {
                captureAndTranslate(showToastOnFail = true)
            }
        }
        captureBtn = cBtn

        val aBtn = makeChip("АВТО", Color.parseColor("#3B3B4F"))
        aBtn.setOnClickListener {
            autoMode = !autoMode
            updateAutoButton()
            handler.removeCallbacks(autoRunnable)
            if (autoMode) {
                handler.post(autoRunnable)
            } else {
                overlayView?.setBoxes(emptyList())
            }
        }
        autoBtn = aBtn

        val closeBtn = makeChip("×", Color.parseColor("#A33A3A"))
        closeBtn.setOnClickListener { stopSelf() }

        bar.addView(dragHandle)
        bar.addView(cBtn)
        bar.addView(aBtn)
        bar.addView(closeBtn)

        windowManager.addView(bar, params)
        controlBar = bar
        controlParams = params
    }

    private fun makeChip(label: String, bgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
    }

    private fun updateAutoButton() {
        val color = if (autoMode) Color.parseColor("#2E8B57") else Color.parseColor("#3B3B4F")
        (autoBtn?.background as? GradientDrawable)?.setColor(color)
    }

    private fun createDragListener(params: WindowManager.LayoutParams): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        return View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX + (event.rawX - touchX).toInt())
                        .coerceIn(0, (screenW - dp(80)).coerceAtLeast(0))
                    params.y = (startY + (event.rawY - touchY).toInt())
                        .coerceIn(0, (screenH - dp(48)).coerceAtLeast(0))
                    controlBar?.let {
                        try {
                            windowManager.updateViewLayout(it, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun captureAndTranslate(showToastOnFail: Boolean) {
        if (isCapturing || destroyed) return
        isCapturing = true
        captureBtn?.alpha = 0.5f

        try {
            imageReader?.acquireLatestImage()?.close()
        } catch (_: Exception) {
        }

        // На мгновение прячем свой перевод, чтобы захватить чистый английский оригинал
        overlayView?.visibility = View.INVISIBLE
        handler.postDelayed({ grabFrame(retriesLeft = 3, showToastOnFail = showToastOnFail) }, 140L)
    }

    private fun grabFrame(retriesLeft: Int, showToastOnFail: Boolean) {
        if (destroyed) return

        val reader = imageReader
        if (reader == null) {
            overlayView?.visibility = View.VISIBLE
            finishCapture()
            return
        }

        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }

        if (image == null) {
            if (retriesLeft > 0) {
                handler.postDelayed({ grabFrame(retriesLeft - 1, showToastOnFail) }, 90L)
            } else {
                overlayView?.visibility = View.VISIBLE
                finishCapture()
                if (showToastOnFail) toast("Кадр ещё не обновился, попробуй ещё раз")
            }
            return
        }

        val imgW = image.width
        val imgH = image.height
        val bitmap: Bitmap = try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || imgW <= 0 || imgH <= 0) {
                throw IllegalStateException("Некорректные размеры кадра")
            }
            val rowPadding = rowStride - pixelStride * imgW
            val extraWidth = if (rowPadding > 0) rowPadding / pixelStride else 0
            val buffer = plane.buffer
            buffer.rewind()
            val full = Bitmap.createBitmap(
                imgW + extraWidth,
                imgH,
                Bitmap.Config.ARGB_8888
            )
            full.copyPixelsFromBuffer(buffer)
            if (extraWidth > 0) {
                val cropped = Bitmap.createBitmap(full, 0, 0, imgW, imgH)
                full.recycle()
                cropped
            } else {
                full
            }
        } catch (e: Exception) {
            overlayView?.visibility = View.VISIBLE
            finishCapture()
            if (showToastOnFail) toast("Ошибка чтения кадра: ${e.message}")
            return
        } finally {
            image.close()
        }

        overlayView?.visibility = View.VISIBLE

        val scaleX = if (imgW > 0) screenW.toFloat() / imgW else 1f
        val scaleY = if (imgH > 0) screenH.toFloat() / imgH else 1f

        val inputImage = try {
            InputImage.fromBitmap(bitmap, 0)
        } catch (_: Exception) {
            if (!bitmap.isRecycled) bitmap.recycle()
            finishCapture()
            return
        }

        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                if (destroyed) return@addOnSuccessListener
                val candidates = visionText.textBlocks.mapNotNull { block ->
                    val rect = block.boundingBox ?: return@mapNotNull null
                    val clean = block.text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
                    if (shouldTranslate(clean)) {
                        val scaledRect = Rect(
                            (rect.left * scaleX).roundToInt(),
                            (rect.top * scaleY).roundToInt(),
                            (rect.right * scaleX).roundToInt(),
                            (rect.bottom * scaleY).roundToInt()
                        )
                        scaledRect to clean
                    } else {
                        null
                    }
                }
                if (candidates.isEmpty()) {
                    overlayView?.setBoxes(emptyList())
                    finishCapture()
                    return@addOnSuccessListener
                }
                translateCandidates(candidates)
            }
            .addOnFailureListener {
                if (!destroyed) finishCapture()
            }
            .addOnCompleteListener {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
    }

    private fun translateCandidates(candidates: List<Pair<Rect, String>>) {
        val resultArr = arrayOfNulls<TranslationBox>(candidates.size)
        val uncached = mutableListOf<Pair<Int, Pair<Rect, String>>>()

        candidates.forEachIndexed { idx, pair ->
            val cached = translationCache[pair.second]
            if (cached != null) {
                resultArr[idx] = TranslationBox(pair.first, cached)
            } else {
                uncached.add(idx to pair)
            }
        }

        if (uncached.isEmpty()) {
            overlayView?.setBoxes(resultArr.filterNotNull())
            finishCapture()
            return
        }

        val remaining = AtomicInteger(uncached.size)
        for ((idx, pair) in uncached) {
            val (rect, srcText) = pair
            translator.translate(srcText)
                .addOnSuccessListener { ru ->
                    val translated = ru.trim()
                    if (translated.isNotEmpty() && !translated.equals(srcText, ignoreCase = true)) {
                        translationCache[srcText] = translated
                        resultArr[idx] = TranslationBox(rect, translated)
                    }
                }
                .addOnCompleteListener {
                    if (remaining.decrementAndGet() == 0 && !destroyed) {
                        overlayView?.setBoxes(resultArr.filterNotNull())
                        finishCapture()
                    }
                }
        }
    }

    private fun finishCapture() {
        isCapturing = false
        captureBtn?.alpha = 1.0f
    }

    private fun shouldTranslate(text: String): Boolean {
        var latin = 0
        var cyrillic = 0
        for (ch in text) {
            if (ch in 'A'..'Z' || ch in 'a'..'z') latin++
            else if (ch in '\u0400'..'\u04FF') cyrillic++
        }
        return latin >= 2 && latin > cyrillic
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Переводчик экрана",
            NotificationManager.IMPORTANCE_LOW
        )
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.createNotificationChannel(channel)
    }

    private fun startForegroundSafe() {
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("EN→RU Оверлей активен")
            .setContentText("Клики проходят сквозь перевод • ⟳ или АВТО на панели")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun extractDataIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
    }

    private fun releaseOverlayAndCapture() {
        handler.removeCallbacks(autoRunnable)
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        overlayParams = null

        controlBar?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        controlBar = null
        controlParams = null

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        projectionCallback?.let { cb ->
            try {
                mediaProjection?.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        projectionCallback = null

        mediaProjection?.stop()
        mediaProjection = null
    }

    private fun toast(msg: String) {
        handler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onDestroy() {
        destroyed = true
        releaseOverlayAndCapture()
        recognizer.close()
        translator.close()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "screen_translator_channel"
        private const val NOTIF_ID = 42
        private const val AUTO_INTERVAL_MS = 1800L
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_DATA = "result_data"

        fun createStartIntent(context: Context, resultCode: Int, data: Intent): Intent {
            return Intent(context, OverlayTranslateService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
        }
    }
}
