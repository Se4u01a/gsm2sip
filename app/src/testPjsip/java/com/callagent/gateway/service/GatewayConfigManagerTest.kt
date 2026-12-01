package com.callagent.gateway.service

import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import com.callagent.gateway.config.ConfigReloadController
import com.callagent.gateway.config.SharedPrefsMigrator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class GatewayConfigManagerTest {

  private lateinit var context: Context
  private lateinit var manager: GatewayConfigManager

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    GatewayLog.close()
    GatewayLog.init(context)
    manager = GatewayConfigManager(context)
    manager.configDir.deleteRecursively()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().clear().commit()
    context.getSharedPreferences("sms_queue", Context.MODE_PRIVATE).edit().clear().commit()
  }

  @After
  fun tearDown() {
    manager.stopWatching()
    manager.configDir.deleteRecursively()
    GatewayLog.close()
  }

  @Test
  fun oneTimeMigrationPreservesSmsDataDropsLegacyCodecAndDoesNotRepeat() {
    // Seed legacy settings + separate SMS queue store (which MUST stay untouched).
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putString("server", "172.16.10.113")
      .putInt("port", 5160)
      .putString("user", "gsm2sip")
      .putString("pass", "MigratedSecret#1")
      .putString("own_number_slot_0", "+79048526868")
      .putString("codec", "g722")
      .putBoolean("call_monitor", true)
      .putInt("agent_vol_step", -1)
      .commit()
    context.getSharedPreferences("sms_queue", Context.MODE_PRIVATE).edit()
      .putString("pending", "[{\"id\":\"sms-1\"}]")
      .commit()

    val first = manager.ensureMigratedOnce()
    assertTrue(first is SharedPrefsMigrator.Outcome.Migrated)
    assertTrue(manager.configFile.isFile)
    assertTrue(manager.migrationMarkerFile.isFile)

    val iniOnDisk = manager.configFile.readText(Charsets.UTF_8)
    assertFalse(iniOnDisk.contains("codec"))
    assertFalse(iniOnDisk.contains("call_monitor"))

    // SMS store data must remain 100% intact.
    assertEquals(
      "[{\"id\":\"sms-1\"}]",
      context.getSharedPreferences("sms_queue", Context.MODE_PRIVATE).getString("pending", "")
    )

    // Evaluate migrated INI -> ApplyInitial.
    val action = manager.evaluateDiskConfig(callActive = false)
    assertTrue("Expected ApplyInitial, got $action", action is ConfigReloadController.Action.ApplyInitial)
    val initial = action as ConfigReloadController.Action.ApplyInitial
    assertEquals("172.16.10.113", initial.config.sip.server)
    assertEquals(5160, initial.config.sip.port)
    assertEquals("+79048526868", initial.config.gsm.ownNumberBySlot[0])
    assertEquals(-1, initial.config.audio.agentVolStep)

    // Even if gateway.ini is later removed, migration marker prevents silent re-import.
    manager.configFile.delete()
    val second = manager.ensureMigratedOnce()
    assertEquals(SharedPrefsMigrator.Outcome.NothingToMigrate, second)
  }

  @Test
  fun atomicWriteAndReloadDetectsChangesAndDefersDuringActiveCall() {
    manager.writeIniAtomically(
      """
      [sip]
      server = 172.16.10.113
      port = 5160
      user = gsm2sip
      pass = secret1
      """.trimIndent()
    )

    val a1 = manager.evaluateDiskConfig(callActive = false) as ConfigReloadController.Action.ApplyInitial
    manager.controller.onApplySucceeded(a1.config, a1.fingerprint)

    // Re-evaluating unchanged file produces NoChange.
    assertEquals(ConfigReloadController.Action.NoChange, manager.evaluateDiskConfig(callActive = false))

    // Atomic replacement while call is active -> DeferUntilIdle.
    manager.writeIniAtomically(
      """
      [sip]
      server = 172.16.10.114
      port = 5160
      user = gsm2sip
      pass = secret2
      """.trimIndent()
    )
    val a2 = manager.evaluateDiskConfig(callActive = true)
    assertTrue(a2 is ConfigReloadController.Action.DeferUntilIdle)

    // Call finishes -> ApplyRestart with new server.
    val a3 = manager.controller.onCallBecameIdle()
    assertTrue(a3 is ConfigReloadController.Action.ApplyRestart)
    assertEquals("172.16.10.114", (a3 as ConfigReloadController.Action.ApplyRestart).next.sip.server)
  }

  @Test
  fun evaluateDiskConfigDoesNotChmodConfigDirAndObserverIgnoresDirectoryAttribEvents() {
    // R3-06 regression: read-only evaluateDiskConfig() must not mutate configDir permissions
    // (which triggers IN_ATTRIB on Linux), and directory-level ATTRIB (path == null) must not
    // schedule reloads, while atomic replacement of gateway.ini coalesces to a single reload.
    val customManager = GatewayConfigManager(
      context = context,
      debounceMs = 50L,
      handler = Handler(Looper.getMainLooper())
    )
    customManager.writeIniAtomically(
      """
      [sip]
      server = 172.16.10.113
      port = 5160
      user = gsm2sip
      pass = secret1
      """.trimIndent()
    )

    // On POSIX filesystems (Linux/Docker), verify evaluateDiskConfig() does NOT alter dir mode.
    val dirPath = customManager.configDir.toPath()
    val posixSupported = try {
      Files.setPosixFilePermissions(
        dirPath,
        setOf(
          PosixFilePermission.OWNER_READ,
          PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.OWNER_EXECUTE,
          PosixFilePermission.GROUP_READ,
          PosixFilePermission.GROUP_EXECUTE
        )
      )
      true
    } catch (_: UnsupportedOperationException) {
      false
    }

    val a1 = customManager.evaluateDiskConfig(callActive = false)
    assertTrue(a1 is ConfigReloadController.Action.ApplyInitial)
    if (posixSupported) {
      val permsAfterRead = Files.getPosixFilePermissions(dirPath)
      assertTrue(
        "evaluateDiskConfig() must be strictly read-only and not chmod configDir",
        permsAfterRead.contains(PosixFilePermission.GROUP_READ)
      )
    }

    // Event filter checks: ignore directory ATTRIB & temp files, accept gateway.ini events.
    assertFalse(GatewayConfigManager.shouldHandleObserverEvent(FileObserver.ATTRIB, null))
    assertFalse(GatewayConfigManager.shouldHandleObserverEvent(FileObserver.CLOSE_WRITE, "gateway.ini.tmp"))
    assertTrue(
      GatewayConfigManager.shouldHandleObserverEvent(
        FileObserver.MOVED_TO,
        GatewayConfigManager.CONFIG_FILE_NAME
      )
    )
    assertTrue(
      GatewayConfigManager.shouldHandleObserverEvent(
        FileObserver.CLOSE_WRITE,
        GatewayConfigManager.CONFIG_FILE_NAME
      )
    )
    assertTrue(
      GatewayConfigManager.shouldHandleObserverEvent(
        FileObserver.ATTRIB,
        GatewayConfigManager.CONFIG_FILE_NAME
      )
    )

    val reloadCount = AtomicInteger(0)
    customManager.startWatching { reloadCount.incrementAndGet() }

    // Directory ATTRIB events must never trigger a reload.
    customManager.handleObserverEvent(FileObserver.ATTRIB, null)
    customManager.handleObserverEvent(FileObserver.CLOSE_WRITE, "gateway.ini.tmp")
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(200L, TimeUnit.MILLISECONDS)
    assertEquals(0, reloadCount.get())

    // Atomic mv sequence (tmp write + MOVED_TO gateway.ini + ATTRIB gateway.ini) coalesces to 1 reload.
    customManager.handleObserverEvent(FileObserver.CREATE, "gateway.ini.tmp")
    customManager.handleObserverEvent(FileObserver.CLOSE_WRITE, "gateway.ini.tmp")
    customManager.handleObserverEvent(FileObserver.MOVED_TO, GatewayConfigManager.CONFIG_FILE_NAME)
    customManager.handleObserverEvent(FileObserver.ATTRIB, GatewayConfigManager.CONFIG_FILE_NAME)
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(200L, TimeUnit.MILLISECONDS)
    assertEquals(1, reloadCount.get())

    customManager.stopWatching()
  }
}
