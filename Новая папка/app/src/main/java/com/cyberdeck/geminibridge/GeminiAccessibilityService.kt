package com.cyberdeck.geminibridge

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class GeminiAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastScrapedText = ""
    private var stableSince = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            try {
                processUiStep()
            } catch (_: Exception) {}
            handler.postDelayed(this, 600)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        BridgeState.log("Служба автонажатия (Accessibility) подключена ✓")
        handler.post(tickRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (BridgeState.stage != BridgeState.AutoStage.IDLE) {
            processUiStep()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        super.onDestroy()
    }

    private fun processUiStep() {
        val stage = BridgeState.stage
        if (stage == BridgeState.AutoStage.IDLE) return

        if (System.currentTimeMillis() - BridgeState.jobStartedAt > 90_000L) {
            BridgeState.log("Таймаут ожидания Gemini (90 с)")
            BridgeState.resetAutomation()
            return
        }

        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != "com.google.android.apps.bard" && pkg != "com.google.android.googlequicksearchbox") {
            return
        }

        if (stage == BridgeState.AutoStage.WAITING_TO_SEND) {
            val sendBtn = findSendButton(root)
            if (sendBtn != null && sendBtn.isEnabled) {
                if (System.currentTimeMillis() - BridgeState.jobStartedAt < 1200L) return
                val clicked = clickNodeOrParent(sendBtn)
                if (clicked) {
                    BridgeState.stage = BridgeState.AutoStage.WAITING_FOR_RESPONSE
                    BridgeState.sendClickedAt = System.currentTimeMillis()
                    lastScrapedText = ""
                    stableSince = 0L
                    BridgeState.log("Нажата кнопка «Отправить», ждём ответ Gemini...")
                }
            }
        } else if (stage == BridgeState.AutoStage.WAITING_FOR_RESPONSE) {
            val elapsedSinceSend = System.currentTimeMillis() - BridgeState.sendClickedAt
            if (elapsedSinceSend < 2500L) return

            if (hasStopButton(root)) {
                stableSince = 0L
                return
            }

            val answer = extractLatestAnswer(root, BridgeState.activePrompt)
            val hasActionButtons = hasResponseActions(root)

            if (answer.length >= 2) {
                if (answer != lastScrapedText) {
                    lastScrapedText = answer
                    stableSince = System.currentTimeMillis()
                } else {
                    val stableMs = System.currentTimeMillis() - stableSince
                    if ((hasActionButtons && stableMs >= 900L) || stableMs >= 2200L) {
                        val camIp = BridgeState.activeCamIp
                        val jobId = BridgeState.activeJobId
                        BridgeState.lastResponseText = answer
                        BridgeState.resetAutomation()
                        sendAnswerToCamera(camIp, jobId, answer)
                        performGlobalAction(GLOBAL_ACTION_HOME)
                    }
                }
            }
        }
    }

    private fun findSendButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        val isSend = desc.contains("send") || desc.contains("отправить") ||
            desc.contains("жіберу") || desc.contains("gönder") ||
            text == "send" || text == "отправить" ||
            viewId.endsWith("send_button") || viewId.contains("submit")

        if (isSend && (node.isClickable || node.parent?.isClickable == true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findSendButton(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun hasStopButton(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        if (desc.contains("stop generating") || desc.contains("stop response") ||
            desc == "stop" || desc.contains("остановить") || viewId.contains("stop_button")
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasStopButton(node.getChild(i))) return true
        }
        return false
    }

    private fun hasResponseActions(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (desc.contains("copy") || desc.contains("копировать") ||
            desc.contains("good response") || desc.contains("хороший ответ") ||
            desc.contains("listen") || desc.contains("прослушать")
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasResponseActions(node.getChild(i))) return true
        }
        return false
    }

    private fun extractLatestAnswer(root: AccessibilityNodeInfo, prompt: String): String {
        val allTexts = mutableListOf<String>()
        collectTexts(root, allTexts)

        val promptSnippet = prompt.takeLast(35).trim()
        val promptIdx = allTexts.indexOfLast {
            it.contains(promptSnippet, ignoreCase = true) ||
                it.contains("Ты — помощник портативного устройства", ignoreCase = true)
        }

        val candidates = if (promptIdx >= 0 && promptIdx + 1 < allTexts.size) {
            allTexts.subList(promptIdx + 1, allTexts.size)
        } else {
            allTexts
        }

        val ignored = setOf(
            "gemini", "ask gemini", "спросить gemini", "введите запрос",
            "show drafts", "показать черновики", "вы", "you", "new chat", "новый чат",
            "gemini can make mistakes, so double-check it",
            "gemini может допускать ошибки, поэтому проверяйте его ответы."
        )

        val filtered = candidates.map { it.trim() }.filter { txt ->
            txt.length > 1 &&
                txt.lowercase() !in ignored &&
                !txt.startsWith("Ask Gemini", ignoreCase = true) &&
                !txt.startsWith("Спросить Gemini", ignoreCase = true)
        }

        return filtered.joinToString("\n").trim()
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) {
            out.add(t)
        }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), out)
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var p = node.parent
        var depth = 0
        while (p != null && depth < 4) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            p = p.parent
            depth++
        }
        return false
    }

    private fun sendAnswerToCamera(camIp: String, jobId: Int, answer: String) {
        Thread {
            try {
                val clean = answer.replace("**", "").replace("`", "").trim()
                BridgeState.log("Отправляю ответ на дисплей (${clean.length} симв.)...")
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
                BridgeState.log(if (code == 200) "Ответ успешно доставлен на дисплей ✓" else "Ошибка доставки: HTTP $code")
            } catch (e: Exception) {
                BridgeState.log("Ошибка отправки ответа: ${e.message}")
            }
        }.start()
    }
}
