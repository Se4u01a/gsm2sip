package com.callagent.gateway.service

import android.content.Context
import android.content.Intent
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for BUG-07: BootReceiver uses goAsync(), performs config/INI I/O off the main
 * thread, honours [sip].autoconnect=false, falls back to direct service start on root failure,
 * and always finishes PendingResult.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class BootReceiverTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    BootReceiver.resetForTesting()
    val cfgDir = GatewayConfigManager(context).configFile.parentFile
    cfgDir?.deleteRecursively()
  }

  @After
  fun tearDown() {
    BootReceiver.resetForTesting()
    val cfgDir = GatewayConfigManager(context).configFile.parentFile
    cfgDir?.deleteRecursively()
  }

  private fun writeIni(autoconnect: Boolean) {
    val cfgFile = GatewayConfigManager(context).configFile
    cfgFile.parentFile?.mkdirs()
    cfgFile.writeText(
      """
      [sip]
      server = 172.16.10.113
      port = 5160
      user = 1001
      pass = secret
      autoconnect = $autoconnect
      """.trimIndent() + "\n",
      Charsets.UTF_8
    )
  }

  @Test
  fun bootCompletedRunsOffMainThreadLaunchesActivityViaRootAndFinishesWork() {
    writeIni(autoconnect = true)
    val mainThreadId = Thread.currentThread().id
    val workerThreadId = AtomicReference<Long>()
    val rootExecCalls = CopyOnWriteArrayList<String>()
    val fallbackCalls = AtomicInteger(0)
    val done = CountDownLatch(1)

    BootReceiver.rootExecForOutput = { _, _ -> "RECORD_AUDIO: allow" }
    BootReceiver.rootExec = { cmd, _ ->
      rootExecCalls.add(cmd)
      0
    }
    BootReceiver.fallbackServiceStarter = { fallbackCalls.incrementAndGet() }
    BootReceiver.workerLauncher = { task ->
      Thread({
        workerThreadId.set(Thread.currentThread().id)
        try {
          task.run()
        } finally {
          done.countDown()
        }
      }, "test-boot-worker").start()
    }

    val receiver = BootReceiver()
    receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

    assertTrue("Background boot worker did not complete", done.await(3, TimeUnit.SECONDS))
    assertTrue("Boot work must execute off the main thread", workerThreadId.get() != mainThreadId)
    assertEquals(1, rootExecCalls.size)
    assertTrue(rootExecCalls.single().contains("am start -n"))
    assertTrue(rootExecCalls.single().contains(GatewayService.EXTRA_BOOT_LAUNCH))
    assertEquals(0, fallbackCalls.get())
  }

  @Test
  fun autoconnectFalseSkipsLaunchingActivityAndService() {
    writeIni(autoconnect = false)
    val rootExecCalls = CopyOnWriteArrayList<String>()
    val fallbackCalls = AtomicInteger(0)
    val done = CountDownLatch(1)

    BootReceiver.rootExecForOutput = { _, _ -> "RECORD_AUDIO: allow" }
    BootReceiver.rootExec = { cmd, _ ->
      rootExecCalls.add(cmd)
      0
    }
    BootReceiver.fallbackServiceStarter = { fallbackCalls.incrementAndGet() }
    BootReceiver.workerLauncher = { task ->
      Thread({
        try {
          task.run()
        } finally {
          done.countDown()
        }
      }, "test-boot-worker").start()
    }

    BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

    assertTrue(done.await(3, TimeUnit.SECONDS))
    assertTrue("autoconnect=false must not launch Activity: $rootExecCalls", rootExecCalls.isEmpty())
    assertEquals("autoconnect=false must not start GatewayService", 0, fallbackCalls.get())
  }

  @Test
  fun rootLaunchFailureFallsBackToDirectGatewayServiceStart() {
    writeIni(autoconnect = true)
    val fallbackCalled = AtomicBoolean(false)
    val done = CountDownLatch(1)

    BootReceiver.rootExecForOutput = { _, _ -> "" }
    BootReceiver.rootExec = { _, _ -> -1 }
    BootReceiver.fallbackServiceStarter = { fallbackCalled.set(true) }
    BootReceiver.workerLauncher = { task ->
      Thread({
        try {
          task.run()
        } finally {
          done.countDown()
        }
      }, "test-boot-worker").start()
    }

    BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

    assertTrue(done.await(3, TimeUnit.SECONDS))
    assertTrue("Must fall back to direct GatewayService start when am start fails", fallbackCalled.get())
  }

  @Test
  fun unrelatedBroadcastActionIsIgnoredWithoutSpawningWorker() {
    val workerSpawned = AtomicBoolean(false)
    BootReceiver.workerLauncher = { workerSpawned.set(true) }

    BootReceiver().onReceive(context, Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED))

    assertFalse(workerSpawned.get())
  }
}
