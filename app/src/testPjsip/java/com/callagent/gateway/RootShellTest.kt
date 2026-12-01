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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for R3-01: RootShell timeout teardown must terminate the process
 * without deadlocking on BufferedReader.close(), and subsequent commands must recover
 * cleanly on a fresh shell without being killed by the old worker's late exit.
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
    private val responseProvider: (String) -> String
  ) : Process() {
    val destroyCalls = AtomicInteger(0)
    val aliveFlag = AtomicBoolean(true)
    private val stdoutPipeOut = PipedOutputStream()
    private val stdoutPipeIn = PipedInputStream(stdoutPipeOut, 8192)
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

    private val emptyErr = ByteArrayInputStream(ByteArray(0))

    override fun getOutputStream(): OutputStream = stdinSink
    override fun getInputStream(): InputStream = stdoutPipeIn
    override fun getErrorStream(): InputStream = emptyErr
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
    }

    override fun destroyForcibly(): Process {
      destroy()
      return this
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
}
