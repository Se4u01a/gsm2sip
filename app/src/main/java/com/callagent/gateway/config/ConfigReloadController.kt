package com.callagent.gateway.config

/**
 * Pure state machine implementing safe atomic INI reload semantics (TZ §4.2).
 *
 * Implements all 5 required cases:
 *  1. Invalid INI at runtime -> keep running on last accepted valid config, report errors.
 *  2. Invalid or missing INI at startup -> do not start SIP, stay in `WAITING_FOR_VALID_CONFIG`,
 *     and auto-start as soon as a valid INI arrives.
 *  3. Valid change affecting active call -> queue latest valid version as `pendingConfig`
 *     (coalescing multiple edits) and apply immediately upon return to `IDLE`.
 *     Non-disruptive changes (logging level, agent_vol_step, etc.) apply live without restart.
 *  4. Local apply failure (e.g. local port bind / startup exception) -> roll back to previous
 *     known good config and release failed resources.
 *  5. SIP server unreachable / registration failure -> network error, NOT a config error;
 *     this controller is never rolled back on registration/network failures.
 *
 * Pure JVM domain class — free of Android SDK types.
 */
class ConfigReloadController {

  enum class State {
    UNINITIALIZED,
    WAITING_FOR_VALID_CONFIG,
    ACTIVE
  }

  sealed class Action {
    data object NoChange : Action()

    data class WaitForValidConfig(val errors: List<String>) : Action()

    data class KeepActiveOnError(
      val active: GatewayIniConfig,
      val errors: List<String>
    ) : Action()

    data class ApplyInitial(
      val config: GatewayIniConfig,
      val fingerprint: String,
      val warnings: List<String>
    ) : Action()

    data class ApplyLiveOnly(
      val config: GatewayIniConfig,
      val fingerprint: String,
      val changedKeys: List<String>,
      val warnings: List<String>
    ) : Action()

    data class DeferUntilIdle(
      val pending: GatewayIniConfig,
      val fingerprint: String,
      val changedKeys: List<String>,
      val warnings: List<String>
    ) : Action()

    data class ApplyRestart(
      val previous: GatewayIniConfig,
      val next: GatewayIniConfig,
      val fingerprint: String,
      val changedKeys: List<String>,
      val warnings: List<String>
    ) : Action()

    data class RollbackToPrevious(
      val previous: GatewayIniConfig,
      val failed: GatewayIniConfig,
      val error: String
    ) : Action()

    data class StartupApplyFailed(
      val failed: GatewayIniConfig,
      val error: String
    ) : Action()
  }

  private val lock = Any()

  var state: State = State.UNINITIALIZED
    private set

  var activeConfig: GatewayIniConfig? = null
    private set

  var activeFingerprint: String? = null
    private set

  var pendingConfig: GatewayIniConfig? = null
    private set

  private var pendingFingerprint: String? = null
  private var pendingWarnings: List<String> = emptyList()

  var lastError: String? = null
    private set

