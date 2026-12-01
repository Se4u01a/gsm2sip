package com.callagent.gateway.logging

/**
 * Structured logging levels for the gateway (TZ §4.3).
 * Pure JVM domain enum — free of Android SDK types.
 */
enum class LogLevel(val priority: Int, val label: String) {
  DEBUG(0, "DEBUG"),
  INFO(1, "INFO"),
  WARN(2, "WARN"),
  ERROR(3, "ERROR");

  fun allows(messageLevel: LogLevel): Boolean = messageLevel.priority >= priority

  companion object {
    fun parseOrNull(raw: String): LogLevel? = when (raw.trim().uppercase()) {
      "DEBUG" -> DEBUG
      "INFO" -> INFO
      "WARN", "WARNING" -> WARN
      "ERROR" -> ERROR
      else -> null
    }
  }
}
