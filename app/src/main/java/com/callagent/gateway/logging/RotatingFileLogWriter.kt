package com.callagent.gateway.logging

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Thread-safe rotating UTF-8 file logger with strict bounded disk footprint (TZ §4.3).
 *
 * Line format:
 *   `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`
 *
 * File naming inside [logDir]:
 *   - Active file: `gateway.log`
 *   - Rotated backups: `gateway.log.1` .. `gateway.log.(maxFiles - 1)`
 *
 * Total files never exceed [maxFiles] and each file is rotated before exceeding
 * [maxFileSizeBytes] (except a single line larger than [maxFileSizeBytes], which is
 * written to a fresh file so log lines are never silently dropped).
 * Pure JVM class — free of Android SDK types.
 */
class RotatingFileLogWriter(
  private val logDir: File,
  private val baseFileName: String = DEFAULT_BASE_NAME,
  maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
  maxFiles: Int = DEFAULT_MAX_FILES,
  private val clockMillis: () -> Long = { System.currentTimeMillis() },
  timeZone: TimeZone = TimeZone.getDefault()
) {

  private val lock = Any()
  private var maxBytes: Long = maxFileSizeBytes.coerceAtLeast(MIN_FILE_SIZE_BYTES)
  private var maxFileCount: Int = maxFiles.coerceAtLeast(1)
  private var stream: BufferedOutputStream? = null
  private var currentFileSize: Long = 0L

  private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply {
    this.timeZone = timeZone
  }

  val activeFile: File
    get() = File(logDir, baseFileName)

  /**
   * Formats a structured log line using the configured clock and timezone.
   */
  fun formatLine(
    level: LogLevel,
    tag: String,
    message: String,
    callId: String? = null,
    timestampMs: Long = clockMillis()
  ): String {
    val ts = synchronized(lock) { timestampFormat.format(Date(timestampMs)) }
    val safeTag = tag.ifBlank { "Gateway" }.replace('\r', ' ').replace('\n', ' ')
    val safeCall = callId?.trim()?.takeIf { it.isNotEmpty() }
      ?.replace('\r', ' ')?.replace('\n', ' ') ?: "-"
    val safeMsg = LogRedactor.redact(message).replace("\r\n", "\n").replace('\r', '\n')
    val lines = safeMsg.split('\n')
    if (lines.size == 1) {
      return "$ts ${level.label} [call=$safeCall] [$safeTag] ${lines[0]}"
    }
    return buildString {
      lines.forEachIndexed { idx, line ->
        if (idx > 0) append('\n')
        val prefix = if (idx == 0) "" else "  | "
        append("$ts ${level.label} [call=$safeCall] [$safeTag] $prefix$line")
      }
    }
  }

  /**
   * Appends a redacted, formatted log entry and rotates files when needed.
   * Never throws on I/O errors.
   */
  fun write(
    level: LogLevel,
    tag: String,
    message: String,
    callId: String? = null
  ): Boolean {
    val line = formatLine(level, tag, message, callId) + "\n"
    val bytes = line.toByteArray(Charsets.UTF_8)
    synchronized(lock) {
      return try {
        ensureOpenLocked()
        if (currentFileSize > 0L && currentFileSize + bytes.size > maxBytes) {
          rotateLocked()
          ensureOpenLocked()
        }
        val out = stream ?: return false
        out.write(bytes)
        out.flush()
        currentFileSize += bytes.size
        true
      } catch (_: Exception) {
        closeStreamLocked()
        false
      }
    }
  }

  /**
   * Updates rotation policy dynamically on INI reload and prunes excess backups immediately.
   */
  fun updatePolicy(maxFileSizeBytes: Long, maxFiles: Int) {
    synchronized(lock) {
      maxBytes = maxFileSizeBytes.coerceAtLeast(MIN_FILE_SIZE_BYTES)
      maxFileCount = maxFiles.coerceAtLeast(1)
      pruneExcessBackupsLocked()
      if (currentFileSize > maxBytes) {
        rotateLocked()
      }
    }
  }

  /**
   * Lists existing log files in newest-first order (`gateway.log`, `gateway.log.1`, ...).
   */
  fun listLogFiles(): List<File> = synchronized(lock) {
    val out = mutableListOf<File>()
    val active = activeFile
    if (active.isFile) out += active
    for (i in 1 until maxFileCount) {
      val f = backupFile(i)
      if (f.isFile) out += f
    }
    out
  }

  fun close() {
    synchronized(lock) {
      closeStreamLocked()
    }
  }

  private fun ensureOpenLocked() {
    if (stream != null) return
    if (!logDir.exists()) {
      logDir.mkdirs()
      applyOwnerOnlyPermissions(logDir, isDirectory = true)
    }
    val file = activeFile
    val existed = file.exists()
    val fos = FileOutputStream(file, true)
    if (!existed) {
      applyOwnerOnlyPermissions(file, isDirectory = false)
    }
    currentFileSize = if (file.exists()) file.length() else 0L
    stream = BufferedOutputStream(fos)
  }

  private fun rotateLocked() {
    closeStreamLocked()
    val active = activeFile
    if (maxFileCount <= 1) {
      if (active.exists()) {
        active.delete()
      }
      currentFileSize = 0L
      return
    }
    val oldest = backupFile(maxFileCount - 1)
    if (oldest.exists()) {
      oldest.delete()
    }
    for (i in (maxFileCount - 2) downTo 1) {
      val src = backupFile(i)
      val dst = backupFile(i + 1)
      if (src.exists()) {
        if (dst.exists()) dst.delete()
        src.renameTo(dst)
      }
    }
    if (active.exists()) {
      val firstBackup = backupFile(1)
      if (firstBackup.exists()) firstBackup.delete()
      active.renameTo(firstBackup)
    }
    currentFileSize = 0L
  }

  private fun pruneExcessBackupsLocked() {
    val files = logDir.listFiles() ?: return
    val prefix = "$baseFileName."
    for (f in files) {
      if (!f.name.startsWith(prefix)) continue
      val idx = f.name.removePrefix(prefix).toIntOrNull() ?: continue
      if (idx >= maxFileCount) {
        f.delete()
      }
    }
  }

  private fun backupFile(index: Int): File = File(logDir, "$baseFileName.$index")

  private fun closeStreamLocked() {
    try {
      stream?.flush()
    } catch (_: Exception) {
    }
    try {
      stream?.close()
    } catch (_: Exception) {
    }
    stream = null
  }

  private fun applyOwnerOnlyPermissions(file: File, isDirectory: Boolean) {
    // 0600 for files, 0700 for directories on POSIX/Android filesystems.
    file.setReadable(false, false)
    file.setWritable(false, false)
    file.setExecutable(false, false)
    file.setReadable(true, true)
    file.setWritable(true, true)
    if (isDirectory) {
      file.setExecutable(true, true)
    }
  }

  companion object {
    const val DEFAULT_BASE_NAME = "gateway.log"
    const val DEFAULT_MAX_FILE_SIZE_BYTES = 1024L * 1024L
    const val DEFAULT_MAX_FILES = 5
    private const val MIN_FILE_SIZE_BYTES = 256L
  }
}
