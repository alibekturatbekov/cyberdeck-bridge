package com.cyberdeck.geminibridge

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object BridgeState {
    @Volatile var camIp: String = ""
    @Volatile var c3Ip: String = ""
    @Volatile var c3Pin: String = "1234"
    @Volatile var defaultPrompt: String =
        "Ответь коротко по-русски без Markdown и приветствий. Если на фото задача или вопрос — дай сначала итог, потом кратко шаги. Если текст — перепиши кратко."

    @Volatile var lastCamSeen: Long = 0L
    @Volatile var lastC3Seen: Long = 0L
    @Volatile var lastPhotoId: Int = -1

    enum class AutoStage { IDLE, WAITING_TO_SEND, WAITING_FOR_RESPONSE }

    @Volatile var stage: AutoStage = AutoStage.IDLE
    @Volatile var activeJobId: Int = 0
    @Volatile var activeCamIp: String = ""
    @Volatile var activePrompt: String = ""
    @Volatile var jobStartedAt: Long = 0L
    @Volatile var sendClickedAt: Long = 0L
    @Volatile var promptInjectedAt: Long = 0L
    @Volatile var lastHandledJobId: Int = -1
    @Volatile var lastResponseText: String = ""

    private val logs = CopyOnWriteArrayList<String>()
    @Volatile var onUpdate: (() -> Unit)? = null

    fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logs.add(0, "[$ts] $msg")
        while (logs.size > 60) logs.removeAt(logs.size - 1)
        onUpdate?.invoke()
    }

    fun getLogsText(): String = logs.joinToString("\n")

    fun startAutomation(jobId: Int, cameraIp: String, prompt: String) {
        activeJobId = jobId
        activeCamIp = cameraIp
        activePrompt = prompt
        jobStartedAt = System.currentTimeMillis()
        sendClickedAt = 0L
        promptInjectedAt = 0L
        stage = AutoStage.WAITING_TO_SEND
        log("Запуск Gemini (job #$jobId)...")
    }

    fun resetAutomation() {
        stage = AutoStage.IDLE
        activeJobId = 0
        promptInjectedAt = 0L
        onUpdate?.invoke()
    }
}
