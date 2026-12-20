package com.contextlens.translator.data

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Lightweight thread-safe in-memory diagnostic ring buffer (no disk writes unless user exports).
 * Captures OCR date-divider raw text, bubble timestamps, timeline anchor/promotion decisions,
 * and deduplication/sorting events so date or ordering bugs can be diagnosed deterministically.
 */
object DiagnosticLog {
    private const val MAX_LINES = 500
    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES + 16)

    fun log(tag: String, message: String) {
        val ts = LocalTime.now().format(TIME_FMT)
        val line = "[$ts][$tag] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) buffer.removeFirst()
            buffer.addLast(line)
        }
    }

    fun dump(): String = synchronized(lock) {
        if (buffer.isEmpty()) "(尚無診斷紀錄)" else buffer.joinToString("\n")
    }

    fun count(): Int = synchronized(lock) { buffer.size }

    fun clear() = synchronized(lock) { buffer.clear() }
}
