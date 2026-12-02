package com.callagent.gateway

import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for RootShell:
 * - R3-01: timeout teardown terminates process without deadlocking BufferedReader.close().
 * - BUG-01: execution timeout starts when the worker starts the command, not on queue enqueue.
 * - BUG-11: non-fatal stderr refusal from a command on a live `su` does not flip rootState to
 *   "denied", whereas `su` itself exiting with a refusal message does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class RootShellTest {

  @Before
  fun setUp() {
    RootShell.resetForTesting()
  }

  @After
  fun tearDown() {
    RootShell.resetForTesting()
  }

  private class HangingFakeProcess(
    private val unblockOnDestroy: Boolean
  ) : Process() {
    val destroyCalls = AtomicInteger(0)
    val aliveFlag = AtomicBoolean(true)
    val readStarted = CountDownLatch(1)
    val releaseGate = CountDownLatch(1)

    private val blockingIn = object : InputStream() {
      override fun read(): Int {
        val buf = ByteArray(1)
        val n = read(buf, 0, 1)
        return if (n <= 0) -1 else buf[0].toInt() and 0xFF
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        readStarted.countDown()
        // Deliberately ignore thread interrupts (just like a native pipe read on Android)
        // until the gate is explicitly opened.
        while (true) {
          try {
            if (releaseGate.await(5, TimeUnit.SECONDS)) {
              return -1
            }
            return -1
          } catch (_: InterruptedException) {
            // Keep blocking until process termination or test cleanup releases the gate.
          }
        }
      }
    }

    private val sinkOut = ByteArrayOutputStream()
    private val emptyErr = ByteArrayInputStream(ByteArray(0))

    override fun getOutputStream(): OutputStream = sinkOut
    override fun getInputStream(): InputStream = blockingIn
    override fun getErrorStream(): InputStream = emptyErr
    override fun isAlive(): Boolean = aliveFlag.get()
    override fun waitFor(): Int = 0
    override fun exitValue(): Int = if (aliveFlag.get()) throw IllegalThreadStateException() else 137

    override fun destroy() {
      destroyCalls.incrementAndGet()
      aliveFlag.set(false)
      if (unblockOnDestroy) {
        releaseGate.countDown()
      }
    }

    override fun destroyForcibly(): Process {
      destroy()
      return this
    }
  }

  private class WorkingFakeProcess(
    private val stderrProvider: (String) -> String = { "" },
    private val responseProvider: (String) -> String
  ) : Process() {
    val destroyCalls = AtomicInteger(0)
    val aliveFlag = AtomicBoolean(true)
    private val stdoutPipeOut = PipedOutputStream()
    private val stdoutPipeIn = PipedInputStream(stdoutPipeOut, 8192)
    private val stderrPipeOut = PipedOutputStream()
    private val stderrPipeIn = PipedInputStream(stderrPipeOut, 8192)
    private val lineBuf = StringBuilder()
    private var lastCommand = ""

    private val stdinSink = object : OutputStream() {
      override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
      }

      override fun write(b: ByteArray, off: Int, len: Int) {
        if (!aliveFlag.get()) throw IOException("process closed")
        val chunk = String(b, off, len, Charsets.UTF_8)
        for (ch in chunk) {
          if (ch == '\n') {
            val line = lineBuf.toString()
            lineBuf.setLength(0)
            if (line.startsWith("echo \"___ROOT_SHELL_DONE___")) {
              val errText = stderrProvider(lastCommand)
              if (errText.isNotEmpty()) {
                stderrPipeOut.write("$errText\n".toByteArray(Charsets.UTF_8))
                stderrPipeOut.flush()
              }
              val reply = responseProvider(lastCommand)
              val payload = if (reply.isEmpty()) {
                "___ROOT_SHELL_DONE___0\n"
              } else {
                "$reply\n___ROOT_SHELL_DONE___0\n"
              }
              stdoutPipeOut.write(payload.toByteArray(Charsets.UTF_8))
              stdoutPipeOut.flush()
            } else {
              lastCommand = line
            }
          } else {
            lineBuf.append(ch)
          }
        }
      }
    }

    override fun getOutputStream(): OutputStream = stdinSink
    override fun getInputStream(): InputStream = stdoutPipeIn
    override fun getErrorStream(): InputStream = stderrPipeIn
    override fun isAlive(): Boolean = aliveFlag.get()
    override fun waitFor(): Int = 0
    override fun exitValue(): Int = if (aliveFlag.get()) throw IllegalThreadStateException() else 0

    override fun destroy() {
      destroyCalls.incrementAndGet()
      aliveFlag.set(false)
      try {
        stdoutPipeOut.close()
      } catch (_: Exception) {
      }
      try {
        stdoutPipeIn.close()
      } catch (_: Exception) {
      }
      try {
        stderrPipeOut.close()
      } catch (_: Exception) {
      }
      try {
        stderrPipeIn.close()
      } catch (_: Exception) {
      }
    }

    override fun destroyForcibly(): Process {
      destroy()
      return this
    }
  }

  private class RefusingFakeProcess(stderrMessage: String) : Process() {
    private val aliveFlag = AtomicBoolean(false)
    private val sinkOut = ByteArrayOutputStream()
    private val eofStdout = ByteArrayInputStream(ByteArray(0))
    private val errStream = ByteArrayInputStream("$stderrMessage\n".toByteArray(Charsets.UTF_8))

    override fun getOutputStream(): OutputStream = sinkOut
    override fun getInputStream(): InputStream = eofStdout
    override fun getErrorStream(): InputStream = errStream
    override fun isAlive(): Boolean = aliveFlag.get()
    override fun waitFor(): Int = 1
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
    override fun exitValue(): Int = 1
    override fun destroy() {
      aliveFlag.set(false)
    }
  }

  @Test
  fun timeoutDestroysProcessBeforeUnblockingAndSubsequentCommandRecovers() {
    val hanging = HangingFakeProcess(unblockOnDestroy = true)
    val working = WorkingFakeProcess { cmd -> "ok:$cmd" }
    val spawnCount = AtomicInteger(0)
    RootShell.processFactory = {
      if (spawnCount.getAndIncrement() == 0) hanging else working
    }

    val startMs = System.currentTimeMillis()
    val rc = RootShell.exec("stuck-command", timeoutMs = 150L)
    val elapsedMs = System.currentTimeMillis() - startMs

    assertEquals(-1, rc)
    assertTrue("Timeout cleanup hung too long (${elapsedMs}ms)", elapsedMs < 2_000L)
    assertTrue("Process.destroy() must be invoked on timeout", hanging.destroyCalls.get() >= 1)

    val out = RootShell.execForOutput("hello", timeoutMs = 2_000L)
    assertEquals("ok:hello", out)
    assertEquals(2, spawnCount.get())
  }

  @Test
  fun timeoutReturnsPromptlyEvenIfReaderStaysBlockedAfterDestroyAndLateExitDoesNotKillNewShell() {
    val stubborn = HangingFakeProcess(unblockOnDestroy = false)
    val working = WorkingFakeProcess { cmd -> "live:$cmd" }
    val spawnCount = AtomicInteger(0)
    RootShell.processFactory = {
      if (spawnCount.getAndIncrement() == 0) stubborn else working
    }

    try {
      val startMs = System.currentTimeMillis()
      val rc = RootShell.exec("grandchild-stuck", timeoutMs = 150L)
      val elapsedMs = System.currentTimeMillis() - startMs

      assertEquals(-1, rc)
      assertTrue("Timeout cleanup deadlocked (${elapsedMs}ms)", elapsedMs < 2_000L)
      assertTrue("Process.destroy() must be called before returning", stubborn.destroyCalls.get() >= 1)

      // Immediately start replacement shell while old reader is still blocked.
      assertEquals("live:first", RootShell.execForOutput("first", timeoutMs = 2_000L))
      assertEquals(2, spawnCount.get())

      // Now unblock old reader so old worker exits with failure: it must NOT destroy the new shell!
      stubborn.releaseGate.countDown()
      Thread.sleep(100L)

      assertEquals("Old worker must not tear down replacement shell", 0, working.destroyCalls.get())
      assertEquals("live:second", RootShell.execForOutput("second", timeoutMs = 2_000L))
      assertEquals("Should still reuse second shell", 2, spawnCount.get())
    } finally {
      stubborn.releaseGate.countDown()
    }
  }

  @Test
  fun queuedCommandWaitsForSlowPredecessorWithoutKillingShell() {
    val slowStarted = CountDownLatch(1)
    val releaseSlow = CountDownLatch(1)
    val working = WorkingFakeProcess { cmd ->
      if (cmd == "slow-cmd") {
        slowStarted.countDown()
        releaseSlow.await(5, TimeUnit.SECONDS)
        "slow-done"
      } else {
        "fast:$cmd"
      }
    }
    val spawnCount = AtomicInteger(0)
    RootShell.processFactory = {
      spawnCount.incrementAndGet()
      working
    }

    val slowResult = AtomicReference<String>()
    val slowThread = Thread {
      slowResult.set(RootShell.execForOutput("slow-cmd", timeoutMs = 4_000L))
    }
    slowThread.start()
    assertTrue("Slow command should have started executing", slowStarted.await(2, TimeUnit.SECONDS))
    val genBefore = RootShell.currentGenerationForTesting()

    // Enqueue a second command with a SHORT execution timeout (150 ms) while slow-cmd holds the shell
    // for 350 ms. Under the old bug, fast-cmd timed out in the queue and killed `su` mid slow-cmd.
    val fastResult = AtomicReference<String>()
    val fastThread = Thread {
      fastResult.set(RootShell.execForOutput("fast-cmd", timeoutMs = 150L))
    }
    fastThread.start()

    Thread.sleep(350L)
    releaseSlow.countDown()

    slowThread.join(3_000L)
    fastThread.join(3_000L)

    assertEquals("slow-done", slowResult.get())
    assertEquals("fast:fast-cmd", fastResult.get())
    assertEquals(
      "Shell must not be reset while predecessor is healthy",
      genBefore,
      RootShell.currentGenerationForTesting()
    )
    assertEquals("No shell respawn should occur", 1, spawnCount.get())
    assertEquals(0, working.destroyCalls.get())
  }

  @Test
  fun queueWaitTimeoutCancelsQueuedCommandWithoutResettingHealthyShell() {
    val slowStarted = CountDownLatch(1)
    val releaseSlow = CountDownLatch(1)
    val working = WorkingFakeProcess { cmd ->
      if (cmd == "slow-cmd") {
        slowStarted.countDown()
        releaseSlow.await(5, TimeUnit.SECONDS)
        "slow-ok"
      } else {
        "after:$cmd"
      }
    }
    RootShell.processFactory = { working }
    RootShell.queueWaitTimeoutMs = 120L

    val slowResult = AtomicReference<String>()
    val slowThread = Thread {
      slowResult.set(RootShell.execForOutput("slow-cmd", timeoutMs = 4_000L))
    }
    slowThread.start()
    assertTrue(slowStarted.await(2, TimeUnit.SECONDS))
    val genBefore = RootShell.currentGenerationForTesting()

    // Queued command hits queueWaitTimeoutMs (120 ms): it must return -1 without killing `su`.
    val queuedRc = RootShell.exec("queued-too-long", timeoutMs = 5_000L)
    assertEquals(-1, queuedRc)
    assertEquals("Queue timeout must keep healthy shell alive", genBefore, RootShell.currentGenerationForTesting())
    assertEquals(0, working.destroyCalls.get())

    releaseSlow.countDown()
    slowThread.join(3_000L)
    assertEquals("slow-ok", slowResult.get())
    assertEquals("after:next", RootShell.execForOutput("next", timeoutMs = 2_000L))
  }

  @Test
  fun commandStderrRefusalOnLiveShellDoesNotMarkRootDenied() {
    val statuses = CopyOnWriteArrayList<String>()
    RootShell.statusCallback = { statuses.add(it) }
    val working = WorkingFakeProcess(
      stderrProvider = { cmd ->
        if (cmd.startsWith("appops")) "Operation not allowed" else ""
      },
      responseProvider = { cmd -> "ran:$cmd" }
    )
    RootShell.processFactory = { working }

    assertEquals("ran:appops set test", RootShell.execForOutput("appops set test", timeoutMs = 2_000L))
    Thread.sleep(50L)

    assertEquals("ok", RootShell.rootState())
    assertTrue("Live su must not report ROOT DENIED on command stderr: $statuses", statuses.isEmpty())
    assertEquals("ran:id", RootShell.execForOutput("id", timeoutMs = 2_000L))
    assertEquals("ok", RootShell.rootState())
  }

  @Test
  fun exitingSuWithRefusalStderrMarksRootDeniedAndNotifiesCallback() {
    val deniedLatch = CountDownLatch(1)
    val statuses = CopyOnWriteArrayList<String>()
    RootShell.statusCallback = {
      statuses.add(it)
      if (it.contains("ROOT DENIED")) deniedLatch.countDown()
    }
    RootShell.processFactory = { RefusingFakeProcess("su: Permission denied") }

    val rc = RootShell.exec("id", timeoutMs = 2_000L)
    assertEquals(-1, rc)
    assertTrue("Expected ROOT DENIED status callback", deniedLatch.await(2, TimeUnit.SECONDS))
    assertEquals("denied", RootShell.rootState())
    assertTrue(statuses.any { it.contains("Permission denied") })
  }
}
