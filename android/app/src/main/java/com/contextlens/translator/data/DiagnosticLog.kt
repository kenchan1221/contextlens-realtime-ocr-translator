package com.contextlens.translator.data

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Thread-safe persistent diagnostic log backed by `filesDir/diagnostic.log`.
 * Appends continuously across app restarts until explicitly cleared from Settings.
 */
object DiagnosticLog {
    private const val MAX_FILE_BYTES = 10L * 1024L * 1024L // 10 MB safety ceiling
    private val TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val lock = Any()
    private val memoryLines = ArrayList<String>(256)
    @Volatile
    private var logFile: File? = null
    @Volatile
    private var lineCount: Int = 0

    fun init(storageDir: File) {
        synchronized(lock) {
            storageDir.mkdirs()
            val f = File(storageDir, "diagnostic.log")
            logFile = f
            if (f.isFile) {
                runCatching {
                    var cnt = 0
                    f.forEachLine(Charsets.UTF_8) { cnt++ }
                    lineCount = cnt
                }
            } else {
                lineCount = memoryLines.size
            }
        }
    }

    fun log(tag: String, message: String) {
        val ts = LocalDateTime.now().format(TIME_FMT)
        val line = "[$ts][$tag] $message"
        synchronized(lock) {
            val f = logFile
            if (f != null) {
                runCatching {
                    if (f.length() > MAX_FILE_BYTES) {
                        val tail = f.readLines(Charsets.UTF_8).takeLast(20_000)
                        f.writeText(tail.joinToString("\n") + "\n" + line + "\n", Charsets.UTF_8)
                        lineCount = tail.size + 1
                    } else {
                        f.appendText(line + "\n", Charsets.UTF_8)
                        lineCount++
                    }
                }
            } else {
                memoryLines.add(line)
                lineCount = memoryLines.size
            }
        }
    }

    fun dump(): String = synchronized(lock) {
        val f = logFile
        if (f != null && f.isFile) {
            val txt = runCatching { f.readText(Charsets.UTF_8) }.getOrNull().orEmpty().trimEnd()
            if (txt.isEmpty()) "(尚無診斷紀錄)" else txt
        } else {
            if (memoryLines.isEmpty()) "(尚無診斷紀錄)" else memoryLines.joinToString("\n")
        }
    }

    fun count(): Int = synchronized(lock) { lineCount }

    fun clear() = synchronized(lock) {
        memoryLines.clear()
        lineCount = 0
        runCatching { logFile?.delete() }
    }
}
