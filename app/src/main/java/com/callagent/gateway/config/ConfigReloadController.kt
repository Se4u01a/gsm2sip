package com.callagent.gateway.config

/**
 * Pure state machine implementing safe atomic INI reload semantics (TZ §4.2).
 *
 * Implements all 5 required cases:
 *  1. Invalid INI at runtime -> keep running on last accepted valid config, report errors.
 *  2. Invalid or missing INI at startup -> do not start SIP, stay in `WAITING_FOR_VALID_CONFIG`,
 *     and auto-start as soon as a valid INI arrives.
 *  3. Valid change affecting active call -> apply any non-disruptive live parameters
 *     immediately (`logging.*`, `audio.agent_vol_step`, `audio.audio_diag`, `sms.translit_ascii`,
 *     `recovery.screen_off_wifi_rescue`), while queueing the latest full valid version as
 *     `pendingConfig` (coalescing multiple edits) to apply immediately upon return to `IDLE`.
 *  4. Local apply failure (e.g. local port bind / startup exception) -> roll back to previous
 *     known good config and release failed resources.
 *  5. SIP server unreachable / registration failure -> network error, NOT a config error;
 *     this controller is never rolled back on registration/network failures.
 *
 * Serialization invariant:
 *  - Tracks any in-flight startup or restart apply ([inFlightConfig]). Duplicate reloads of
 *    the same fingerprint while applying are ignored ([Action.NoChange]), and newer valid
 *    edits arriving during an in-flight apply are queued as [pendingConfig] and evaluated
 *    immediately when [onApplySucceeded] finishes so a stale restart can never overwrite a
 *    newer configuration.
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
      val warnings: List<String>,
      val liveApplied: GatewayIniConfig? = null,
      val liveChangedKeys: List<String> = emptyList()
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

  var inFlightConfig: GatewayIniConfig? = null
    private set

  private var inFlightFingerprint: String? = null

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
      val inFlight = inFlightConfig
      val current = activeConfig
      if (inFlight == null && current != null && fingerprint == activeFingerprint && pendingConfig == null) {
        // Restoring the exact last working INI after a rejected invalid edit clears lastError
        // without restarting SIP (R4-06).
        lastError = null
        return Action.NoChange
      }
      if (inFlight != null && fingerprint == inFlightFingerprint && pendingConfig == null) {
        lastError = null
        return Action.NoChange
      }
      if (pendingConfig != null && fingerprint == pendingFingerprint) {
        lastError = null
        return Action.NoChange
      }

      when (val validated = GatewayIniValidator.parseAndValidate(rawText)) {
        is GatewayIniValidator.Result.Invalid -> {
          lastError = validated.summary
          val baseline = current ?: inFlight
          if (baseline == null) {
            state = State.WAITING_FOR_VALID_CONFIG
            Action.WaitForValidConfig(validated.errors)
          } else {
            Action.KeepActiveOnError(baseline, validated.errors)
          }
        }

        is GatewayIniValidator.Result.Valid -> {
          val next = validated.config
          if (inFlight != null) {
            lastError = null
            if (next == inFlight) {
              // Latest disk content matches the config already being applied.
              pendingConfig = null
              pendingFingerprint = null
              pendingWarnings = emptyList()
              Action.NoChange
            } else {
              // Queue latest valid config until the in-flight apply completes so a late
              // restart completion can never overwrite a newer edit.
              pendingConfig = next
              pendingFingerprint = fingerprint
              pendingWarnings = validated.warnings
              Action.DeferUntilIdle(
                pending = next,
                fingerprint = fingerprint,
                changedKeys = next.diffKeys(inFlight),
                warnings = validated.warnings
              )
            }
          } else if (current == null) {
            lastError = null
            pendingConfig = null
            pendingFingerprint = null
            pendingWarnings = emptyList()
            inFlightConfig = next
            inFlightFingerprint = fingerprint
            Action.ApplyInitial(next, fingerprint, validated.warnings)
          } else {
            evaluateTransitionFromActiveLocked(
              current = current,
              next = next,
              fingerprint = fingerprint,
              warnings = validated.warnings,
              callActive = callActive
            )
          }
        }
      }
    }

  /**
   * Computes the authoritative service config status label from controller state so
   * [Action.NoChange] after restoring a valid INI (or cancelling a deferred edit)
   * clears stale `CONFIG_ERROR` / `PENDING_RELOAD` labels (R4-06).
   */
  fun deriveStatusLabel(currentLabel: String, hasRuntime: Boolean): String = synchronized(lock) {
    when {
      lastError != null -> "CONFIG_ERROR"
      pendingConfig != null -> "PENDING_RELOAD"
      !hasRuntime && activeConfig?.sip?.autoconnect == false -> "AUTOCONNECT_OFF"
      activeConfig != null -> "OK"
      else -> currentLabel
    }
  }

  /**
   * Handles a missing or unreadable INI file.
   */
  fun onMissingOrUnreadable(reason: String): Action = synchronized(lock) {
    lastError = reason
    val baseline = activeConfig ?: inFlightConfig
    if (baseline == null) {
      state = State.WAITING_FOR_VALID_CONFIG
      Action.WaitForValidConfig(listOf(reason))
    } else {
      Action.KeepActiveOnError(baseline, listOf(reason))
    }
  }

  /**
   * Called by the service when the bridge transitions to `IDLE`.
   * If a valid restart-requiring config was queued during the call (and no apply is currently
   * in flight), pops and returns the next action to execute.
   */
  fun onCallBecameIdle(): Action = synchronized(lock) {
    consumePendingLocked(callActive = false)
  }

  /**
   * Pops and evaluates any queued pending config if no apply is currently in flight.
   */
  fun consumePending(callActive: Boolean): Action = synchronized(lock) {
    consumePendingLocked(callActive)
  }

  /**
   * Marks an [Action.ApplyInitial] or [Action.ApplyRestart] as successfully started locally,
   * and immediately evaluates any newer config queued while the apply was in flight.
   */
  fun onApplySucceeded(
    applied: GatewayIniConfig,
    fingerprint: String,
    callActive: Boolean = false
  ): Action = synchronized(lock) {
    inFlightConfig = null
    inFlightFingerprint = null
    activeConfig = applied
    activeFingerprint = fingerprint
    state = State.ACTIVE
    lastError = null
    consumePendingLocked(callActive)
  }

  /**
   * Clears in-flight apply tracking if an apply was cancelled before completion
   * (e.g., when the service stops).
   */
  fun onApplyCancelled() = synchronized(lock) {
    inFlightConfig = null
    inFlightFingerprint = null
  }

  /**
   * Handles a local apply failure (e.g. local port bind error or native startup exception).
   * Never call this for SIP server unreachability / remote registration failures!
   */
  fun onLocalApplyFailed(failed: GatewayIniConfig, error: String): Action = synchronized(lock) {
    inFlightConfig = null
    inFlightFingerprint = null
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

  private fun consumePendingLocked(callActive: Boolean): Action {
    if (inFlightConfig != null) return Action.NoChange
    val queued = pendingConfig ?: return Action.NoChange
    val fp = pendingFingerprint ?: ""
    val warnings = pendingWarnings
    pendingConfig = null
    pendingFingerprint = null
    pendingWarnings = emptyList()

    val current = activeConfig
    if (current == null) {
      inFlightConfig = queued
      inFlightFingerprint = fp
      return Action.ApplyInitial(queued, fp, warnings)
    }
    return evaluateTransitionFromActiveLocked(
      current = current,
      next = queued,
      fingerprint = fp,
      warnings = warnings,
      callActive = callActive
    )
  }

  private fun evaluateTransitionFromActiveLocked(
    current: GatewayIniConfig,
    next: GatewayIniConfig,
    fingerprint: String,
    warnings: List<String>,
    callActive: Boolean
  ): Action {
    if (next == current) {
      // Content formatting/comments changed, semantic config identical.
      activeFingerprint = fingerprint
      pendingConfig = null
      pendingFingerprint = null
      pendingWarnings = emptyList()
      lastError = null
      return Action.NoChange
    }

    val changedKeys = next.diffKeys(current)
    if (!next.requiresRuntimeRestartComparedTo(current)) {
      // Non-disruptive live update (logging, volume trim, Wi-Fi rescue flag).
      activeConfig = next
      activeFingerprint = fingerprint
      pendingConfig = null
      pendingFingerprint = null
      pendingWarnings = emptyList()
      lastError = null
      return Action.ApplyLiveOnly(next, fingerprint, changedKeys, warnings)
    }

    if (callActive) {
      // Mixed edit during active call: apply any non-disruptive live fields immediately
      // while deferring the restart-requiring full config until IDLE.
      val mergedLive = current.withLiveSettingsFrom(next)
      val liveChangedKeys = mergedLive.diffKeys(current)
      val liveApplied = if (liveChangedKeys.isNotEmpty()) mergedLive else null
      if (liveApplied != null) {
        activeConfig = liveApplied
        activeFingerprint = null
      }
      pendingConfig = next
      pendingFingerprint = fingerprint
      pendingWarnings = warnings
      lastError = null
      return Action.DeferUntilIdle(
        pending = next,
        fingerprint = fingerprint,
        changedKeys = changedKeys,
        warnings = warnings,
        liveApplied = liveApplied,
        liveChangedKeys = liveChangedKeys
      )
    }

    pendingConfig = null
    pendingFingerprint = null
    pendingWarnings = emptyList()
    lastError = null
    inFlightConfig = next
    inFlightFingerprint = fingerprint
    return Action.ApplyRestart(
      previous = current,
      next = next,
      fingerprint = fingerprint,
      changedKeys = changedKeys,
      warnings = warnings
    )
  }
}
