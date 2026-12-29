package com.example.screentranslator

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var overlayBtn: Button
    private lateinit var startBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#121218"))
        }

        val title = TextView(this).apply {
            text = "Переводчик поверх экрана (EN → RU)"
            textSize = 21f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        }

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#B8B8CE"))
            setPadding(0, 0, 0, dp(24))
        }

        overlayBtn = Button(this).apply {
            text = "1. Разрешить «Поверх других окон»"
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        startBtn = Button(this).apply {
            text = "2. Запустить оверлей"
            setOnClickListener { requestStartOverlay() }
        }

        val stopBtn = Button(this).apply {
            text = "Остановить"
            setOnClickListener {
                stopService(Intent(this@MainActivity, OverlayTranslateService::class.java))
                Toast.makeText(this@MainActivity, "Оверлей остановлен", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(statusView)
        root.addView(overlayBtn, fullWidthParams(dp(10)))
        root.addView(startBtn, fullWidthParams(dp(10)))
        root.addView(stopBtn, fullWidthParams(0))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val canDraw = Settings.canDrawOverlays(this)
        overlayBtn.isEnabled = !canDraw
        overlayBtn.text = if (canDraw) {
            "1. Разрешение «Поверх окон» выдано ✓"
        } else {
            "1. Разрешить «Поверх других окон»"
        }
        startBtn.isEnabled = canDraw
        statusView.text = if (canDraw) {
            "Нажми «Запустить оверлей» и разреши захват всего экрана.\n" +
                "При первом запуске скачается офлайн-модель EN→RU (~30 МБ).\n\n" +
                "Перевод не перехватывает нажатия и свайпы: все клики проходят сквозь него."
        } else {
            "Сначала выдай разрешение «Поверх других окон»."
        }
    }

    private fun requestStartOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Сначала выдай разрешение поверх окон", Toast.LENGTH_SHORT).show()
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val svcIntent = OverlayTranslateService.createStartIntent(this, resultCode, data)
                startForegroundService(svcIntent)
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Захват экрана отменён", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun fullWidthParams(bottomMargin: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            this.bottomMargin = bottomMargin
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_NOTIF = 1002
    }
}
