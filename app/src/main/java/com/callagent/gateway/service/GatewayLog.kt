package com.callagent.gateway.service

import android.content.Context
import android.util.Log
import com.callagent.gateway.logging.LogLevel
import com.callagent.gateway.logging.LogRedactor
import com.callagent.gateway.logging.RotatingFileLogWriter
import java.io.File

/**
 * Unified structured gateway logger writing simultaneously to Android `logcat`
 * and app-private rotating log files (`files/logs/gateway.log[.1..N]`, mode `0600`).
 *
 * All messages pass through [LogRedactor] before hitting either sink so passwords,
 * Digest auth responses, SRTP inline keys, and SMS bodies never leak.
 */
object GatewayLog {

  private val lock = Any()

  @Volatile
  var minLevel: LogLevel = LogLevel.INFO
    private set

  @Volatile
  var sipTraceEnabled: Boolean = false
    private set

  @Volatile
  var currentCallId: String? = null

  @Volatile
  private var writer: RotatingFileLogWriter? = null

  @Volatile
  var logsDirPath: String = ""
    private set

  fun init(context: Context) {
    synchronized(lock) {
      if (writer != null) return
      val dir = File(context.applicationContext.filesDir, LOGS_SUBDIR)
      logsDirPath = dir.absolutePath
      writer = RotatingFileLogWriter(
        logDir = dir,
        maxFileSizeBytes = RotatingFileLogWriter.DEFAULT_MAX_FILE_SIZE_BYTES,
        maxFiles = RotatingFileLogWriter.DEFAULT_MAX_FILES
      )
    }
  }

  fun configure(
    level: LogLevel,
    sipTrace: Boolean,
    maxFileSizeKb: Int,
    maxFiles: Int
  ) {
    synchronized(lock) {
      minLevel = level
      sipTraceEnabled = sipTrace
      writer?.updatePolicy(
        maxFileSizeBytes = maxFileSizeKb.toLong() * 1024L,
        maxFiles = maxFiles
      )
    }
  }

  fun d(tag: String, message: String, callId: String? = currentCallId) {
    log(LogLevel.DEBUG, tag, message, callId)
  }

  fun i(tag: String, message: String, callId: String? = currentCallId) {
    log(LogLevel.INFO, tag, message, callId)
  }

  fun w(tag: String, message: String, callId: String? = currentCallId) {
    log(LogLevel.WARN, tag, message, callId)
  }

  fun e(tag: String, message: String, throwable: Throwable? = null, callId: String? = currentCallId) {
    val full = if (throwable != null) {
      "$message (${throwable.javaClass.simpleName}: ${throwable.message})"
    } else {
      message
    }
    log(LogLevel.ERROR, tag, full, callId, throwable)
  }

  /**
   * Diagnostic SIP wire trace sink — emits ONLY when `logging.sip_trace = true`,
   * always redacted through [LogRedactor.redactSipTrace].
   */
  fun sipTrace(tag: String, rawMessage: String, callId: String? = currentCallId) {
    if (!sipTraceEnabled) return
    val redacted = LogRedactor.redactSipTrace(rawMessage)
    Log.d(tag, redacted)
    writer?.write(LogLevel.DEBUG, tag, redacted, callId)
  }

  fun log(
    level: LogLevel,
    tag: String,
    message: String,
    callId: String? = currentCallId,
    throwable: Throwable? = null
  ) {
    if (!minLevel.allows(level)) return
    val safe = LogRedactor.redact(message)
    val logcatLine = if (!callId.isNullOrBlank()) "[call=$callId] $safe" else safe
    when (level) {
      LogLevel.DEBUG -> Log.d(tag, logcatLine)
      LogLevel.INFO -> Log.i(tag, logcatLine)
      LogLevel.WARN -> Log.w(tag, logcatLine)
      LogLevel.ERROR -> if (throwable != null) Log.e(tag, logcatLine, throwable) else Log.e(tag, logcatLine)
    }
    writer?.write(level, tag, safe, callId)
  }

  fun close() {
    synchronized(lock) {
      writer?.close()
      writer = null
    }
  }

  const val LOGS_SUBDIR = "logs"
}
