package com.callagent.gateway.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

  @Test
  fun stepFourBypassesRoleQualificationAndDiscoversDisabledPermissionControllerDynamically() {
    val cmds = DefaultDialerHelper.commandsFor(pkg, sdkInt = 35)
    assertEquals(4, cmds.size)
    val step4 = cmds[3]
    assertTrue(step4.contains("pm list packages -d 2>/dev/null | grep -i permissioncontroller"))
    assertTrue(step4.contains("cmd role set-bypassing-role-qualification true"))
    assertTrue(step4.contains("cmd role set-bypassing-role-qualification false"))
    assertTrue(step4.contains("cmd telecom get-default-dialer"))
    assertTrue(step4.contains("pm enable"))
    assertTrue(step4.contains("pm disable"))
    assertTrue(step4.contains("appops set --uid $pkg RECORD_AUDIO allow"))
    assertTrue(step4.contains("appops set $pkg RECORD_AUDIO allow"))
  }

  @Test
  fun serializesConcurrentSelfHealAttemptsSoSecondCallerSeesAlreadyHeld() {
    val holder = AtomicReference<String?>("com.android.dialer")
    val rootCalls = AtomicInteger(0)
    val firstEntered = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val firstOutcome = AtomicReference<DefaultDialerHelper.Outcome>()
    val secondOutcome = AtomicReference<DefaultDialerHelper.Outcome>()

    val t1 = Thread {
      firstOutcome.set(
        DefaultDialerHelper.ensureDefaultDialer(
          packageName = pkg,
          sdkInt = 35,
          currentHolder = { holder.get() },
          execRoot = {
            rootCalls.incrementAndGet()
            firstEntered.countDown()
            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
            holder.set(pkg)
            ""
          },
          log = {}
        )
      )
    }

    val t2 = Thread {
      assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
      secondOutcome.set(
        DefaultDialerHelper.ensureDefaultDialer(
          packageName = pkg,
          sdkInt = 35,
          currentHolder = { holder.get() },
          execRoot = {
            rootCalls.incrementAndGet()
            ""
          },
          log = {}
        )
      )
    }

    t1.start()
    t2.start()
    assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
    // Give t2 a moment to block on ensureLock before releasing t1.
    Thread.sleep(50)
    releaseFirst.countDown()
    t1.join(5_000)
    t2.join(5_000)

    assertTrue(firstOutcome.get() is DefaultDialerHelper.Outcome.SelfHealed)
    assertTrue(secondOutcome.get() is DefaultDialerHelper.Outcome.AlreadyHeld)
    assertEquals(1, rootCalls.get())
  }
}
