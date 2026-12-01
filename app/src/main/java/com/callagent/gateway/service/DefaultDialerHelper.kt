package com.callagent.gateway.service

/**
 * Self-heals the Android default-dialer role via root when the gateway does not hold it.
 *
 * On headless gateways — and especially on devices where the Magisk module hides or disables
 * PermissionController to keep RECORD_AUDIO appops permanently allowed — the interactive
 * RoleManager UI prompt cannot run. Without the default-dialer role, Telecom never binds
 * [com.callagent.gateway.gsm.GsmCallService], so inbound/outbound GSM call state callbacks
 * (including STATE_ACTIVE) never reach the orchestrator.
 */
internal object DefaultDialerHelper {

  private val SAFE_PACKAGE_REGEX = Regex("""^[a-zA-Z0-9._]+$""")

  sealed class Outcome {
    object AlreadyHeld : Outcome()
    data class SelfHealed(val command: String) : Outcome()
    data class Failed(val currentHolder: String?) : Outcome()
  }

  fun commandsFor(packageName: String, sdkInt: Int): List<String> {
    if (!SAFE_PACKAGE_REGEX.matches(packageName)) return emptyList()
    val cmds = mutableListOf<String>()
    cmds += "cmd telecom set-default-dialer $packageName 2>&1"
    if (sdkInt >= 29) {
      cmds += "cmd role add-role-holder --user 0 android.app.role.DIALER $packageName 2>&1"
    }
    cmds += "telecom set-default-dialer $packageName 2>&1; settings put secure dialer_default_application $packageName 2>&1"
    if (sdkInt >= 29) {
      // Android 12-15 (especially LineageOS where PermissionController lives in an APEX):
      // magisk/service.sh falls back to `pm disable com.*permissioncontroller`, which stops
      // RoleControllerService from answering `cmd role` / `cmd telecom`. If steps 1-3 all
      // failed, briefly re-enable a disabled PermissionController to grant ROLE_DIALER,
      // then immediately disable/kill it again and re-assert RECORD_AUDIO appops.
      cmds += buildString {
        append("for pc in com.google.android.permissioncontroller com.android.permissioncontroller; do ")
        append("if pm list packages -d \"${'$'}pc\" 2>/dev/null | grep -q \"${'$'}pc\"; then ")
        append("pm enable \"${'$'}pc\" 2>&1; sleep 1; ")
        append("cmd role add-role-holder --user 0 android.app.role.DIALER $packageName 2>&1; ")
        append("cmd telecom set-default-dialer $packageName 2>&1; ")
        append("pm disable \"${'$'}pc\" 2>&1; killall \"${'$'}pc\" 2>/dev/null || true; ")
        append("appops set --uid $packageName RECORD_AUDIO allow 2>&1; ")
        append("appops set $packageName RECORD_AUDIO allow 2>&1; ")
        append("fi; done")
      }
    }
    return cmds
  }

  fun ensureDefaultDialer(
    packageName: String,
    sdkInt: Int,
    currentHolder: () -> String?,
    execRoot: (String) -> String,
    log: (String) -> Unit
  ): Outcome {
    val initialHolder = currentHolder()
    if (initialHolder == packageName) {
      return Outcome.AlreadyHeld
    }

    val commands = commandsFor(packageName, sdkInt)
    if (commands.isEmpty()) {
      return Outcome.Failed(initialHolder)
    }

    log("Default dialer is ${initialHolder ?: "none"} — setting $packageName via root")
    for (cmd in commands) {
      val output = try {
        execRoot(cmd).trim()
      } catch (e: Exception) {
        log("Default dialer root step failed ($cmd): ${e.message}")
        ""
      }
      if (currentHolder() == packageName) {
        return Outcome.SelfHealed(cmd)
      }
      if (output.isNotEmpty()) {
        log("Default dialer root step output ($cmd): $output")
      }
    }
    return Outcome.Failed(currentHolder())
  }
}
