package com.contextlens.translator.data

import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Thread-safe diagnostic ring buffer backed by an app-private rolling log file (`filesDir/diagnostic.log`).
 * Persists the latest 500 structured OCR/timeline/sorting lines across app restarts until exported or cleared.
 */
object DiagnosticLog {
    private const val MAX_LINES = 500
    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES + 16)
    @Volatile
    private var logFile: File? = null

    fun init(storageDir: File) {
        synchronized(lock) {
            storageDir.mkdirs()
            val f = File(storageDir, "diagnostic.log")
            logFile = f
            if (buffer.isEmpty() && f.isFile) {
                runCatching {
                    val existing = f.readLines(Charsets.UTF_8).takeLast(MAX_LINES)
                    buffer.addAll(existing)
                }
            }
        }
    }

    fun log(tag: String, message: String) {
        val ts = LocalTime.now().format(TIME_FMT)
        val line = "[$ts][$tag] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) buffer.removeFirst()
            buffer.addLast(line)
            val f = logFile
            if (f != null) {
                runCatching {
                    if (f.length() > 160_000L) {
                        f.writeText(buffer.joinToString("\n") + "\n", Charsets.UTF_8)
                    } else {
                        f.appendText(line + "\n", Charsets.UTF_8)
                    }
                }
            }
        }
    }

    fun dump(): String = synchronized(lock) {
        if (buffer.isEmpty()) "(尚無診斷紀錄)" else buffer.joinToString("\n")
    }

    fun count(): Int = synchronized(lock) { buffer.size }

    fun clear() = synchronized(lock) {
        buffer.clear()
        runCatching { logFile?.delete() }
    }
}
