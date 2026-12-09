package com.cyberdeck.geminibridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class CyberdeckBridgeService : Service() {

    private var server: BridgeHttpServer? = null
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var polling = true

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()

        server = BridgeHttpServer(8765) { jobId, photoId, camIp, prompt ->
            processCameraTrigger(jobId, photoId, camIp, prompt)
        }.also { it.start() }

        worker.execute {
            while (polling) {
                try {
                    val cam = BridgeState.camIp
                    if (cam.isNotEmpty() && BridgeState.stage == BridgeState.AutoStage.IDLE) {
                        val conn = URL("http://$cam/aistate").openConnection() as HttpURLConnection
                        conn.connectTimeout = 800
                        conn.readTimeout = 800
                        if (conn.responseCode == 200) {
                            val text = conn.inputStream.bufferedReader().readText()
                            val json = JSONObject(text)
                            val s = json.optInt("s", 0)
                            val id = json.optInt("id", 0)
                            if (s == 2 && id > 0 && id != BridgeState.lastHandledJobId) {
                                processCameraTrigger(id, 0, cam, "Коротко опиши это фото без Markdown.")
                            }
                        }
                        conn.disconnect()
                    }
                } catch (_: Exception) {}
                Thread.sleep(2000)
            }
        }
    }

    private fun processCameraTrigger(jobId: Int, photoId: Int, camIp: String, prompt: String) {
        if (jobId > 0 && jobId == BridgeState.lastHandledJobId) return
        BridgeState.lastHandledJobId = jobId

        Thread {
            try {
                BridgeState.log("Скачиваю фото #$photoId с камеры $camIp...")
                val photoUrl = if (photoId > 0) "http://$camIp/photo?id=$photoId" else "http://$camIp/photo"
                val file = File(cacheDir, "gemini_capture.jpg")

                val conn = URL(photoUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 6000
                if (conn.responseCode != 200) {
                    BridgeState.log("Ошибка скачивания фото: HTTP ${conn.responseCode}")
                    return@Thread
                }
                conn.inputStream.use { input ->
                    FileOutputStream(file).use { output -> input.copyTo(output) }
                }
                conn.disconnect()

                if (!file.exists() || file.length() < 100) {
                    BridgeState.log("Пустой файл фото")
                    return@Thread
                }
                BridgeState.log("Фото скачано (${file.length() / 1024} КБ)")

                wakeScreen()
                BridgeState.startAutomation(jobId, camIp, prompt)
                launchGeminiWithPhoto(file, prompt)
            } catch (e: Exception) {
                BridgeState.log("Сбой при получении фото: ${e.message}")
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) {
                val wl = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "CyberdeckBridge::WakeLock"
                )
                wl.acquire(10_000L)
            }
        } catch (_: Exception) {}
    }

    private fun launchGeminiWithPhoto(file: File, prompt: String) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val geminiPackages = listOf(
            "com.google.android.apps.bard",
            "com.google.android.googlequicksearchbox"
        )

        for (pkg in geminiPackages) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, prompt)
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
        }
        BridgeState.log("ОШИБКА: Приложение Google Gemini не найдено!")
        BridgeState.resetAutomation()
    }

    private fun startForegroundCompat() {
        val channelId = "cyberdeck_bridge_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "Cyberdeck Gemini Bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Cyberdeck Gemini Bridge активен")
            .setContentText("Ожидание снимков от ESP32-CAM...")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        startForeground(101, notification)
    }

    override fun onDestroy() {
        polling = false
        server?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
