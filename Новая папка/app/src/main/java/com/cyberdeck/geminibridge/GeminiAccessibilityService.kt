package com.cyberdeck.geminibridge

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        BridgeState.log("Служба автоуправления Gemini подключена ✓")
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

        val now = System.currentTimeMillis()
        if (now - BridgeState.jobStartedAt > 95_000L) {
            BridgeState.log("Таймаут ожидания ответа Gemini (95 с)")
            BridgeState.resetAutomation()
            return
        }

        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != "com.google.android.apps.bard" && pkg != "com.google.android.googlequicksearchbox") {
            return
        }

        if (stage == BridgeState.AutoStage.WAITING_TO_SEND) {
            if (now - BridgeState.jobStartedAt < 1300L) return

            // Если Gemini прикрепил только картинку без текста — вписываем промпт сами
            val edit = findEditText(root)
            if (edit != null && BridgeState.promptInjectedAt == 0L) {
                val cur = edit.text?.toString()?.trim() ?: ""
                val isPlaceholder = cur.isEmpty() ||
                    cur.equals("Ask Gemini", ignoreCase = true) ||
                    cur.equals("Спросить Gemini", ignoreCase = true) ||
                    cur.contains("Введите запрос", ignoreCase = true)
                if (isPlaceholder) {
                    val args = Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            BridgeState.activePrompt
                        )
                    }
                    edit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    BridgeState.promptInjectedAt = now
                    BridgeState.log("Промпт вставлен в поле Gemini")
                    return
                }
            }

            if (BridgeState.promptInjectedAt > 0L && now - BridgeState.promptInjectedAt < 500L) return

            val sendBtn = findSendButton(root)
            if (sendBtn != null && sendBtn.isEnabled) {
                if (clickNodeOrParent(sendBtn)) {
                    BridgeState.stage = BridgeState.AutoStage.WAITING_FOR_RESPONSE
                    BridgeState.sendClickedAt = now
                    lastScrapedText = ""
                    stableSince = 0L
                    BridgeState.log("Фото отправлено в Gemini, жду ответ...")
                }
            }
        } else if (stage == BridgeState.AutoStage.WAITING_FOR_RESPONSE) {
            if (now - BridgeState.sendClickedAt < 2500L) return

            if (hasStopButton(root)) {
                stableSince = 0L
                return
            }

            val answer = extractLatestAnswer(root, BridgeState.activePrompt)
            val hasActionButtons = hasResponseActions(root)

            if (answer.length >= 2) {
                if (answer != lastScrapedText) {
                    lastScrapedText = answer
                    stableSince = now
                } else {
                    val stableMs = now - stableSince
                    if ((hasActionButtons && stableMs >= 900L) || stableMs >= 2400L) {
                        val camIp = BridgeState.activeCamIp
                        val c3Ip = BridgeState.c3Ip
                        val pin = BridgeState.c3Pin
                        val jobId = BridgeState.activeJobId

                        BridgeState.lastResponseText = answer
                        BridgeState.resetAutomation()
                        deliverAnswer(c3Ip, pin, camIp, jobId, answer)
                        performGlobalAction(GLOBAL_ACTION_HOME)
                    }
                }
            }
        }
    }

    private fun deliverAnswer(c3Ip: String, pin: String, camIp: String, jobId: Int, answer: String) {
        Thread {
            val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            val title = "AI $stamp"

            if (c3Ip.isNotEmpty()) {
                BridgeState.log("Отправляю ответ в локальный хост дисплея ($c3Ip)...")
                val ok = DisplaySender.sendToDisplay(c3Ip, pin, title, answer)
                BridgeState.log(if (ok) "Ответ доставлен на дисплей ✓" else "Не удалось отправить на дисплей ⚠")
            } else {
                BridgeState.log("IP дисплея ESP32-C3 не найден — ответ сохранён только в логе")
            }

            if (jobId > 0 && camIp.isNotEmpty()) {
                DisplaySender.sendToCameraReply(camIp, jobId, answer)
            }
        }.start()
    }

    private fun findEditText(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString()?.contains("EditText", ignoreCase = true) == true && node.isEditable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findEditText(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun findSendButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        val isSend = desc.contains("send") || desc.contains("отправить") ||
            desc.contains("жіберу") || desc.contains("жөнөтүү") || desc.contains("gönder") ||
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
            desc.contains("listen") || desc.contains("прослушать") ||
            desc.contains("share") || desc.contains("поделиться")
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

        val promptSnippet = prompt.take(30).trim()
        val promptIdx = allTexts.indexOfLast {
            (promptSnippet.length >= 8 && it.contains(promptSnippet, ignoreCase = true)) ||
                it.contains("Ответь коротко по-русски", ignoreCase = true)
        }

        val candidates = if (promptIdx >= 0 && promptIdx + 1 < allTexts.size) {
            allTexts.subList(promptIdx + 1, allTexts.size)
        } else {
            allTexts
        }

        val ignored = setOf(
            "gemini", "ask gemini", "спросить gemini", "введите запрос",
            "show drafts", "показать черновики", "вы", "you", "new chat", "новый чат",
            "thinking", "анализ", "gemini can make mistakes, so double-check it",
            "gemini может допускать ошибки, поэтому проверяйте его ответы."
        )

        val filtered = candidates.map { it.trim() }.filter { txt ->
            txt.length > 1 &&
                txt.lowercase() !in ignored &&
                !txt.startsWith("Ask Gemini", ignoreCase = true) &&
                !txt.startsWith("Спросить Gemini", ignoreCase = true) &&
                !txt.startsWith("gemini_capture", ignoreCase = true)
        }

        return filtered.joinToString("\n").trim()
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        if (node.className?.toString()?.contains("EditText", ignoreCase = true) != true) {
            val t = node.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) out.add(t)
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
}
