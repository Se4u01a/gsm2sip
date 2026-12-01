package com.callagent.gateway.pjsip.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import com.callagent.gateway.DeviceProfile
import com.callagent.gateway.RootShell
import com.callagent.gateway.RootPcmRoute
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.rtp.AudioRecordSource
import com.callagent.gateway.rtp.CaptureSource
import com.callagent.gateway.rtp.RootPcm
import com.callagent.gateway.rtp.RootPcmCapture
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

/**
 * Extracted GSM audio engine for PJSIP 2.18 (Stage 2).
 *
 * Owns the Android GSM audio path (AudioRecord, AudioTrack, RootPcm, RootPcmCapture,
 * Qualcomm/Exynos/MTK/Tensor HAL parameters, tinymix commands, appops RECORD_AUDIO
 * re-assertion, silent/slow capture fallback, echo/noise gate, soft limiter, dump_audio)
 * and exchanges 20 ms mono PCM16 frames with PJSIP's native `GsmAudioPort` via
 * lock-free [AudioFramePipe] + `DirectByteBuffer`.
 *
 * Threading & safety invariants:
 *  - ZERO calls into PJSUA2 or `pjlib` from any audio thread.
 *  - Downlink playback pacing uses [PlaybackPacer] (unsigned 32-bit `playbackHeadPosition`
 *    with automatic wall-clock fallback, partial write completion, and zero busy-spin).
 *  - [Listener.onAudioStopped] is guaranteed to be invoked **exactly once** per `start()`.
 */
/** Testable lifecycle boundary for per-call GSM audio sessions. */
interface GsmAudioSession {
  var listener: GsmAudioEngine.Listener?
  var agentMuted: Boolean
  var audioDiagEnabled: Boolean
  fun start(): Boolean
  fun stop()
}

