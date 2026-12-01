package com.callagent.gateway.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultDialerHelperTest {

  private val pkg = "com.callagent.gateway"

  @Test
  fun skipsRootWhenAlreadyDefaultDialer() {
    val executed = mutableListOf<String>()
    val outcome = DefaultDialerHelper.ensureDefaultDialer(
      packageName = pkg,
      sdkInt = 35,
      currentHolder = { pkg },
      execRoot = { cmd ->
        executed += cmd
        ""
      },
      log = {}
    )
    assertTrue(outcome is DefaultDialerHelper.Outcome.AlreadyHeld)
    assertTrue(executed.isEmpty())
  }

  @Test
  fun selfHealsOnFirstTelecomCommandAndStopsEarly() {
    var holder: String? = "com.android.dialer"
    val executed = mutableListOf<String>()
    val outcome = DefaultDialerHelper.ensureDefaultDialer(
      packageName = pkg,
      sdkInt = 35,
      currentHolder = { holder },
      execRoot = { cmd ->
        executed += cmd
        if (cmd.startsWith("cmd telecom set-default-dialer ")) {
          holder = pkg
        }
        "Default dialer set to $pkg"
      },
      log = {}
    )
    assertTrue(outcome is DefaultDialerHelper.Outcome.SelfHealed)
    assertEquals(1, executed.size)
    assertTrue(executed.single().contains("cmd telecom set-default-dialer $pkg"))
  }

  @Test
  fun fallsBackToRoleManagerOnAndroid10Plus() {
    var holder: String? = "com.android.dialer"
    val executed = mutableListOf<String>()
    val outcome = DefaultDialerHelper.ensureDefaultDialer(
      packageName = pkg,
      sdkInt = 35,
      currentHolder = { holder },
      execRoot = { cmd ->
        executed += cmd
        if (cmd.startsWith("cmd role add-role-holder ")) {
          holder = pkg
        }
        ""
      },
      log = {}
    )
    assertTrue(outcome is DefaultDialerHelper.Outcome.SelfHealed)
    assertEquals(2, executed.size)
    assertTrue(executed[1].contains("cmd role add-role-holder --user 0 android.app.role.DIALER $pkg"))
  }

  @Test
  fun skipsRoleCommandBelowApi29AndUsesLegacyFallback() {
    var holder: String? = "com.android.dialer"
    val executed = mutableListOf<String>()
    val outcome = DefaultDialerHelper.ensureDefaultDialer(
      packageName = pkg,
      sdkInt = 28,
      currentHolder = { holder },
      execRoot = { cmd ->
        executed += cmd
        if (cmd.startsWith("telecom set-default-dialer ")) {
          holder = pkg
        }
        ""
      },
      log = {}
    )
    assertTrue(outcome is DefaultDialerHelper.Outcome.SelfHealed)
    assertEquals(2, executed.size)
    assertTrue(executed.none { it.contains("cmd role ") })
  }

  @Test
  fun temporarilyReEnablesDisabledPermissionControllerAndRestoresAppOpsOnApi29Plus() {
    var holder: String? = "com.android.dialer"
    val executed = mutableListOf<String>()
    val outcome = DefaultDialerHelper.ensureDefaultDialer(
      packageName = pkg,
      sdkInt = 35,
      currentHolder = { holder },
      execRoot = { cmd ->
        executed += cmd
        if (cmd.contains("pm list packages -d")) {
          holder = pkg
        }
        ""
      },
      log = {}
    )
    assertTrue(outcome is DefaultDialerHelper.Outcome.SelfHealed)
    assertEquals(4, executed.size)
    val fallbackCmd = executed[3]
    assertTrue(fallbackCmd.contains("pm enable"))
    assertTrue(fallbackCmd.contains("cmd role add-role-holder --user 0 android.app.role.DIALER $pkg"))
    assertTrue(fallbackCmd.contains("pm disable"))
    assertTrue(fallbackCmd.contains("appops set --uid $pkg RECORD_AUDIO allow"))
  }

  @Test
  fun returnsFailedGracefullyWhenRootThrows() {
    val outcome = DefaultDialerHelper.ensureDefaultDialer(
      packageName = pkg,
      sdkInt = 35,
      currentHolder = { "com.android.dialer" },
      execRoot = { throw IllegalStateException("su denied") },
      log = {}
    )
    assertTrue(outcome is DefaultDialerHelper.Outcome.Failed)
    assertEquals("com.android.dialer", (outcome as DefaultDialerHelper.Outcome.Failed).currentHolder)
  }
}
