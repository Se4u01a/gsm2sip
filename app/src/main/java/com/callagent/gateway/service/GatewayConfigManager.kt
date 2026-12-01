package com.callagent.gateway.service

import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import com.callagent.gateway.config.ConfigReloadController
import com.callagent.gateway.config.GatewayIniConfig
import com.callagent.gateway.config.SharedPrefsMigrator
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Android-side manager for app-private `files/config/gateway.ini` (TZ §4.1–4.2).
 *
 * Responsibilities:
 *  - Owns `File(context.filesDir, "config/gateway.ini")` (`0700` dir, `0600` file).
 *  - Performs one-time migration from legacy `SharedPreferences("gateway")` (preserving
 *    SMS queues and call history untouched, dropping `codec`, `call_monitor` and placeholders).
 *  - Watches the config *directory* via [FileObserver] (`CLOSE_WRITE | MOVED_TO | CREATE | DELETE | ATTRIB`)
 *    so both in-place edits and atomic temp-file `mv` replacements trigger a debounced reload.
 *  - Delegates all reload / deferral / rollback decisions to pure [ConfigReloadController].
 */
class GatewayConfigManager(
  private val context: Context,
  private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
  private val handler: Handler = Handler(Looper.getMainLooper())
) {

  val configDir: File = File(context.applicationContext.filesDir, CONFIG_SUBDIR)
  val configFile: File = File(configDir, CONFIG_FILE_NAME)
  val migrationMarkerFile: File = File(configDir, MIGRATION_MARKER_NAME)
  val controller: ConfigReloadController = ConfigReloadController()

  val configPath: String get() = configFile.absolutePath
  val activeConfig: GatewayIniConfig? get() = controller.activeConfig
  val pendingConfig: GatewayIniConfig? get() = controller.pendingConfig
  val lastError: String? get() = controller.lastError

  private var observer: FileObserver? = null
  private var pendingDebounce: Runnable? = null

  /**
   * Ensures `files/config/` exists with `0700` permissions and performs one-time migration
   * from legacy `SharedPreferences("gateway")` if `gateway.ini` does not exist yet.
   */
  fun ensureMigratedOnce(): SharedPrefsMigrator.Outcome {
    ensureConfigDir()
    if (configFile.exists() || migrationMarkerFile.exists()) {
      return SharedPrefsMigrator.Outcome.NothingToMigrate
    }
    val prefs = context.applicationContext.getSharedPreferences("gateway", Context.MODE_PRIVATE)
    val outcome = SharedPrefsMigrator.migrate(prefs.all)
    if (outcome is SharedPrefsMigrator.Outcome.Migrated) {
      writeIniAtomically(outcome.iniText)
      createMarker()
      GatewayLog.i(
        TAG,
        "Migrated legacy SharedPreferences -> $configPath " +
          "(skipped=${outcome.skippedKeys.ifEmpty { listOf("none") }.joinToString()}, " +
          "warnings=${outcome.warnings.size}; ${outcome.config.toRedactedSummary()})"
      )
      for (w in outcome.warnings) {
        GatewayLog.w(TAG, "Migration: $w")
      }
    }
    return outcome
  }

  /**
   * Reads `gateway.ini` from disk and runs [ConfigReloadController.onConfigContent].
   */
  fun evaluateDiskConfig(callActive: Boolean): ConfigReloadController.Action {
    ensureConfigDir()
    if (!configFile.isFile) {
      return controller.onMissingOrUnreadable("Config file not found: $configPath")
    }
    val rawText = try {
      configFile.readText(Charsets.UTF_8)
    } catch (e: Exception) {
      return controller.onMissingOrUnreadable("Cannot read $configPath: ${e.message}")
    }
    val fp = sha256Hex(rawText)
    return controller.onConfigContent(rawText, fp, callActive)
  }

  /**
   * Writes INI text atomically into `files/config/gateway.ini` with `0600` owner-only mode.
   */
  fun writeIniAtomically(iniText: String) {
    ensureConfigDir()
    val tmp = File(configDir, "$CONFIG_FILE_NAME.tmp")
    FileOutputStream(tmp).use { fos ->
      fos.write(iniText.toByteArray(Charsets.UTF_8))
      fos.fd.sync()
    }
    applyOwnerOnlyPermissions(tmp, isDirectory = false)
    if (!tmp.renameTo(configFile)) {
      // Fallback copy if rename fails on unusual filesystem
      configFile.writeText(iniText, Charsets.UTF_8)
      tmp.delete()
    }
    applyOwnerOnlyPermissions(configFile, isDirectory = false)
  }

  /**
   * Starts watching `files/config/` for changes to `gateway.ini` (including atomic `mv`).
   */
  fun startWatching(onChanged: () -> Unit) {
    ensureConfigDir()
    stopWatching()
    val mask = FileObserver.CLOSE_WRITE or
      FileObserver.MOVED_TO or
      FileObserver.CREATE or
      FileObserver.DELETE or
      FileObserver.ATTRIB

    val scheduleReload = { path: String? ->
      if (path == null || path == CONFIG_FILE_NAME) {
        pendingDebounce?.let { handler.removeCallbacks(it) }
        val task = Runnable {
          pendingDebounce = null
          onChanged()
        }
        pendingDebounce = task
        handler.postDelayed(task, debounceMs)
      }
    }

    val obs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      object : FileObserver(configDir, mask) {
        override fun onEvent(event: Int, path: String?) {
          scheduleReload(path)
        }
      }
    } else {
      @Suppress("DEPRECATION")
      object : FileObserver(configDir.absolutePath, mask) {
        override fun onEvent(event: Int, path: String?) {
          scheduleReload(path)
        }
      }
    }
    obs.startWatching()
    observer = obs
    GatewayLog.i(TAG, "Watching config directory: ${configDir.absolutePath}")
  }

  fun stopWatching() {
    pendingDebounce?.let { handler.removeCallbacks(it) }
    pendingDebounce = null
    try {
      observer?.stopWatching()
    } catch (_: Exception) {
    }
    observer = null
  }

  private fun ensureConfigDir() {
    if (!configDir.exists()) {
      configDir.mkdirs()
    }
    applyOwnerOnlyPermissions(configDir, isDirectory = true)
  }

  private fun createMarker() {
    try {
      migrationMarkerFile.writeText("migrated_v1\n", Charsets.UTF_8)
      applyOwnerOnlyPermissions(migrationMarkerFile, isDirectory = false)
    } catch (e: Exception) {
      GatewayLog.w(TAG, "Failed to write migration marker: ${e.message}")
    }
  }

  private fun applyOwnerOnlyPermissions(file: File, isDirectory: Boolean) {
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
    private const val TAG = "GatewayConfig"
    const val CONFIG_SUBDIR = "config"
    const val CONFIG_FILE_NAME = "gateway.ini"
    private const val MIGRATION_MARKER_NAME = ".migrated_from_prefs"
    const val DEFAULT_DEBOUNCE_MS = 300L

    fun defaultConfigPath(context: Context): String =
      File(File(context.applicationContext.filesDir, CONFIG_SUBDIR), CONFIG_FILE_NAME).absolutePath

    fun sha256Hex(text: String): String {
      val digest = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
      return digest.joinToString("") { "%02x".format(it) }
    }
  }
}
