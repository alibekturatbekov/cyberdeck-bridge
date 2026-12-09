package com.cyberdeck.geminibridge

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var pinEdit: EditText
    private lateinit var promptEdit: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val sp = getSharedPreferences("bridge_cfg", MODE_PRIVATE)
        BridgeState.c3Pin = sp.getString("c3_pin", "1234") ?: "1234"
        sp.getString("prompt", null)?.takeIf { it.isNotBlank() }?.let {
            BridgeState.defaultPrompt = it
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(Color.parseColor("#0B1117"))
        }

        val title = TextView(this).apply {
            text = "CYBERDECK GEMINI BRIDGE"
            textSize = 18f
            setTextColor(Color.parseColor("#00E5A8"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, 16)
        }

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#131D26"))
            setPadding(20, 20, 20, 20)
        }

        pinEdit = EditText(this).apply {
            hint = "PIN дисплея ESP32-C3 (по умолчанию 1234)"
            setText(BridgeState.c3Pin)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }

        promptEdit = EditText(this).apply {
            hint = "Промпт для Gemini"
            setText(BridgeState.defaultPrompt)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            maxLines = 3
        }

        val btnSaveAndScan = Button(this).apply {
            text = "1. Сохранить и найти устройства"
            setOnClickListener {
                BridgeState.c3Pin = pinEdit.text.toString().trim()
                val p = promptEdit.text.toString().trim()
                if (p.isNotEmpty()) BridgeState.defaultPrompt = p
                sp.edit()
                    .putString("c3_pin", BridgeState.c3Pin)
                    .putString("prompt", BridgeState.defaultPrompt)
                    .apply()
                startBridgeAction(CyberdeckBridgeService.ACTION_SCAN_NOW)
                refreshUi()
            }
        }

        val btnAcc = Button(this).apply {
            text = "2. Включить автоуправление Gemini (Accessibility)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnOverlay = Button(this).apply {
            text = "3. Разрешить запуск поверх окон"
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        val btnTestDisplay = Button(this).apply {
            text = "4. Тест отправки на дисплей"
            setOnClickListener {
                startBridgeAction(CyberdeckBridgeService.ACTION_TEST_DISPLAY)
            }
        }

        logView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#9FB3C2"))
            setPadding(8, 16, 8, 8)
        }

        val scroll = ScrollView(this).apply { addView(logView) }

        root.addView(title)
        root.addView(statusView)
        root.addView(pinEdit)
        root.addView(promptEdit)
        root.addView(btnSaveAndScan)
        root.addView(btnAcc)
        root.addView(btnOverlay)
        root.addView(btnTestDisplay)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
        startBridgeAction(null)
    }

    override fun onResume() {
        super.onResume()
        BridgeState.onUpdate = { runOnUiThread { refreshUi() } }
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        BridgeState.onUpdate = null
    }

    private fun startBridgeAction(action: String?) {
        val intent = Intent(this, CyberdeckBridgeService::class.java)
        if (action != null) intent.action = action
        ContextCompat.startForegroundService(this, intent)
    }

    private fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = "${context.packageName}/${GeminiAccessibilityService::class.java.canonicalName}"
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) return true
        }
        return false
    }

    private fun refreshUi() {
        val now = System.currentTimeMillis()
        val camOnline = BridgeState.camIp.isNotEmpty() && (now - BridgeState.lastCamSeen < 25_000L)
        val c3Online = BridgeState.c3Ip.isNotEmpty() && (now - BridgeState.lastC3Seen < 45_000L)
        val accOk = isAccessibilityEnabled(this)
        val overlayOk = Settings.canDrawOverlays(this)

        statusView.text = buildString {
            appendLine("ESP32-CAM: ${if (camOnline) "ONLINE (${BridgeState.camIp}, кадр #${BridgeState.lastPhotoId})" else "поиск..."}")
            appendLine("ESP32-C3:  ${if (c3Online) "ONLINE (${BridgeState.c3Ip})" else "поиск..."}")
            appendLine("Accessibility: ${if (accOk) "ВКЛЮЧЕНО ✓" else "ВЫКЛЮЧЕНО ⚠"} | Поверх окон: ${if (overlayOk) "ДА ✓" else "НЕТ ⚠"}")
            appendLine("Статус: ${BridgeState.stage}")
            if (BridgeState.lastResponseText.isNotEmpty()) {
                appendLine("\nПоследний ответ ИИ:")
                append(BridgeState.lastResponseText.take(220))
            }
        }
        logView.text = BridgeState.getLogsText()
    }
}
