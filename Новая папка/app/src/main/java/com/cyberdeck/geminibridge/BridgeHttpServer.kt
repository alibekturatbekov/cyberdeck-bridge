package com.cyberdeck.geminibridge

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class BridgeHttpServer(
    private val port: Int = 8765,
    private val onTrigger: (jobId: Int, photoId: Int, camIp: String, prompt: String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(port)
                BridgeState.log("HTTP-сервер моста запущен на порту $port")
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running) BridgeState.log("Ошибка сервера: ${e.message}")
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 3000
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()

                val headerBytes = ByteArray(8192)
                var headerLen = 0
                var headerEnd = -1
                while (headerLen < headerBytes.size) {
                    val b = input.read()
                    if (b == -1) break
                    headerBytes[headerLen++] = b.toByte()
                    if (headerLen >= 4 &&
                        headerBytes[headerLen - 4] == 13.toByte() &&
                        headerBytes[headerLen - 3] == 10.toByte() &&
                        headerBytes[headerLen - 2] == 13.toByte() &&
                        headerBytes[headerLen - 1] == 10.toByte()
                    ) {
                        headerEnd = headerLen
                        break
                    }
                }
                if (headerEnd == -1) return

                val headerText = String(headerBytes, 0, headerEnd, StandardCharsets.UTF_8)
                val lines = headerText.split("\r\n")
                val firstLine = lines.firstOrNull()?.split(" ") ?: return
                if (firstLine.size < 2) return

                val method = firstLine[0]
                val rawTarget = firstLine[1]
                val path = rawTarget.substringBefore("?")
                val query = rawTarget.substringAfter("?", "")
                val params = parseQuery(query)

                var contentLength = 0
                for (line in lines) {
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }

                var body = ""
                if (contentLength > 0 && contentLength < 32768) {
                    val buf = ByteArray(contentLength)
                    var readTotal = 0
                    while (readTotal < contentLength) {
                        val r = input.read(buf, readTotal, contentLength - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                    body = String(buf, 0, readTotal, StandardCharsets.UTF_8)
                }

                val remoteIp = sock.inetAddress.hostAddress ?: ""

                when (path) {
                    "/register" -> {
                        val role = params["role"] ?: ""
                        val ip = (params["ip"] ?: remoteIp).trim()
                        if (role == "cam" && ip.isNotEmpty()) {
                            val changed = BridgeState.camIp != ip
                            BridgeState.camIp = ip
                            BridgeState.lastCamSeen = System.currentTimeMillis()
                            if (changed) BridgeState.log("ESP32-CAM подключена: $ip")
                            else BridgeState.onUpdate?.invoke()
                        } else if (role == "c3" && ip.isNotEmpty()) {
                            val changed = BridgeState.c3Ip != ip
                            BridgeState.c3Ip = ip
                            BridgeState.lastC3Seen = System.currentTimeMillis()
                            if (changed) BridgeState.log("ESP32-C3 подключен: $ip")
                            else BridgeState.onUpdate?.invoke()
                        }
                        sendResponse(out, 200, "text/plain", "OK")
                    }

                    "/cam_ip" -> {
                        if (BridgeState.camIp.isNotEmpty()) {
                            sendResponse(out, 200, "text/plain", BridgeState.camIp)
                        } else {
                            sendResponse(out, 404, "text/plain", "")
                        }
                    }

                    "/trigger" -> {
                        sendResponse(out, 200, "application/json", "{\"ok\":1}")
                        if (method == "POST" && body.isNotEmpty()) {
                            val json = JSONObject(body)
                            val jobId = json.optInt("id", 0)
                            val photoId = json.optInt("photo_id", 0)
                            val camIp = json.optString("cam_ip", remoteIp).ifEmpty { remoteIp }
                            val prompt = json.optString("prompt", "Опиши фото")
                            if (camIp.isNotEmpty()) {
                                BridgeState.camIp = camIp
                                BridgeState.lastCamSeen = System.currentTimeMillis()
                            }
                            onTrigger(jobId, photoId, camIp, prompt)
                        } else if (params.isNotEmpty()) {
                            val jobId = params["id"]?.toIntOrNull() ?: 0
                            val photoId = params["photo_id"]?.toIntOrNull() ?: 0
                            val camIp = (params["cam_ip"] ?: remoteIp).ifEmpty { remoteIp }
                            val prompt = params["prompt"] ?: "Опиши фото"
                            if (camIp.isNotEmpty()) {
                                BridgeState.camIp = camIp
                                BridgeState.lastCamSeen = System.currentTimeMillis()
                            }
                            onTrigger(jobId, photoId, camIp, prompt)
                        }
                    }

                    else -> sendResponse(out, 404, "text/plain", "Not found")
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in q.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun sendResponse(out: OutputStream, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val status = when (code) {
            200 -> "200 OK"
            404 -> "404 Not Found"
            else -> "$code Error"
        }
        val headers = "HTTP/1.1 $status\r\n" +
            "Content-Type: $type; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}