class GsmAudioEngine(
  private val context: Context,
  private val pipe: AudioFramePipe,
  private val profile: DeviceProfile = GsmCallManager.profile,
  private val streamStatProvider: (() -> String?)? = null,
  private val initAudioOverride: (() -> Boolean)? = null,
  private val teardownCleanupHook: (() -> Unit)? = null,
  private val openCaptureOverride: (() -> Pair<CaptureSource, Int>?)? = null,
  private val initPlaybackOverride: (() -> Boolean)? = null,
  private val playbackLoopOverride: (() -> Unit)? = null,
  private val reAssertAppOpsOverride: (() -> Unit)? = null,
  private val diagPostStartDelayMs: Long = POST_START_SAFETY_DELAY_MS,
  private val diagFirstDelayMs: Long = FIRST_STATS_DELAY_MS,
  private val diagIntervalMs: Long = STATS_INTERVAL_MS,
  private val routeSettleDelayProvider: (Long) -> Long = { GsmCallManager.remainingRouteSettleDelayMs(it) },
  private val mixerSetupAwaitProvider: (Long) -> GsmCallManager.MixerSetupWaitResult = {
    GsmCallManager.awaitMixerSetupResult(it)
  },
  private val dumpAudio: Boolean = false,
  initialAudioDiag: Boolean = false
) : GsmAudioSession {

  interface Listener {
    fun onAudioStarted() {}
    fun onAudioStopped() {}
    fun onAudioError(error: String) {}
    fun onAudioStats(stats: String) {}
  }

  @Volatile
  override var listener: Listener? = null

  @Volatile
  override var agentMuted: Boolean = false

  @Volatile
  override var audioDiagEnabled: Boolean = initialAudioDiag

  private enum class LifecycleState { NEW, STARTING, RUNNING, STOPPING, STOPPED }
  private enum class StopAction { NOTIFY_NOW, SPAWN_TEARDOWN, ALREADY_HANDLED }

  private val running = AtomicBoolean(false)
  private val stopped = AtomicBoolean(false)
  private val stopNotified = AtomicBoolean(false)
  private val fatalErrorReported = AtomicBoolean(false)
  private val lifecycleLock = Any()
  private var lifecycleState = LifecycleState.NEW
  private val resourceLock = Any()
  private val initFinished = CountDownLatch(1)

  @Volatile
  private var startThread: Thread? = null

  @Volatile
  private var callMixerGeneration: Long = 0L

  private val portRate: Int = if (pipe.sampleRateHz == 8000) 8000 else 16000
  private val wideband: Boolean = portRate == 16000
  private val portSamplesPerFrame: Int = portRate / 50 // 160 @ 8k, 320 @ 16k
  private val portFrameBytes: Int = portSamplesPerFrame * 2 // 320B @ 8k, 640B @ 16k

  @Volatile
  private var capture: CaptureSource? = null

  @Volatile
  private var captureRate: Int = portRate

  @Volatile
  private var audioSourceName: String = "none"

  @Volatile
  private var currentSourceId: Int = -1

  @Volatile
  private var audioTrack: AudioTrack? = null

  @Volatile
  private var playbackChannels: Int = if (profile.playbackStereo) 2 else 1

  @Volatile
  private var playbackPacer: PlaybackPacer? = null

  @Volatile
  private var rootPlay: RootPcm? = null

  @Volatile
  private var rootCap: RootPcm? = null

  private var nextRootPlayNs: Long = 0L

  @Volatile
  private var currentPlaybackActive: Boolean = false

  @Volatile
  private var playbackRms: Int = 0

  @Volatile
  private var rawCaptureRms: Int = 0

  @Volatile
  private var captureRms: Int = 0

  @Volatile
  private var downlinkUnderruns: Long = 0L

  @Volatile
  private var uplinkPushedFrames: Long = 0L

  private val echoGate = GsmAudioDsp.EchoNoiseGate(
    playbackLeaksIntoCapture = profile.playbackLeaksIntoCapture,
    noiseGateThreshold = profile.noiseGateThreshold,
    echoGateThreshold = profile.echoGateThreshold,
    doubleTalkRatio = profile.doubleTalkRatio
  )

  private val silentSourceIds = mutableSetOf<Int>()

  private val dumpOn: Boolean = dumpAudio || File(context.filesDir, "dump_audio").exists()
  private var capDump: FileOutputStream? = null
  private var playDump: FileOutputStream? = null

  @Volatile
  private var earlyCaptureThread: Thread? = null

  @Volatile
  private var workers: List<Thread> = emptyList()

  /**
   * Initialize GSM audio devices in the exact profile-specific order and start
   * capture, playback, and 10-second diagnostic threads.
   *
   * Must be called off the main thread and off PJSIP's `sip-control` thread.
   */
  override fun start(): Boolean {
    synchronized(lifecycleLock) {
      when (lifecycleState) {
        LifecycleState.STOPPED -> {
          Log.i(TAG, "GsmAudioEngine.start() skipped: already stopped")
          initFinished.countDown()
          return false
        }
        LifecycleState.NEW -> {
          lifecycleState = LifecycleState.STARTING
          running.set(true)
          startThread = Thread.currentThread()
        }
        else -> {
          Log.w(TAG, "GsmAudioEngine.start() called in state $lifecycleState")
          return false
        }
      }
    }
    silentSourceIds.clear()
    downlinkUnderruns = 0L
    uplinkPushedFrames = 0L

    Log.i(TAG, "Starting GsmAudioEngine: portRate=${portRate}Hz gen=${pipe.generation} profile=${profile.name}")

    try {
      val initialized = initAudioOverride?.invoke() ?: initAudio()
      if (!initialized || !running.get() || stopped.get()) {
        if (!initialized && !stopped.get()) {
          Log.e(TAG, "GsmAudioEngine initAudio() failed — releasing partial state")
        } else {
          Log.i(TAG, "GsmAudioEngine stopped during initAudio() — tearing down")
        }
        running.set(false)
        cleanupPartialInit()
        // Only notify directly if stop() has NOT claimed async teardown ownership.
        val notifyNow = synchronized(lifecycleLock) {
          if (lifecycleState == LifecycleState.STARTING) {
            lifecycleState = LifecycleState.STOPPED
            true
          } else {
            false
          }
        }
        if (!initialized && !stopped.get() && fatalErrorReported.compareAndSet(false, true)) {
          listener?.onAudioError("Failed to initialize GSM audio (${profile.name})")
        }
        if (notifyNow) {
          notifyAudioStopped()
        }
        return false
      }

      if (dumpOn && capDump == null && playDump == null) {
        openAudioDumps()
      }

      val startedAll = synchronized(resourceLock) {
        val canRun = synchronized(lifecycleLock) {
          if (lifecycleState == LifecycleState.STARTING && running.get() && !stopped.get()) {
            lifecycleState = LifecycleState.RUNNING
            true
          } else {
            false
          }
        }
        if (!canRun) {
          false
        } else {
          val playThread = loopThread("GSM-Play", urgentAudio = true) {
            playbackLoopOverride?.invoke() ?: playbackLoop()
          }
          val captThread = earlyCaptureThread ?: loopThread("GSM-Capt", urgentAudio = true) { captureInitAndLoop() }
          val diagThread = loopThread("GSM-Diag", urgentAudio = false) { diagnosticsLoop() }
          earlyCaptureThread = null
          workers = listOf(playThread, captThread, diagThread)
          true
        }
      }
      if (!startedAll) {
        running.set(false)
        cleanupPartialInit()
        return false
      }
    } finally {
      startThread = null
      initFinished.countDown()
    }

    listener?.onAudioStarted()
    return true
  }

  /**
   * Stop GSM audio cleanly and release all hardware/root resources off the calling thread.
   * Safe to call multiple times or from any thread (including concurrently with [start]).
   * Guarantees a single teardown owner and invokes [Listener.onAudioStopped] strictly ONCE
   * AFTER hardware and HAL cleanup completes.
   */
  override fun stop() {
    stopped.set(true)
    running.set(false)

    // Wake initAudio() immediately if it is sleeping in audioRouteSettleDelayMs.
    try {
      startThread?.interrupt()
    } catch (_: Exception) {
    }

    val action = synchronized(lifecycleLock) {
      when (lifecycleState) {
        LifecycleState.NEW -> {
          lifecycleState = LifecycleState.STOPPED
          StopAction.NOTIFY_NOW
        }
        LifecycleState.STARTING, LifecycleState.RUNNING -> {
          lifecycleState = LifecycleState.STOPPING
          StopAction.SPAWN_TEARDOWN
        }
        LifecycleState.STOPPING, LifecycleState.STOPPED -> StopAction.ALREADY_HANDLED
      }
    }

    if (action == StopAction.ALREADY_HANDLED) {
      return
    }
    if (action == StopAction.NOTIFY_NOW) {
      initFinished.countDown()
      notifyAudioStopped()
      return
    }

    // Never invoke AudioRecord.stop() or AudioManager.setParameters() synchronously on the
    // caller thread (pj-bridge): on Qualcomm SM6150 AudioRecord.stop() can block in audioserver
    // for ~4 s after GSM disconnect, which would delay SIP BYE. Run all native/HAL teardown on
    // the dedicated GSM-Stop thread, closing AudioRecord/AudioTrack BEFORE flipping HAL
    // call_state=1 so the DSP voice session is not torn down underneath active audio handles.
    Thread({
      val stopStartNs = System.nanoTime()
      try {
        // Unblock any already-active AudioRecord/tinycap read before waiting on init/workers.
        val initialCap = synchronized(resourceLock) { capture }
        try {
          initialCap?.close()
        } catch (_: Exception) {
        }
        val capCloseMs = (System.nanoTime() - stopStartNs) / 1_000_000L

        // Wait for initAudio() to finish publishing/releasing resources before tearing down.
        val initWaitStartNs = System.nanoTime()
        try {
          initFinished.await(INIT_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
          Thread.currentThread().interrupt()
        }
        val initWaitMs = (System.nanoTime() - initWaitStartNs) / 1_000_000L

        val relTiming = releaseWorkersAndResources()

        teardownCleanupHook?.invoke()

        val halStartNs = System.nanoTime()
        stopHalAudioImmediately()
        restoreHalCallParams()
        val halMs = (System.nanoTime() - halStartNs) / 1_000_000L
        val totalMs = (System.nanoTime() - stopStartNs) / 1_000_000L
        Log.i(
          TAG,
          "GsmAudioEngine stopped cleanly (gen=${pipe.generation}, total=${totalMs}ms, " +
            "capClose=${capCloseMs}ms, initWait=${initWaitMs}ms, join=${relTiming.joinMs}ms, " +
            "capRel=${relTiming.capReleaseMs}ms, trkRel=${relTiming.trackReleaseMs}ms, hal=${halMs}ms)"
        )
      } finally {
        synchronized(lifecycleLock) {
          lifecycleState = LifecycleState.STOPPED
        }
        notifyAudioStopped()
      }
    }, "GSM-Stop-${pipe.generation}").start()
  }

  // ── Initialization ──────────────────────────────────────────────────

  @SuppressLint("MissingPermission")
  private fun initAudio(): Boolean {
    val initStartNs = System.nanoTime()

    // 1. Mark HAL voice sessions ACTIVE (call_state=2) BEFORE opening any stream.
    setHalCallState(2)
    applyHalCallParams()

    // 2. For profiles that do NOT prime capture before playback, wait the remaining
    //    Telecom route-settle window before opening any audio stream.
    var preCaptureSettleMs = 0L
    if (!profile.primeCaptureBeforePlayback && profile.audioRouteSettleDelayMs > 0L) {
      val remMs = routeSettleDelayProvider(profile.audioRouteSettleDelayMs)
      if (remMs > 0L) {
        Log.i(TAG, "Waiting ${remMs}ms (of ${profile.audioRouteSettleDelayMs}ms) for audio route to settle")
        if (!sleepQuiet(remMs)) return false
        preCaptureSettleMs = remMs
      }
      if (!running.get()) return false
    }

    // 2b. Wait for GsmCallManager's serialized critical mixer setup so ALSA controls
    //     (e.g. SM6150 'Voc Rec Config 2', 'Incall_Music Audio Mixer MultiMedia*') are
    //     applied BEFORE AudioRecord/AudioTrack open and cannot clobber mixerCaptureCmd.
    callMixerGeneration = GsmCallManager.currentMixerGeneration()
    var mixerWaitMs = 0L
    if (profile.mixerSetupCmd.isNotEmpty()) {
      val waitStartNs = System.nanoTime()
      val result = mixerSetupAwaitProvider(MIXER_SETUP_WAIT_TIMEOUT_MS)
      mixerWaitMs = (System.nanoTime() - waitStartNs) / 1_000_000L
      if (!running.get()) return false
      when (result) {
        GsmCallManager.MixerSetupWaitResult.COMPLETED,
        GsmCallManager.MixerSetupWaitResult.NOT_NEEDED -> {
          if (mixerWaitMs >= 10L) {
            Log.i(TAG, "Waited ${mixerWaitMs}ms for GSM mixer setup ($result)")
          }
        }
        GsmCallManager.MixerSetupWaitResult.TIMED_OUT -> {
          Log.w(TAG, "GSM mixer setup timed out after ${mixerWaitMs}ms — continuing serialized on GsmMixer")
          listener?.onAudioError("GSM mixer setup timed out after ${mixerWaitMs}ms")
        }
        GsmCallManager.MixerSetupWaitResult.FAILED -> {
          Log.w(TAG, "GSM mixer setup failed after ${mixerWaitMs}ms — queuing serialized retry")
          listener?.onAudioError("GSM mixer setup failed after ${mixerWaitMs}ms")
          val retryCmd = DeviceProfile.resolveCmd(profile.mixerSetupCmd)
          GsmCallManager.submitCallMixerCommand(callMixerGeneration, "setup-retry", retryCmd)
        }
      }
      // Re-assert HAL call_state=2 after route/mixer settle so the voice session stays active.
      setHalCallState(2)
    }

    // 3. Full root-PCM bypass (Exynos 9820 ABOX).
    profile.rootPcm?.let { route ->
      if (startRootPcm(route)) {
        return true
      }
      Log.w(TAG, "Root PCM failed for ${profile.name} — falling back to Android AudioRecord/AudioTrack")
    }

    // 4. Open AudioRecord (unless profile uses RootCapture first, e.g. Pixel 7 tinycap).
    val overrideCap = openCaptureOverride?.invoke()
    if (overrideCap != null) {
      capture = overrideCap.first
      captureRate = overrideCap.second
      audioSourceName = overrideCap.first.name
      currentSourceId = -1
    } else if (profile.rootCapture == null) {
      val configs = buildCaptureConfigs(wideband)
      for (cfg in configs) {
        if (!running.get()) return false
        val opened = tryOpenAudioRecord(cfg)
        if (opened != null) {
          capture = opened
          captureRate = cfg.rate
          audioSourceName = cfg.name
          currentSourceId = cfg.source
          Log.i(TAG, "Capture: source=${cfg.name} (${cfg.rate}Hz, port=${portRate}Hz)")
          // Prime capture BEFORE creating AudioTrack on profiles that require it (SM6150/Pixel4a).
          if (profile.primeCaptureBeforePlayback) {
            try {
              opened.record.startRecording()
              Log.i(TAG, "Primed capture before playback: ${cfg.name} state=${opened.record.recordingState}")
            } catch (e: Exception) {
              Log.w(TAG, "Capture prime failed for ${cfg.name}: ${e.message}")
            }
          }
          break
        }
      }
    }

    if (capture == null && profile.rootCapture == null) {
      Log.w(TAG, "No AudioRecord source opened during initAudio; capture loop will retry")
    }

    val captureReadyMs = (System.nanoTime() - initStartNs) / 1_000_000L

    // 4b. On profiles that prime capture before playback (SM6150), spawn GSM-Capt
    //     immediately so live GSM downlink audio reaches SIP RTP without waiting for
    //     AudioTrack's Telecom route-settle delay or AudioTrack creation.
    if (profile.primeCaptureBeforePlayback && capture != null) {
      if (dumpOn && capDump == null && playDump == null) {
        openAudioDumps()
      }
      val startedEarly = synchronized(resourceLock) {
        if (!running.get() || stopped.get()) {
          false
        } else {
          val captThread = loopThread("GSM-Capt", urgentAudio = true) { captureInitAndLoop() }
          earlyCaptureThread = captThread
          workers = listOf(captThread)
          true
        }
      }
      if (!startedEarly) return false
    }

    // 5. Wait only the remaining Telecom route-settle window before creating AudioTrack
    //    so SM6150's incall_music_uplink track is never recreated on speaker transition.
    var playbackSettleMs = 0L
    if (profile.primeCaptureBeforePlayback && profile.audioRouteSettleDelayMs > 0L) {
      val remMs = routeSettleDelayProvider(profile.audioRouteSettleDelayMs)
      if (remMs > 0L) {
        Log.i(TAG, "Waiting ${remMs}ms (of ${profile.audioRouteSettleDelayMs}ms) before AudioTrack creation (capture running)")
        if (!sleepQuiet(remMs)) return false
        playbackSettleMs = remMs
      }
      if (!running.get()) return false
    }

    // 6. Create AudioTrack for downlink playback (SIP -> GSM uplink).
    val playbackOk = initPlaybackOverride?.invoke() ?: initPlaybackTrack()
    val totalInitMs = (System.nanoTime() - initStartNs) / 1_000_000L
    Log.i(
      TAG,
      "GsmAudioEngine init timing: ok=$playbackOk mixerWait=${mixerWaitMs}ms " +
        "captureReady=${captureReadyMs}ms settleWait=${preCaptureSettleMs + playbackSettleMs}ms " +
        "total=${totalInitMs}ms earlyCapt=${earlyCaptureThread != null}"
    )
    return playbackOk
  }

  private fun initPlaybackTrack(): Boolean {
    val channelMask = if (profile.playbackStereo) {
      AudioFormat.CHANNEL_OUT_STEREO
    } else {
      AudioFormat.CHANNEL_OUT_MONO
    }
    playbackChannels = if (profile.playbackStereo) 2 else 1

    val minPlayBuf = AudioTrack.getMinBufferSize(
      portRate,
      channelMask,
      AudioFormat.ENCODING_PCM_16BIT
    )
    if (minPlayBuf <= 0) {
      Log.e(TAG, "AudioTrack.getMinBufferSize failed: $minPlayBuf (rate=$portRate ch=$playbackChannels)")
      return false
    }

    val requestedBufBytes = if (profile.playbackBufferMs > 0) {
      maxOf(minPlayBuf, portRate * 2 * playbackChannels * profile.playbackBufferMs / 1000)
    } else {
      minPlayBuf
    }

    val usage = if (profile.playbackUsage >= 0) {
      profile.playbackUsage
    } else {
      AudioAttributes.USAGE_MEDIA
    }
    val contentType = if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
      AudioAttributes.CONTENT_TYPE_SPEECH
    } else {
      AudioAttributes.CONTENT_TYPE_MUSIC
    }

    // SM6150 / Tensor require incall_music_enabled=true BEFORE AudioTrack.Builder.build().
    if (profile.incallMusicBeforeTrack) {
      enableIncallMusic()
    }

    val attrs = AudioAttributes.Builder()
      .setUsage(usage)
      .setContentType(contentType)
      .build()
    val format = AudioFormat.Builder()
      .setSampleRate(portRate)
      .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
      .setChannelMask(channelMask)
      .build()

    val track = try {
      val builder = AudioTrack.Builder()
        .setAudioAttributes(attrs)
        .setAudioFormat(format)
        .setTransferMode(AudioTrack.MODE_STREAM)
      if (profile.playbackLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
      } else {
        builder.setBufferSizeInBytes(requestedBufBytes)
      }
      builder.build()
    } catch (e: Exception) {
      Log.e(TAG, "AudioTrack.Builder failed: ${e.message}", e)
      return false
    }

    if (track.state != AudioTrack.STATE_INITIALIZED) {
      Log.e(TAG, "AudioTrack not initialized (state=${track.state})")
      try {
        track.release()
      } catch (_: Exception) {
      }
      return false
    }

    if (profile.playbackToTelephonyTx) {
      routePlaybackToTelephonyTx(track)
    }

    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val audioMode = am?.mode ?: -1
    var musicVol = -1
    var musicMax = -1
    var musicMuted = false
    if (am != null) {
      try {
        musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        musicMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        musicMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
        if (profile.silenceLocalAudio && profile.playbackToTelephonyTx && musicMax > 0 && (musicVol == 0 || musicMuted)) {
          val targetVol = (musicMax * profile.musicVolPercent / 100).coerceAtLeast(1)
          am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
          am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
          musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
          musicMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
          Log.w(TAG, "STREAM_MUSIC was zero/muted during incall_music — raised to $musicVol/$musicMax")
        }
      } catch (e: Exception) {
        Log.w(TAG, "STREAM_MUSIC volume check failed: ${e.message}")
      }
    }

    val grantedFrames = track.bufferSizeInFrames
    val grantedMs = grantedFrames * 1000L / portRate
    val minFrames = minPlayBuf / (2 * playbackChannels)
    val safeGrantedFrames = grantedFrames.coerceAtLeast(portSamplesPerFrame * 2)
    val effectiveStartThreshold = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val initialThr = try {
        track.startThresholdInFrames
      } catch (_: Exception) {
        safeGrantedFrames
      }
      if (!profile.playbackLowLatency && initialThr > minFrames) {
        val desiredThr = minFrames.coerceIn(
          portSamplesPerFrame * PlaybackPacer.LOW_LATENCY_TARGET_CHUNKS,
          safeGrantedFrames
        )
        try {
          track.startThresholdInFrames = desiredThr
        } catch (e: Exception) {
          Log.w(TAG, "setStartThresholdInFrames($desiredThr) failed: ${e.message}")
        }
      }
      try {
        track.startThresholdInFrames
      } catch (_: Exception) {
        initialThr
      }
    } else {
      if (profile.playbackLowLatency) {
        portSamplesPerFrame * PlaybackPacer.LOW_LATENCY_TARGET_CHUNKS
      } else {
        safeGrantedFrames
      }
    }

    val targetFrames = PlaybackPacer.recommendedTargetFrames(
      framesPerChunk = portSamplesPerFrame,
      minBufferFrames = minFrames,
      grantedBufferFrames = safeGrantedFrames,
      startThresholdFrames = effectiveStartThreshold,
      lowLatency = profile.playbackLowLatency
    )
    val pacer = PlaybackPacer(
      sampleRateHz = portRate,
      framesPerChunk = portSamplesPerFrame,
      trackBufferFrames = safeGrantedFrames,
      targetBufferedFrames = targetFrames,
      allowFullBufferTarget = !profile.playbackLowLatency
    )

    audioTrack = track
    playbackPacer = pacer

    Log.i(
      TAG,
      "AudioTrack ready: rate=${portRate}Hz ch=$playbackChannels minFrames=$minFrames " +
        "grantedFrames=$grantedFrames (${grantedMs}ms) startThr=$effectiveStartThreshold " +
        "targetReserve=${pacer.targetBufferedFrames}f (${pacer.targetBufferedFrames * 1000 / portRate}ms) " +
        "lowLat=${profile.playbackLowLatency} mode=$audioMode musicVol=$musicVol/$musicMax(m=$musicMuted)"
    )
    return true
  }

  private data class ReleaseTiming(
    val joinMs: Long,
    val capReleaseMs: Long,
    val trackReleaseMs: Long
  )

  private fun releaseWorkersAndResources(): ReleaseTiming {
    closeAudioDumps()

    val ws: List<Thread>
    val earlyCap: CaptureSource?
    synchronized(resourceLock) {
      ws = workers
      workers = emptyList()
      earlyCaptureThread = null
      earlyCap = capture
    }
    try {
      earlyCap?.close()
    } catch (_: Exception) {
    }

    val joinStartNs = System.nanoTime()
    val self = Thread.currentThread()
    for (t in ws) {
      if (t !== self) {
        try {
          t.interrupt()
        } catch (_: Exception) {
        }
      }
    }
    for (t in ws) {
      if (t !== self) {
        try {
          t.join(JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
        }
      }
    }
    val joinMs = (System.nanoTime() - joinStartNs) / 1_000_000L

    val finalCap: CaptureSource?
    val trk: AudioTrack?
    synchronized(resourceLock) {
      finalCap = capture
      capture = null
      trk = audioTrack
      audioTrack = null
    }

    stopRootPcm()

    val capStartNs = System.nanoTime()
    if (earlyCap != null && earlyCap !== finalCap) {
      try {
        earlyCap.release()
      } catch (e: Exception) {
        Log.w(TAG, "Early capture release warning: ${e.message}")
      }
    }
    try {
      finalCap?.release()
    } catch (e: Exception) {
      Log.w(TAG, "Capture release warning: ${e.message}")
    }
    val capReleaseMs = (System.nanoTime() - capStartNs) / 1_000_000L

    val trkStartNs = System.nanoTime()
    if (trk != null) {
      try {
        trk.pause()
      } catch (_: Exception) {
      }
      try {
        trk.flush()
      } catch (_: Exception) {
      }
      try {
        trk.stop()
      } catch (_: Exception) {
      }
      try {
        trk.release()
      } catch (e: Exception) {
        Log.w(TAG, "AudioTrack release warning: ${e.message}")
      }
    }
    val trackReleaseMs = (System.nanoTime() - trkStartNs) / 1_000_000L
    return ReleaseTiming(joinMs = joinMs, capReleaseMs = capReleaseMs, trackReleaseMs = trackReleaseMs)
  }

  private fun cleanupPartialInit() {
    releaseWorkersAndResources()
    stopHalAudioImmediately()
    restoreHalCallParams()
  }

  // ── Playback loop (SIP -> GSM uplink) ───────────────────────────────

  private fun playbackLoop() {
    val directBuf = ByteBuffer.allocateDirect(portFrameBytes)
    val monoBuf = ByteArray(portFrameBytes)
    val stereoBuf = ByteArray(portFrameBytes * 2)
    val silenceMono = ByteArray(portFrameBytes)
    val silenceStereo = ByteArray(portFrameBytes * 2)
    var wasPlayingSilence = true

    // Root PCM path (Exynos 9820)
    val rPlay = rootPlay
    if (rPlay != null) {
      drainStaleDownlinkFrames(directBuf)
      nextRootPlayNs = 0L
      while (running.get()) {
        val pop = pipe.popDownlink(directBuf, portFrameBytes)
        copyFromDirect(directBuf, monoBuf, portFrameBytes)
        val out = processDownlinkFrame(monoBuf, silenceMono, pop.gotAudio, pop.wasEmpty, wasPlayingSilence)
        wasPlayingSilence = !pop.gotAudio
        if (!writeRootPlaybackFrame(rPlay, out)) {
          notifyFatalWorkerError("RootPcm playback write failed")
          break
        }
      }
      return
    }

    val track = audioTrack ?: return
    val pacer = playbackPacer ?: return
    val bytesPerFrame = 2 * playbackChannels

    // Discard stale frames queued during the route/mixer settle window while keeping
    // enough fresh frames to prefill the track up to its target reserve immediately.
    val prefillKeep = (pacer.targetBufferedFrames / portSamplesPerFrame).coerceIn(2, 6)
    drainStaleDownlinkFrames(directBuf, keepFrames = prefillKeep)

    try {
      track.play()
      Log.i(TAG, "AudioTrack playing: routedTo=${track.routedDevice?.type} head=${track.playbackHeadPosition}")
    } catch (e: Exception) {
      Log.e(TAG, "AudioTrack.play() failed: ${e.message}", e)
      notifyFatalWorkerError("AudioTrack.play failed: ${e.message}")
      return
    }

    if (!profile.incallMusicBeforeTrack) {
      enableIncallMusic()
    }
    enableIncallMusicViaMixer()

    var inFallback = false
    var fallbackLogs = 0

    while (running.get()) {
      val head = try {
        track.playbackHeadPosition
      } catch (e: Exception) {
        Log.w(TAG, "playbackHeadPosition failed: ${e.message}")
        0
      }

      when (val decision = pacer.poll(head, System.nanoTime())) {
        is PlaybackPacer.Decision.Wait -> {
          try {
            Thread.sleep(decision.sleepMs)
          } catch (_: InterruptedException) {
            break
          }
        }

        is PlaybackPacer.Decision.WriteNextFrame -> {
          val snap = pacer.snapshot()
          if (!inFallback && snap.mode == PlaybackPacer.PacingMode.CLOCK_FALLBACK) {
            inFallback = true
            if (fallbackLogs < MAX_FALLBACK_LOGS) {
              fallbackLogs++
              Log.w(
                TAG,
                "AudioTrack playbackHeadPosition stalled at ${snap.unwrappedHeadFrames} " +
                  "(written=${snap.writtenFrames}); switched to 20 ms wall-clock pacing"
              )
            }
          } else if (inFallback && snap.mode == PlaybackPacer.PacingMode.HEAD_TRACKED) {
            inFallback = false
            if (fallbackLogs <= MAX_FALLBACK_LOGS) {
              Log.i(
                TAG,
                "AudioTrack playbackHeadPosition resumed at ${snap.unwrappedHeadFrames} " +
                  "(written=${snap.writtenFrames})"
              )
            }
          }

          val pop = pipe.popDownlink(directBuf, portFrameBytes)
          copyFromDirect(directBuf, monoBuf, portFrameBytes)

          val outBytes: ByteArray
          val outLen: Int
          if (!pop.gotAudio) {
            downlinkUnderruns++
            playbackRms = 0
            currentPlaybackActive = false
            wasPlayingSilence = true
            if (playbackChannels == 2) {
              outBytes = silenceStereo
              outLen = portFrameBytes * 2
            } else {
              outBytes = silenceMono
              outLen = portFrameBytes
            }
          } else {
            val processed = processDownlinkFrame(
              monoBuf = monoBuf,
              silenceMono = silenceMono,
              gotAudio = true,
              queueWasEmpty = pop.wasEmpty,
              wasPlayingSilence = wasPlayingSilence
            )
            wasPlayingSilence = false
            if (playbackChannels == 2) {
              outLen = GsmAudioDsp.monoToStereo(processed, stereoBuf, portFrameBytes)
              outBytes = stereoBuf
            } else {
              outBytes = processed
              outLen = portFrameBytes
            }
          }

          val ok = pacer.writeCompleteFrame(
            byteCount = outLen,
            bytesPerFrame = bytesPerFrame,
            nowNsProvider = { System.nanoTime() },
            sleepMsFn = { ms ->
              try {
                Thread.sleep(ms)
              } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
              }
            },
            isRunning = { running.get() },
            writeChunk = { off, len ->
              track.write(outBytes, off, len, AudioTrack.WRITE_NON_BLOCKING)
            }
          )
          if (!ok && running.get()) {
            val errSnap = pacer.snapshot()
            if (errSnap.writeErrors <= 5L || errSnap.writeErrors % 50L == 0L) {
              Log.w(
                TAG,
                "AudioTrack write incomplete (errors=${errSnap.writeErrors}, timeouts=${errSnap.writeTimeouts})"
              )
            }
          }
        }
      }
    }
  }

  private fun processDownlinkFrame(
    monoBuf: ByteArray,
    silenceMono: ByteArray,
    gotAudio: Boolean,
    queueWasEmpty: Boolean,
    wasPlayingSilence: Boolean
  ): ByteArray {
    if (!gotAudio) {
      downlinkUnderruns++
      playbackRms = 0
      currentPlaybackActive = false
      return silenceMono
    }

    if ((wasPlayingSilence || queueWasEmpty) && profile.playbackFadeIn) {
      GsmAudioDsp.applyFadeIn(monoBuf, portRate, FADE_IN_DURATION_MS, portFrameBytes)
    }

    val rawRms = GsmAudioDsp.pcmRms(monoBuf, portFrameBytes)
    currentPlaybackActive = rawRms > profile.echoGateThreshold

    val gain = effectivePlaybackGain()
    GsmAudioDsp.applyDownlinkGainAndLimit(monoBuf, gain, portFrameBytes)

    if (agentMuted) {
      monoBuf.fill(0)
      playbackRms = 0
    } else {
      playbackRms = if (gain != 1.0) GsmAudioDsp.pcmRms(monoBuf, portFrameBytes) else rawRms
    }

    playDump?.let { dump ->
      try {
        dump.write(monoBuf, 0, portFrameBytes)
      } catch (_: Exception) {
      }
    }

    return monoBuf
  }

  private fun drainStaleDownlinkFrames(directBuf: ByteBuffer, keepFrames: Int = 2) {
    var drained = 0
    val keep = keepFrames.toLong().coerceAtLeast(2L)
    while (drained < MAX_PRE_START_DRAIN && pipe.getQueueStats().downlink.depthFrames > keep) {
      val res = pipe.popDownlink(directBuf, portFrameBytes)
      if (!res.gotAudio) break
      drained++
    }
    if (drained > 0) {
      Log.i(TAG, "Drained $drained stale pre-start downlink frames before AudioTrack.play()")
    }
  }

  private fun effectivePlaybackGain(): Double {
    val dbFactor = if (profile.playbackGainDb != 0.0) {
      10.0.pow(profile.playbackGainDb / 20.0)
    } else {
      1.0
    }
    return profile.playbackGain.toDouble() * dbFactor * GsmCallManager.agentGainFactor
  }

  // ── Capture loop (GSM downlink -> SIP uplink) ───────────────────────

  private fun captureInitAndLoop() {
    val directBuf = ByteBuffer.allocateDirect(portFrameBytes)

    // 1. Root PCM capture path (Exynos 9820)
    val rCap = rootCap
    if (rCap != null) {
      captureRootPcmLoop(rCap, directBuf)
      return
    }

    // 2. RootCapture (tinycap, e.g. Pixel 7)
    val rcCfg = profile.rootCapture
    if (rcCfg != null && capture == null) {
      for (attempt in 1..ROOT_CAPTURE_ATTEMPTS) {
        if (!running.get()) return
        val src = RootPcmCapture(
          card = rcCfg.card,
          device = rcCfg.device,
          pcmRate = rcCfg.rate,
          outRate = portRate,
          setupCmd = DeviceProfile.resolveCmd(rcCfg.setupCmd),
          restoreCmd = DeviceProfile.resolveCmd(rcCfg.restoreCmd)
        )
        if (src.start()) {
          capture = src
          captureRate = portRate
          audioSourceName = src.name
          currentSourceId = ROOT_CAPTURE_SOURCE_ID
          Log.i(TAG, "Capture: source=${src.name} (${portRate}Hz via tinycap)")
          val stay = runCaptureLoop(src, directBuf)
          if (!running.get() || stay) return
          break
        }
        Log.w(TAG, "RootCapture attempt $attempt/$ROOT_CAPTURE_ATTEMPTS failed")
        sleepQuiet(500L)
      }
    }

    // 3. AudioRecord capture with silent/slow fallback switching
    var fallback = 0
    while (running.get() && fallback < MAX_CAPTURE_FALLBACKS) {
      val current = capture
      if (current != null) {
        val stay = runCaptureLoop(current, directBuf)
        if (!running.get() || stay) return
        fallback++
        continue
      }

      val candidates = buildCaptureConfigs(wideband).filterNot { it.source in silentSourceIds }
      if (candidates.isEmpty()) {
        Log.w(TAG, "All capture sources exhausted — uplink will stream silence")
        break
      }

      val maxAttempts = if (fallback == 0) 15 else 3
      var opened = false
      for (attempt in 1..maxAttempts) {
        if (!running.get()) return
        reAssertAppOps()
        sleepQuiet(500L)
        for (cfg in candidates) {
          if (!running.get()) return
          val src = tryOpenAudioRecord(cfg)
          if (src != null) {
            capture = src
            captureRate = cfg.rate
            audioSourceName = cfg.name
            currentSourceId = cfg.source
            Log.i(TAG, "Capture: source=${cfg.name} (${cfg.rate}Hz, fallback=$fallback)")
            opened = true
            break
          }
        }
        if (opened) break
        sleepQuiet(2_000L)
      }

      if (!opened) {
        fallback++
      }
    }

    // Never tear down the call if capture fails: empty uplink queue feeds exact PCM zeros to PJSIP.
    while (running.get()) {
      sleepQuiet(1_000L)
    }
  }

  /**
   * Reads 20 ms frames from [src], applies echo/noise gate + capture gain + optional
   * resampling to [portRate], and pushes into [pipe].
   *
   * Returns `true` if loop exited because [running] became false, `false` if the source
   * died / was silent / was too slow and caller should fall back to another source.
   */
  private fun runCaptureLoop(src: CaptureSource, directBuf: ByteBuffer): Boolean {
    if (!src.start()) {
      giveUpSource(src, "start() failed for ${src.name}", blacklist = true)
      return false
    }

    // Re-assert capture mixer commands once the record stream is open (SM6150 MultiMedia9),
    // strictly serialized on GsmMixer behind batchMixerSetup and guarded by call generation.
    if (profile.mixerCaptureCmd.isNotEmpty()) {
      val cmd = DeviceProfile.resolveCmd(profile.mixerCaptureCmd)
      GsmCallManager.submitCallMixerCommand(callMixerGeneration, "capture", cmd)
    }

    val capRate = captureRate
    val capFrameBytes = (capRate / 50) * 2
    val pcmBuf = ByteArray(capFrameBytes)
    val resampledBuf = if (capRate != portRate) ByteArray(portFrameBytes) else null

    val startMs = System.currentTimeMillis()
    var framesCaptured = 0L
    var rateChecked = false
    var silenceFrameCount = 0
    var sourceProven = false
    var lastDeadAirLogMs = 0L
    val silenceLimit = profile.captureSilenceFrames.coerceAtLeast(1)

    while (running.get()) {
      val n = src.read(pcmBuf)
      if (n < 0) {
        if (!running.get()) return true
        giveUpSource(src, "${src.name} returned dead read ($n)", blacklist = false)
        return false
      }
      if (n == 0) {
        sleepQuiet(2L)
        continue
      }
      if (n < capFrameBytes) {
        pcmBuf.fill(0, n, capFrameBytes)
      }

      framesCaptured++

      // Frame-rate watchdog (evaluated once at t >= 4s when silenceFallback is enabled).
      if (profile.silenceFallback && !rateChecked) {
        val elapsed = System.currentTimeMillis() - startMs
        if (elapsed >= RATE_CHECK_AFTER_MS) {
          rateChecked = true
          val expected = elapsed / 20L
          if (expected > 0L && (framesCaptured * 100L / expected) < RATE_MIN_PERCENT) {
            giveUpSource(
              src,
              "${src.name} too slow: $framesCaptured/$expected frames in ${elapsed}ms",
              blacklist = true
            )
            return false
          }
        }
      }

      capDump?.let { dump ->
        try {
          dump.write(pcmBuf, 0, capFrameBytes)
        } catch (_: Exception) {
        }
      }

      val rawRms = GsmAudioDsp.pcmRms(pcmBuf, capFrameBytes)
      rawCaptureRms = rawRms

      val shouldForward = echoGate.evaluate(
        rawCaptureRms = rawRms,
        playbackActive = currentPlaybackActive,
        playbackRms = playbackRms
      )

      // Silence detector (only counted during no-echo periods).
      if (echoGate.isNoEchoPeriod) {
        if (rawRms < SILENCE_RMS_THRESHOLD) {
          silenceFrameCount++
          if (silenceFrameCount == 10 || silenceFrameCount == 20) {
            Log.w(TAG, "Capture ${src.name} silent for $silenceFrameCount frames (rawCapRMS=$rawRms)")
          }
          if (silenceFrameCount >= silenceLimit) {
            if (sourceProven || !profile.silenceFallback) {
              val now = System.currentTimeMillis()
              if (now - lastDeadAirLogMs >= DEAD_AIR_LOG_INTERVAL_MS) {
                lastDeadAirLogMs = now
                Log.i(TAG, "Dead air on ${src.name} (${silenceFrameCount}f, source proven — keeping it)")
              }
              silenceFrameCount = 0
            } else {
              giveUpSource(
                src,
                "${src.name} silent for $silenceFrameCount frames (limit=$silenceLimit)",
                blacklist = true
              )
              return false
            }
          }
        } else {
          silenceFrameCount = 0
          sourceProven = true
        }
      }

      if (shouldForward) {
        GsmAudioDsp.applyUplinkGainAndClamp(pcmBuf, profile.captureGain, capFrameBytes)
        captureRms = if (profile.captureGain > 1) GsmAudioDsp.pcmRms(pcmBuf, capFrameBytes) else rawRms
      } else {
        pcmBuf.fill(0)
        captureRms = 0
      }

      val outBuf = when {
        resampledBuf == null -> pcmBuf
        capRate == 8000 && portRate == 16000 -> {
          GsmAudioDsp.upsample8kTo16k(pcmBuf, resampledBuf, capFrameBytes)
          resampledBuf
        }

        capRate == 16000 && portRate == 8000 -> {
          GsmAudioDsp.downsample16kTo8k(pcmBuf, resampledBuf, capFrameBytes)
          resampledBuf
        }

        else -> pcmBuf
      }

      copyToDirect(outBuf, directBuf, portFrameBytes)
      if (pipe.pushUplink(directBuf, portFrameBytes)) {
        uplinkPushedFrames++
      }
    }
    return true
  }

  private fun captureRootPcmLoop(rCap: RootPcm, directBuf: ByteBuffer) {
    val pcmBuf = ByteArray(portFrameBytes)
    val inp = rCap.input
    while (running.get()) {
      var read = 0
      while (read < portFrameBytes && running.get()) {
        val n = try {
          inp.read(pcmBuf, read, portFrameBytes - read)
        } catch (_: Exception) {
          -1
        }
        if (n <= 0) {
          notifyFatalWorkerError("RootPcm capture stream ended")
          return
        }
        read += n
      }
      if (!running.get()) return

      capDump?.let { dump ->
        try {
          dump.write(pcmBuf, 0, portFrameBytes)
        } catch (_: Exception) {
        }
      }

      val rawRms = GsmAudioDsp.pcmRms(pcmBuf, portFrameBytes)
      rawCaptureRms = rawRms
      val shouldForward = echoGate.evaluate(rawRms, currentPlaybackActive, playbackRms)
      if (shouldForward) {
        GsmAudioDsp.applyUplinkGainAndClamp(pcmBuf, profile.captureGain, portFrameBytes)
        captureRms = if (profile.captureGain > 1) GsmAudioDsp.pcmRms(pcmBuf, portFrameBytes) else rawRms
      } else {
        pcmBuf.fill(0)
        captureRms = 0
      }

      copyToDirect(pcmBuf, directBuf, portFrameBytes)
      if (pipe.pushUplink(directBuf, portFrameBytes)) {
        uplinkPushedFrames++
      }
    }
  }

  private fun giveUpSource(src: CaptureSource, reason: String, blacklist: Boolean) {
    Log.w(TAG, "Giving up capture source: $reason")
    if (blacklist && currentSourceId >= 0) {
      silentSourceIds.add(currentSourceId)
    }
    if (capture === src) {
      capture = null
    }
    try {
      src.close()
    } catch (_: Exception) {
    }
    Thread({
      try {
        src.release()
      } catch (_: Exception) {
      }
    }, "GSM-CapRelease").start()
  }

  // ── 10-second diagnostics & appops loop ─────────────────────────────

  private fun diagnosticsLoop() {
    // 3-second post-start safety pass (matches RtpSession timeoutLoop).
    if (diagPostStartDelayMs > 0L && (!sleepQuiet(diagPostStartDelayMs) || !running.get())) return
    runReAssertAppOps()
    reToggleIncallMusic()

    var tick = 0
    while (running.get()) {
      val delayMs = if (tick == 0) diagFirstDelayMs else diagIntervalMs
      if (delayMs > 0L && (!sleepQuiet(delayMs) || !running.get())) break
      tick++

      if (tick <= 2 || tick % 3 == 0) {
        runReAssertAppOps()
      }

      val qStats = pipe.getQueueStats()
      val pStats = playbackPacer?.snapshot()
      val trackInfo = if (pStats != null) {
        "trk(${pStats.mode.name.take(4)} unp=${pStats.unplayedFrames}f/${pStats.unplayedMs}ms " +
          "tgt=${pStats.targetBufferedFrames}f buf=${pStats.trackBufferFrames}f " +
          "pw=${pStats.partialWrites} err=${pStats.writeErrors} to=${pStats.writeTimeouts})"
      } else {
        "trk(rootPcm)"
      }
      val rtpStat = try {
        streamStatProvider?.invoke()
      } catch (_: Exception) {
        null
      }

      val line = buildString {
        append("AUDIO: src=").append(audioSourceName)
        append(" rawCapRMS=").append(rawCaptureRms)
        append(" capRMS=").append(captureRms)
        append(" playRMS=").append(playbackRms)
        append(" fwd=").append(echoGate.forwardedFrames)
        append(" echo=").append(echoGate.echoGatedFrames)
        append(" noise=").append(echoGate.noiseGatedFrames)
        append(" playUnd=").append(downlinkUnderruns)
        append(" | ").append(trackInfo)
        append(" | ").append(qStats.formatCompact(portRate))
        if (!rtpStat.isNullOrBlank()) {
          append(" | ").append(rtpStat)
        }
      }
      Log.i(TAG, line)
      listener?.onAudioStats(line)

      if (audioDiagEnabled) {
        val diagLine = buildAudioDiagLine(pStats)
        Log.i(TAG, diagLine)
        listener?.onAudioStats(diagLine)
      }
    }
  }

  private fun runReAssertAppOps() {
    val override = reAssertAppOpsOverride
    if (override != null) {
      override.invoke()
    } else {
      reAssertAppOps()
    }
  }

  private fun buildAudioDiagLine(pStats: PlaybackPacer.Stats?): String {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val audioMode = try {
      am?.mode ?: -1
    } catch (_: Exception) {
      -1
    }
    val musicVol = try {
      if (am != null) {
        "${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
      } else {
        "n/a"
      }
    } catch (_: Exception) {
      "n/a"
    }
    val routedTo = try {
      audioTrack?.routedDevice?.type?.toString() ?: "none"
    } catch (_: Exception) {
      "n/a"
    }
    val gainStr = String.format(Locale.US, "%.2f", effectivePlaybackGain())
    val headStr = pStats?.unwrappedHeadFrames?.toString() ?: "n/a"
    val writtenStr = pStats?.writtenFrames?.toString() ?: "n/a"
    return "AUDIO-DIAG: profile=${profile.name} mode=$audioMode musicVol=$musicVol " +
      "routedTo=$routedTo capRate=${captureRate}Hz portRate=${portRate}Hz ch=$playbackChannels " +
      "gain=$gainStr volStep=${GsmCallManager.agentVolumeStep} muted=$agentMuted " +
      "head=$headStr written=$writtenStr uplinkPushed=$uplinkPushedFrames"
  }

  // ── Capture source config & AudioRecord helpers ─────────────────────

  private data class SourceConfig(
    val source: Int,
    val rate: Int,
    val name: String
  )

  private fun buildCaptureConfigs(wideband: Boolean): List<SourceConfig> {
    val configs = mutableListOf<SourceConfig>()
    if (wideband) {
      configs += SourceConfig(MediaRecorder.AudioSource.VOICE_CALL, 16000, "VOICE_CALL@16k")
    }
    configs += SourceConfig(MediaRecorder.AudioSource.VOICE_CALL, 8000, "VOICE_CALL")

    if (profile.voiceDownlinkWorks) {
      if (wideband) {
        configs += SourceConfig(MediaRecorder.AudioSource.VOICE_DOWNLINK, 16000, "VOICE_DOWNLINK@16k")
      }
      configs += SourceConfig(MediaRecorder.AudioSource.VOICE_DOWNLINK, 8000, "VOICE_DOWNLINK")
    }

    if (profile.preferUnprocessedMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      configs += SourceConfig(MediaRecorder.AudioSource.UNPROCESSED, 8000, "UNPROCESSED")
      configs += SourceConfig(MediaRecorder.AudioSource.CAMCORDER, 8000, "CAMCORDER")
    }

    configs += SourceConfig(MediaRecorder.AudioSource.VOICE_RECOGNITION, 8000, "VOICE_RECOGNITION")
    configs += SourceConfig(MediaRecorder.AudioSource.MIC, 8000, "MIC")
    configs += SourceConfig(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 8000, "VOICE_COMMUNICATION")

    if (profile.voiceDownlinkWorks) {
      configs.removeAll { it.source == MediaRecorder.AudioSource.VOICE_CALL }
      val dl = configs.filter { it.source == MediaRecorder.AudioSource.VOICE_DOWNLINK }
      configs.removeAll { it.source == MediaRecorder.AudioSource.VOICE_DOWNLINK }
      configs.addAll(0, dl)
    } else {
      if (wideband) {
        configs += SourceConfig(MediaRecorder.AudioSource.VOICE_DOWNLINK, 16000, "VOICE_DOWNLINK@16k")
      }
      configs += SourceConfig(MediaRecorder.AudioSource.VOICE_DOWNLINK, 8000, "VOICE_DOWNLINK")
    }

    if (profile.preferVoiceRecognition) {
      val vr = configs.filter { it.source == MediaRecorder.AudioSource.VOICE_RECOGNITION }
      configs.removeAll { it.source == MediaRecorder.AudioSource.VOICE_RECOGNITION }
      configs.addAll(0, vr)
    }

    return configs
  }

  @SuppressLint("MissingPermission")
  private fun tryOpenAudioRecord(cfg: SourceConfig): AudioRecordSource? {
    val minBuf = AudioRecord.getMinBufferSize(
      cfg.rate,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT
    )
    if (minBuf <= 0) {
      Log.w(TAG, "AudioRecord.getMinBufferSize failed for ${cfg.name}: $minBuf")
      return null
    }
    val bufSize = minBuf.coerceAtLeast(cfg.rate / 50 * 2 * 2) // at least 40 ms
    val rec = newAudioRecord(cfg.source, cfg.rate, bufSize) ?: return null
    if (rec.state != AudioRecord.STATE_INITIALIZED) {
      try {
        rec.release()
      } catch (_: Exception) {
      }
      return null
    }
    if (profile.captureFromTelephonyRx) {
      routeCaptureToTelephonyRx(rec)
    }
    return AudioRecordSource(rec, cfg.name)
  }

  @SuppressLint("MissingPermission")
  private fun newAudioRecord(source: Int, rate: Int, bufSize: Int): AudioRecord? {
    try {
      return AudioRecord(
        source,
        rate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufSize
      )
    } catch (e: IllegalArgumentException) {
      // Android 8.1 rejects VOICE_DOWNLINK/VOICE_CALL via public ctor; try hidden 4-arg ctor.
      Log.d(TAG, "Public AudioRecord($source) rejected (${e.message}), trying hidden AudioAttributes ctor")
    } catch (e: Exception) {
      Log.w(TAG, "AudioRecord($source) failed: ${e.message}")
      return null
    }

    return try {
      val attrs = AudioAttributes.Builder().build()
      val mSourceField = AudioAttributes::class.java.getDeclaredField("mSource")
      mSourceField.isAccessible = true
      mSourceField.setInt(attrs, source)
      val fmt = AudioFormat.Builder()
        .setSampleRate(rate)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()
      val ctor = AudioRecord::class.java.getDeclaredConstructor(
        AudioAttributes::class.java,
        AudioFormat::class.java,
        Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType
      )
      ctor.isAccessible = true
      ctor.newInstance(attrs, fmt, bufSize, 0)
    } catch (e: Exception) {
      Log.w(TAG, "Hidden AudioRecord($source) failed: ${e.message}")
      null
    }
  }

  private fun routeCaptureToTelephonyRx(rec: AudioRecord) {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    val telephony = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
      .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    if (telephony != null) {
      val ok = rec.setPreferredDevice(telephony)
      Log.i(TAG, "Capture preferred device TYPE_TELEPHONY: ok=$ok id=${telephony.id}")
    } else {
      Log.w(TAG, "Capture TYPE_TELEPHONY input device not found")
    }
  }

  private fun routePlaybackToTelephonyTx(track: AudioTrack) {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    val telephony = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
      .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    if (telephony != null) {
      val ok = track.setPreferredDevice(telephony)
      Log.i(TAG, "Playback preferred device TYPE_TELEPHONY: ok=$ok id=${telephony.id}")
    } else {
      Log.w(TAG, "Playback TYPE_TELEPHONY output device not found")
    }
  }

  // ── Root PCM (Exynos 9820) ──────────────────────────────────────────

  private fun startRootPcm(route: RootPcmRoute): Boolean = synchronized(ROOT_PCM_LOCK) {
    val setup = DeviceProfile.resolveCmd(route.setupCmd)
    if (setup.isNotEmpty()) {
      val out = RootShell.execForOutput(setup, timeoutMs = 8_000L)
      if (out.isNotBlank()) Log.i(TAG, "RootPcm setup: $out")
    }

    val common = "-D ${route.card} -c ${route.channels} -r $portRate -b 16 -p ${portRate / 100} -m -w 3000"
    val capArgs = "cap $common -d ${route.captureDevice} -n 4 -q 10"
    val playArgs = buildString {
      append("play ").append(common).append(" -d ").append(route.playDevice).append(" -n 3 -q 6")
      if (route.pacerDevice >= 0) {
        append(" -P ").append(route.pacerDevice)
      }
    }
    val playBanners = if (route.pacerDevice >= 0) 2 else 1

    val cap = RootPcm.start(TINYPCM_BIN, capArgs, "cap", banners = 1, timeoutMs = 3_000L)
    val play = if (cap != null) {
      RootPcm.start(TINYPCM_BIN, playArgs, "play", banners = playBanners, timeoutMs = 3_000L)
    } else {
      null
    }

    if (cap == null || play == null) {
      cap?.stop()
      play?.stop()
      val teardown = DeviceProfile.resolveCmd(route.teardownCmd)
      if (teardown.isNotEmpty()) RootShell.execForOutput(teardown, timeoutMs = 8_000L)
      return false
    }

    rootCap = cap
    rootPlay = play
    captureRate = portRate
    playbackChannels = 1
    audioSourceName = "RootPcm(${route.card}:${route.captureDevice}@${portRate / 1000}k)"
    nextRootPlayNs = 0L

    val connect = DeviceProfile.resolveCmd(route.connectCmd)
    if (connect.isNotEmpty()) {
      val out = RootShell.execForOutput(connect, timeoutMs = 8_000L)
      if (out.isNotBlank()) Log.i(TAG, "RootPcm connect: $out")
    }
    Log.i(
      TAG,
      "RootPcm started: rate=${portRate}Hz card=${route.card} cap=${route.captureDevice} play=${route.playDevice}"
    )
    true
  }

  private fun stopRootPcm() = synchronized(ROOT_PCM_LOCK) {
    val cap = rootCap
    val play = rootPlay
    if (cap == null && play == null) return
    val route = profile.rootPcm
    if (route != null) {
      val disconnect = DeviceProfile.resolveCmd(route.disconnectCmd)
      if (disconnect.isNotEmpty()) RootShell.execForOutput(disconnect, timeoutMs = 8_000L)
    }
    rootCap = null
    rootPlay = null
    try {
      cap?.stop()
    } catch (_: Exception) {
    }
    try {
      play?.stop()
    } catch (_: Exception) {
    }
    if (route != null) {
      val teardown = DeviceProfile.resolveCmd(route.teardownCmd)
      if (teardown.isNotEmpty()) RootShell.execForOutput(teardown, timeoutMs = 8_000L)
    }
  }

  private fun writeRootPlaybackFrame(pcm: RootPcm, frame: ByteArray): Boolean {
    return try {
      pcm.output.write(frame, 0, portFrameBytes)
      pcm.output.flush()
      val now = System.nanoTime()
      if (nextRootPlayNs == 0L || now - nextRootPlayNs > 60_000_000L) {
        nextRootPlayNs = now + 20_000_000L
      } else {
        nextRootPlayNs += 20_000_000L
      }
      val waitNs = nextRootPlayNs - System.nanoTime()
      if (waitNs > 1_000_000L) {
        Thread.sleep(waitNs / 1_000_000L)
      }
      true
    } catch (e: Exception) {
      if (running.get()) Log.w(TAG, "RootPcm playback write failed: ${e.message}")
      false
    }
  }

  // ── HAL parameters, incall_music, mixer, appops ─────────────────────

  private fun setHalCallState(state: Int) {
    if (profile.halCallActiveVsids.isEmpty()) return
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    for (vsid in profile.halCallActiveVsids) {
      try {
        am.setParameters("vsid=$vsid;call_state=$state")
      } catch (e: Exception) {
        Log.w(TAG, "setParameters(vsid=$vsid;call_state=$state) failed: ${e.message}")
      }
    }
    Log.i(TAG, "HAL call_state=$state announced for vsids=${profile.halCallActiveVsids}")
  }

  private fun applyHalCallParams() {
    if (profile.halCallParams.isEmpty()) return
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    for (p in profile.halCallParams) {
      try {
        am.setParameters(p)
      } catch (e: Exception) {
        Log.w(TAG, "setParameters($p) failed: ${e.message}")
      }
    }
  }

  private fun restoreHalCallParams() {
    if (profile.halCallParamsRestore.isEmpty()) return
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    for (p in profile.halCallParamsRestore) {
      try {
        am.setParameters(p)
      } catch (e: Exception) {
        Log.w(TAG, "restore setParameters($p) failed: ${e.message}")
      }
    }
  }

  private fun enableIncallMusic() {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    val param = profile.incallMusicParam
    if (param.isNotEmpty()) {
      try {
        am.setParameters("$param=false")
        Thread.sleep(50L)
        am.setParameters("$param=true")
        Log.i(TAG, "Enabled HAL incall_music: $param=true")
      } catch (e: Exception) {
        Log.w(TAG, "enableIncallMusic($param) failed: ${e.message}")
      }
    }
    GsmCallManager.enforceVolumes(am)
  }

  private fun reToggleIncallMusic() {
    if (profile.incallMusicBeforeTrack) return
    val param = profile.incallMusicParam
    if (param.isEmpty()) return
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
    try {
      am.setParameters("$param=true")
      GsmCallManager.enforceVolumes(am)
    } catch (e: Exception) {
      Log.w(TAG, "reToggleIncallMusic failed: ${e.message}")
    }
  }

  private fun enableIncallMusicViaMixer() {
    if (profile.mixerIncallMusicCmd.isEmpty()) return
    val cmd = DeviceProfile.resolveCmd(profile.mixerIncallMusicCmd)
    GsmCallManager.submitCallMixerCommand(callMixerGeneration, "incall_music", cmd)
  }

  private fun stopHalAudioImmediately() {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    if (am != null && profile.incallMusicParam.isNotEmpty()) {
      try {
        am.setParameters("${profile.incallMusicParam}=false")
      } catch (_: Exception) {
      }
    }
    setHalCallState(1)
  }

  private fun reAssertAppOps() {
    ensureRecordAudioAppOps(context, forceRootProbe = true)
  }

  // ── Audio dumps & utilities ─────────────────────────────────────────

  private fun openAudioDumps() {
    try {
      val dir = File(context.filesDir, "dump").apply { mkdirs() }
      capDump = FileOutputStream(File(dir, "cap.raw"))
      playDump = FileOutputStream(File(dir, "play.raw"))
      Log.i(TAG, "Audio dump enabled -> ${dir.absolutePath}/{cap,play}.raw")
    } catch (e: Exception) {
      Log.w(TAG, "Could not open audio dumps: ${e.message}")
    }
  }

  private fun closeAudioDumps() {
    try {
      capDump?.close()
    } catch (_: Exception) {
    }
    try {
      playDump?.close()
    } catch (_: Exception) {
    }
    capDump = null
    playDump = null
  }

  private fun notifyFatalWorkerError(reason: String) {
    if (running.get() && !stopped.get() && fatalErrorReported.compareAndSet(false, true)) {
      listener?.onAudioError(reason)
    }
  }

  private fun notifyAudioStopped() {
    if (stopNotified.compareAndSet(false, true)) {
      listener?.onAudioStopped()
    }
  }

  private fun loopThread(name: String, urgentAudio: Boolean, block: () -> Unit): Thread =
    Thread({
      if (urgentAudio) {
        try {
          Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
      }
      try {
        block()
      } catch (_: InterruptedException) {
        // Normal teardown
      } catch (t: Throwable) {
        Log.e(TAG, "Audio worker $name crashed: ${t.message}", t)
        notifyFatalWorkerError("$name failed: ${t.javaClass.simpleName}: ${t.message}")
      }
    }, name).apply {
      isDaemon = true
      start()
    }

  private fun sleepQuiet(ms: Long): Boolean {
    return try {
      Thread.sleep(ms)
      true
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
  }

  companion object {
    private const val TAG = "GsmAudioEngine"
    private const val TINYPCM_BIN = "/data/local/tmp/tinypcm"
    private const val MAX_PRE_START_DRAIN = 12
    private const val MAX_FALLBACK_LOGS = 5
    private const val MIXER_SETUP_WAIT_TIMEOUT_MS = 4_000L
    private const val FADE_IN_DURATION_MS = 5
    private const val ROOT_CAPTURE_ATTEMPTS = 3
    private const val ROOT_CAPTURE_SOURCE_ID = 999
    private const val MAX_CAPTURE_FALLBACKS = 5
    private const val RATE_CHECK_AFTER_MS = 4_000L
    private const val RATE_MIN_PERCENT = 85L
    private const val SILENCE_RMS_THRESHOLD = 10
    private const val DEAD_AIR_LOG_INTERVAL_MS = 30_000L
    private const val POST_START_SAFETY_DELAY_MS = 3_000L
    private const val FIRST_STATS_DELAY_MS = 2_000L
    private const val STATS_INTERVAL_MS = 10_000L
    private const val JOIN_TIMEOUT_MS = 400L
    private const val INIT_WAIT_TIMEOUT_MS = 4_500L

    private val ROOT_PCM_LOCK = Any()

    private fun copyFromDirect(src: ByteBuffer, dst: ByteArray, len: Int) {
      src.clear()
      src.get(dst, 0, len)
    }

    private fun copyToDirect(src: ByteArray, dst: ByteBuffer, len: Int) {
      dst.clear()
      dst.put(src, 0, len)
      dst.flip()
    }

    /**
     * Fast in-process check for runtime `RECORD_AUDIO` permission and `OPSTR_RECORD_AUDIO`.
     * Avoids a ~100-250 ms `su` fork on the call-start critical path when already allowed.
     */
    internal fun isRecordAudioAllowedInProcess(context: Context): Boolean {
      val granted = try {
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
      } catch (_: Exception) {
        false
      }
      if (!granted) return false
      val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
      val mode = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName)
        } else {
          @Suppress("DEPRECATION")
          appOps.checkOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), context.packageName)
        }
      } catch (_: Exception) {
        return false
      }
      return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Fast-probe + grant `RECORD_AUDIO` appops via [RootShell] when needed.
     * Matches `CallOrchestrator.forceAllowRecordAudio()` so `AudioRecord` never
     * silently receives zeros on screen-off / background start on Android 12+.
     */
    fun ensureRecordAudioAppOps(context: Context, forceRootProbe: Boolean = false) {
      if (!forceRootProbe && isRecordAudioAllowedInProcess(context)) {
        return
      }
      val pkg = context.packageName
      val uidFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "--uid " else ""
      try {
        val current = RootShell.execForOutput(
          "appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1",
          timeoutMs = 5_000L
        )
        if (current.contains("allow", ignoreCase = true)) {
          return
        }
        val revokeLine = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          "appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>/dev/null; "
        } else {
          ""
        }
        val grantCmd = buildString {
          append("pm grant $pkg android.permission.RECORD_AUDIO 2>/dev/null; ")
          append(revokeLine)
          append("appops set ${uidFlag}$pkg RECORD_AUDIO allow 2>/dev/null; ")
          append("appops set $pkg RECORD_AUDIO allow 2>/dev/null; ")
          append("appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1")
        }
        val out = RootShell.execForOutput(grantCmd, timeoutMs = 8_000L)
        if (!out.contains("allow", ignoreCase = true)) {
          RootShell.execForOutput(
            "cmd appops set ${uidFlag}$pkg RECORD_AUDIO allow 2>/dev/null; cmd appops set $pkg RECORD_AUDIO allow 2>/dev/null",
            timeoutMs = 5_000L
          )
        }
      } catch (e: Exception) {
        Log.w(TAG, "ensureRecordAudioAppOps warning: ${e.message}")
      }
    }
  }
}