  /**
   * Evaluates newly read INI file content and returns the exact action the service must take.
   */
  fun onConfigContent(rawText: String, fingerprint: String, callActive: Boolean): Action =
    synchronized(lock) {
      val current = activeConfig
      if (current != null && fingerprint == activeFingerprint && pendingConfig == null) {
        return Action.NoChange
      }
      if (pendingConfig != null && fingerprint == pendingFingerprint) {
        return Action.NoChange
      }

      when (val validated = GatewayIniValidator.parseAndValidate(rawText)) {
        is GatewayIniValidator.Result.Invalid -> {
          lastError = validated.summary
          if (current == null) {
            state = State.WAITING_FOR_VALID_CONFIG
            Action.WaitForValidConfig(validated.errors)
          } else {
            Action.KeepActiveOnError(current, validated.errors)
          }
        }

        is GatewayIniValidator.Result.Valid -> {
          val next = validated.config
          if (current == null) {
            lastError = null
            Action.ApplyInitial(next, fingerprint, validated.warnings)
          } else if (next == current) {
            // Content formatting/comments changed, semantic config identical.
            activeFingerprint = fingerprint
            pendingConfig = null
            pendingFingerprint = null
            pendingWarnings = emptyList()
            lastError = null
            Action.NoChange
          } else {
            val changedKeys = next.diffKeys(current)
            if (!next.requiresRuntimeRestartComparedTo(current)) {
              // Non-disruptive live update (logging, volume trim, Wi-Fi rescue flag).
              activeConfig = next
              activeFingerprint = fingerprint
              lastError = null
              // If an earlier restart-requiring config was queued during a call, drop it because
              // the latest file on disk no longer differs from active in any restart-requiring field.
              if (pendingConfig != null) {
                pendingConfig = null
                pendingFingerprint = null
                pendingWarnings = emptyList()
              }
              Action.ApplyLiveOnly(next, fingerprint, changedKeys, validated.warnings)
            } else if (callActive) {
              // Replace any older pending config so only the LATEST valid version applies on IDLE.
              pendingConfig = next
              pendingFingerprint = fingerprint
              pendingWarnings = validated.warnings
              lastError = null
              Action.DeferUntilIdle(next, fingerprint, changedKeys, validated.warnings)
            } else {
              pendingConfig = null
              pendingFingerprint = null
              pendingWarnings = emptyList()
              lastError = null
              Action.ApplyRestart(
                previous = current,
                next = next,
                fingerprint = fingerprint,
                changedKeys = changedKeys,
                warnings = validated.warnings
              )
            }
          }
        }
      }
    }

  /**
   * Handles a missing or unreadable INI file.
   */
  fun onMissingOrUnreadable(reason: String): Action = synchronized(lock) {
    lastError = reason
    val current = activeConfig
    if (current == null) {
      state = State.WAITING_FOR_VALID_CONFIG
      Action.WaitForValidConfig(listOf(reason))
    } else {
      Action.KeepActiveOnError(current, listOf(reason))
    }
  }

  /**
   * Called by the service when the bridge transitions to `IDLE`.
   * If a valid restart-requiring config was queued during the call, pops and returns [Action.ApplyRestart].
   */
  fun onCallBecameIdle(): Action = synchronized(lock) {
    val queued = pendingConfig ?: return Action.NoChange
    val fp = pendingFingerprint ?: ""
    val warnings = pendingWarnings
    pendingConfig = null
    pendingFingerprint = null
    pendingWarnings = emptyList()

    val current = activeConfig
    if (current == null) {
      return Action.ApplyInitial(queued, fp, warnings)
    }
    if (queued == current) {
      activeFingerprint = fp
      return Action.NoChange
    }
    return Action.ApplyRestart(
      previous = current,
      next = queued,
      fingerprint = fp,
      changedKeys = queued.diffKeys(current),
      warnings = warnings
    )
  }

  /**
   * Marks an [Action.ApplyInitial] or [Action.ApplyRestart] as successfully started locally.
   */
  fun onApplySucceeded(applied: GatewayIniConfig, fingerprint: String) = synchronized(lock) {
    activeConfig = applied
    activeFingerprint = fingerprint
    state = State.ACTIVE
    lastError = null
  }

  /**
   * Handles a local apply failure (e.g. local port bind error or native startup exception).
   * Never call this for SIP server unreachability / remote registration failures!
   */
  fun onLocalApplyFailed(failed: GatewayIniConfig, error: String): Action = synchronized(lock) {
    lastError = error
    val previous = activeConfig
    if (previous != null) {
      state = State.ACTIVE
      Action.RollbackToPrevious(previous = previous, failed = failed, error = error)
    } else {
      state = State.WAITING_FOR_VALID_CONFIG
      Action.StartupApplyFailed(failed = failed, error = error)
    }
  }
}
