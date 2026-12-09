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
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CyberdeckBridgeService : Service() {

    companion object {
        const val ACTION_SCAN_NOW = "com.cyberdeck.geminibridge.SCAN_NOW"
        const val ACTION_TEST_DISPLAY = "com.cyberdeck.geminibridge.TEST_DISPLAY"
    }

    private var server: BridgeHttpServer? = null
    private val pollWorker = Executors.newSingleThreadExecutor()
    private val scanBusy = AtomicBoolean(false)
    @Volatile private var running = true
    @Volatile private var lastScanAt = 0L

    override fun onCreate() {
        super.onCreate()
        loadPrefs()
        startForegroundCompat()

        server = BridgeHttpServer(8765) { jobId, photoId, camIp, prompt ->
            processCameraTrigger(jobId, photoId, camIp, prompt)
        }.also { it.start() }

        pollWorker.execute { mainLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SCAN_NOW -> Thread { scanHotspotSubnet(force = true) }.start()
            ACTION_TEST_DISPLAY -> Thread { sendTestToDisplay() }.start()
        }
        return START_STICKY
    }

    private fun loadPrefs() {
        val sp = getSharedPreferences("bridge_cfg", MODE_PRIVATE)
        BridgeState.c3Pin = sp.getString("c3_pin", "1234") ?: "1234"
        sp.getString("prompt", null)?.takeIf { it.isNotBlank() }?.let {
            BridgeState.defaultPrompt = it
        }
    }

    private fun mainLoop() {
        scanHotspotSubnet(force = true)
        while (running) {
            try {
                val now = System.currentTimeMillis()
                val needScan = (BridgeState.camIp.isEmpty() || BridgeState.c3Ip.isEmpty() ||
                    now - BridgeState.lastCamSeen > 25_000L || now - BridgeState.lastC3Seen > 45_000L)
                if (needScan && now - lastScanAt > 8_000L) {
                    scanHotspotSubnet(force = false)
                }

                // 1. Проверка нового снимка на ESP32-CAM (работает сразу из обычного CAM)
                val cam = BridgeState.camIp
                if (cam.isNotEmpty() && BridgeState.stage == BridgeState.AutoStage.IDLE) {
                    pollCameraStatus(cam)
                }

                // 2. Проверка доступности дисплея ESP32-C3
                val c3 = BridgeState.c3Ip
                if (c3.isNotEmpty() && now - BridgeState.lastC3Seen > 12_000L) {
                    if (checkDisplay(c3)) {
                        BridgeState.lastC3Seen = System.currentTimeMillis()
                        BridgeState.onUpdate?.invoke()
                    }
                }
            } catch (_: Exception) {}
            Thread.sleep(1000)
        }
    }

    private fun pollCameraStatus(camIp: String) {
        val statusText = httpGet("http://$camIp/status", 700, 900) ?: return
        val json = JSONObject(statusText)
        if (!json.has("photo")) return

        BridgeState.lastCamSeen = System.currentTimeMillis()
        val photoId = json.optInt("photo", 0)
        val aiState = json.optInt("ais", 0)
        val aiId = json.optInt("ai", 0)

        // Первое подключение: запоминаем текущий снимок и ЖДЁМ следующий
        if (BridgeState.lastPhotoId == -1) {
            BridgeState.lastPhotoId = photoId
            BridgeState.log("Камера готова ($camIp). Текущий кадр #$photoId — жду новый снимок.")
            return
        }

        // Вариант А: задача из режима AI камеры (если прошивка переведена в режим Bridge)
        if (aiState == 2 && aiId > 0 && aiId != BridgeState.lastHandledJobId) {
            BridgeState.lastPhotoId = maxOf(BridgeState.lastPhotoId, photoId)
            processCameraTrigger(aiId, photoId, camIp, BridgeState.defaultPrompt)
            return
        }

        // Вариант Б: обычный снимок кнопкой OK в CAM — photo увеличился
        if (photoId > BridgeState.lastPhotoId) {
            BridgeState.lastPhotoId = photoId
            BridgeState.log("Обнаружен новый снимок #$photoId!")
            processCameraTrigger(0, photoId, camIp, BridgeState.defaultPrompt)
        }
    }

    private fun scanHotspotSubnet(force: Boolean) {
        if (!scanBusy.compareAndSet(false, true)) return
        lastScanAt = System.currentTimeMillis()
        try {
            val prefixes = getPrivateSubnets()
            if (prefixes.isEmpty()) {
                if (force) BridgeState.log("Точка доступа не найдена. Включите хотспот на телефоне.")
                return
            }
            if (force) BridgeState.log("Поиск устройств в подсетях: ${prefixes.joinToString { "$it.*" }}")

            val pool = Executors.newFixedThreadPool(32)
            val tasks = mutableListOf<String>()
            for (prefix in prefixes) {
                for (host in 2..254) {
                    tasks.add("$prefix.$host")
                }
            }
            val latch = CountDownLatch(tasks.size)
            for (ip in tasks) {
                pool.execute {
                    try {
                        if (BridgeState.camIp.isEmpty() || force) {
                            val st = httpGet("http://$ip/status", 240, 320)
                            if (st != null && st.contains("\"photo\"") && st.contains("\"ver\"")) {
                                val changed = BridgeState.camIp != ip
                                BridgeState.camIp = ip
                                BridgeState.lastCamSeen = System.currentTimeMillis()
                                if (changed) {
                                    BridgeState.lastPhotoId = -1
                                    BridgeState.log("Найдена ESP32-CAM: $ip")
                                }
                            }
                        }
                        if (BridgeState.c3Ip.isEmpty() || force) {
                            if (checkDisplay(ip)) {
                                val changed = BridgeState.c3Ip != ip
                                BridgeState.c3Ip = ip
                                BridgeState.lastC3Seen = System.currentTimeMillis()
                                if (changed) BridgeState.log("Найден дисплей ESP32-C3: $ip")
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await(5, TimeUnit.SECONDS)
            pool.shutdownNow()
            BridgeState.onUpdate?.invoke()
        } finally {
            scanBusy.set(false)
        }
    }

    private fun checkDisplay(ip: String): Boolean {
        val pin = URLEncoder.encode(BridgeState.c3Pin, "UTF-8")
        val body = httpGet("http://$ip/api/state?pin=$pin", 240, 320) ?: return false
        return body.contains("\"notes\"") && (body.contains("\"ok\":true") || body.contains("wrong PIN"))
    }

    private fun getPrivateSubnets(): List<String> {
        val result = linkedSetOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            result.add("${parts[0]}.${parts[1]}.${parts[2]}")
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return result.toList()
    }

    private fun httpGet(urlStr: String, connectMs: Int, readMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.requestMethod = "GET"
            if (conn.responseCode in 200..401) {
                val stream = if (conn.responseCode < 400) conn.inputStream else conn.errorStream
                stream?.bufferedReader()?.readText()
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun processCameraTrigger(jobId: Int, photoId: Int, camIp: String, prompt: String) {
        if (jobId > 0 && jobId == BridgeState.lastHandledJobId) return
        if (BridgeState.stage != BridgeState.AutoStage.IDLE) return
        if (jobId > 0) BridgeState.lastHandledJobId = jobId

        Thread {
            try {
                BridgeState.log("Скачиваю фото #$photoId с $camIp...")
                val photoUrl = if (photoId > 0) "http://$camIp/photo?id=$photoId" else "http://$camIp/photo"
                val file = File(cacheDir, "gemini_capture.jpg")

                var downloaded = false
                for (attempt in 1..3) {
                    val conn = URL(photoUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 4000
                    conn.readTimeout = 8000
                    if (conn.responseCode == 200) {
                        conn.inputStream.use { input ->
                            FileOutputStream(file).use { output -> input.copyTo(output) }
                        }
                        conn.disconnect()
                        if (file.exists() && file.length() > 500) {
                            downloaded = true
                            break
                        }
                    } else {
                        conn.disconnect()
                    }
                    Thread.sleep(600)
                }

                if (!downloaded) {
                    BridgeState.log("Не удалось скачать фото с камеры")
                    return@Thread
                }
                BridgeState.log("Фото готово (${file.length() / 1024} КБ) -> открываю Gemini")

                wakeScreen()
                BridgeState.startAutomation(jobId, camIp, prompt)
                launchGeminiWithPhoto(file, prompt)
            } catch (e: Exception) {
                BridgeState.log("Ошибка загрузки фото: ${e.message}")
                BridgeState.resetAutomation()
            }
        }.start()
    }

    private fun sendTestToDisplay() {
        val c3Ip = BridgeState.c3Ip
        if (c3Ip.isEmpty()) {
            BridgeState.log("Тест: дисплей ESP32-C3 ещё не найден")
            return
        }
        val ok = DisplaySender.sendToDisplay(
            c3Ip = c3Ip,
            pin = BridgeState.c3Pin,
            title = "AI TEST",
            body = "Связь с телефоном работает!\nНажмите фото на камере, и ответ Gemini появится прямо здесь."
        )
        BridgeState.log(if (ok) "Тест доставлен на дисплей ($c3Ip) ✓" else "Тест не прошёл (проверьте PIN и Wi-Fi)")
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
                wl.acquire(15_000L)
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
        BridgeState.log("ОШИБКА: Приложение Google Gemini не установлено!")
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
            .setContentTitle("Cyberdeck Gemini Bridge")
            .setContentText("Ожидание снимка с ESP32-CAM...")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        startForeground(101, notification)
    }

    override fun onDestroy() {
        running = false
        server?.stop()
        pollWorker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

object DisplaySender {
    fun sendToDisplay(c3Ip: String, pin: String, title: String, body: String): Boolean {
        return try {
            val clean = sanitizeForOled(body)
            val encodedPin = URLEncoder.encode(pin, "UTF-8")
            val encodedTitle = URLEncoder.encode(title.take(40), "UTF-8")
            val url = URL("http://$c3Ip/api/note?pin=$encodedPin&id=0&mode=replace&show=1&title=$encodedTitle")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            val bytes = clean.toByteArray(StandardCharsets.UTF_8)
            val safeLen = minOf(bytes.size, 18_000)
            conn.outputStream.use { it.write(bytes, 0, safeLen) }
            val code = conn.responseCode
            conn.disconnect()
            code == 200
        } catch (e: Exception) {
            BridgeState.log("Ошибка отправки в дисплей: ${e.message}")
            false
        }
    }

    fun sendToCameraReply(camIp: String, jobId: Int, body: String): Boolean {
        return try {
            val clean = sanitizeForOled(body)
            val url = URL("http://$camIp/aireply?id=$jobId")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            conn.outputStream.use { it.write(clean.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            code == 200
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitizeForOled(text: String): String {
        return text
            .replace("**", "")
            .replace("__", "")
            .replace("`", "")
            .replace(Regex("(?m)^#{1,6}\\s+"), "")
            .replace(Regex("(?m)^\\*\\s+"), "- ")
            .trim()
    }
}
