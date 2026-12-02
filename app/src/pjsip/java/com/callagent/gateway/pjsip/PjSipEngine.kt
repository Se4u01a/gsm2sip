package com.callagent.gateway.pjsip

import android.util.Log
import com.callagent.gateway.service.GatewayLog
import com.callagent.gateway.sip.engine.RegistrationBackoffPolicy
import com.callagent.gateway.sip.engine.SipCallEndInfo
import com.callagent.gateway.sip.engine.SipCallHandle
import com.callagent.gateway.sip.engine.SipCallProgressState
import com.callagent.gateway.sip.engine.SipConfig
import com.callagent.gateway.sip.engine.SipConfigValidator
import com.callagent.gateway.sip.engine.SipDtmfEvent
import com.callagent.gateway.sip.engine.SipEngine
import com.callagent.gateway.sip.engine.SipHeaderParser
import com.callagent.gateway.sip.engine.SipIncomingInvite
import com.callagent.gateway.sip.engine.SipRegistrationState
import com.callagent.gateway.sip.engine.SipStreamStats
import com.callagent.gateway.sip.engine.Stage1AudioMode
import org.pjsip.pjsua2.Account
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.AudioMedia
import org.pjsip.pjsua2.AuthCredInfo
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallInfo
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.Endpoint
import org.pjsip.pjsua2.EpConfig
import org.pjsip.pjsua2.IpChangeParam
import org.pjsip.pjsua2.LogEntry
import org.pjsip.pjsua2.LogWriter
import org.pjsip.pjsua2.OnAudioMediaOpCompletedParam
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallReplaceRequestParam
import org.pjsip.pjsua2.OnCallRxOfferParam
import org.pjsip.pjsua2.OnCallRxReinviteParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnCallTransferRequestParam
import org.pjsip.pjsua2.OnCallTxOfferParam
import org.pjsip.pjsua2.OnDtmfEventParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.OnRegStateParam
import org.pjsip.pjsua2.SipHeader
import org.pjsip.pjsua2.SipHeaderVector
import org.pjsip.pjsua2.ToneDesc
import org.pjsip.pjsua2.ToneDescVector
import org.pjsip.pjsua2.ToneGenerator
import org.pjsip.pjsua2.TransportConfig
import org.pjsip.pjsua2.pj_log_decoration
import org.pjsip.pjsua2.pjmedia_conf_op_type
import org.pjsip.pjsua2.pjmedia_srtp_use
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjsip_inv_state
import org.pjsip.pjsua2.pjsip_status_code
import org.pjsip.pjsua2.pjsip_transport_type_e
import org.pjsip.pjsua2.pjsua_100rel_use
import org.pjsip.pjsua2.pjsua_call_hold_type
import org.pjsip.pjsua2.pjsua_call_media_status
import org.pjsip.pjsua2.pjsua_dtmf_method
import org.pjsip.pjsua2.pjsua_sip_timer_use
import org.pjsip.pjsua2.pjsua_stun_use
import java.net.InetAddress
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * PJSIP 2.18 (PJSUA2) implementation of [SipEngine] (Stage 2 GSM audio bridge).
 *
 * Strict architectural invariants:
 *  - Every PJSUA2 API call from Kotlin executes on the single dedicated `sip-control` thread
 *    registered via `Endpoint.libRegisterThread("sip-control")`.
 *  - Blocking DNS lookups run off `sip-control` on a dedicated `sip-dns` executor so slow
 *    or broken DNS never stalls call control (`hangup`, `answer`, `makeCall`).
 *  - Strong references to [Endpoint], [LogWriter], [Account], [ToneGenerator] and active [Call]
 *    instances are held explicitly; `delete()` is ALWAYS called on `sip-control` and NEVER from
 *    inside a PJSIP callback or JVM finalizer.
 *  - Custom C++ SIP security filter (stateless 403 / silent foreign ACK drop / 405 on MESSAGE /
 *    Allow stripping / full SIP header names) is installed BEFORE transports are created.
 *  - MVP codecs only: PCMA (255), PCMU (250), G722 (245); all others priority 0.
 *  - No TLS, no SRTP, no STUN, no video, no text (`textCount = 0`).
 *  - Default audio mode ([Stage1AudioMode.GSM_BRIDGE]) binds each call to a persistent native
 *    `GsmAudioPort` (8 kHz or 16 kHz) locked for the lifetime of the call across hold/re-INVITE;
 *    diagnostic modes (`TONE`, `LOOPBACK`, `SILENCE`) remain available via config.
 */
class PjSipEngine(
  private val dnsResolver: (String) -> List<String> = { defaultResolveServerIps(it) },
  private val allowedIpsSink: (List<String>) -> Unit = { PjSipNativeBridge.updateAllowedServerIps(it) },
  private val dnsResolveTimeoutMs: Long = DNS_RESOLVE_TIMEOUT_MS,
  private val dnsRetryDelayMs: Long = DNS_RETRY_DELAY_MS
) : SipEngine {

  private val controlLock = Any()
  private var controlShutdown = false
  private val controlExecutor: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "sip-control").apply { isDaemon = true }
    }

  private val dnsLock = Any()
  private var dnsShutdown = false
  private val dnsExecutor: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "sip-dns").apply { isDaemon = true }
    }

  private val started = AtomicBoolean(false)
  private val stopping = AtomicBoolean(false)

  @Volatile
  private var backoff = RegistrationBackoffPolicy()
  private val nextDialogGeneration = AtomicLong()

  @Volatile
  override var listener: SipEngine.Listener? = null

  @Volatile
  private var registeredFlag: Boolean = false

  @Volatile
  private var activeConfig: SipConfig? = null

  private val dnsStateLock = Any()

  @Volatile
  private var serverDnsResolved: Boolean = false

  @Volatile
  private var lastAllowedServerIps: List<String> = emptyList()

  override val isRegistered: Boolean get() = registeredFlag
  override val username: String get() = activeConfig?.username.orEmpty()
  override val serverDomain: String get() = activeConfig?.server.orEmpty()

  // Strong references owned by sip-control thread; toneGenerator is @Volatile for worker reads.
  private var endpoint: Endpoint? = null
  private var logWriter: GatewayLogWriter? = null
  private var account: GatewayAccount? = null

  @Volatile
  private var toneGenerator: ToneGenerator? = null
  private val activeCalls = ConcurrentHashMap<Int, GatewayCall>()

  @Volatile
  private var pendingRegRetry: ScheduledFuture<*>? = null

  @Volatile
  private var pendingIpChange: ScheduledFuture<*>? = null

  @Volatile
  private var pendingDnsRetry: ScheduledFuture<*>? = null

  @Volatile
  private var pendingIpChangeLocalIp: String = ""

  private fun executeOnControl(action: () -> Unit): Boolean = synchronized(controlLock) {
    if (controlShutdown || stopping.get()) return false
    try {
      controlExecutor.execute(action)
      true
    } catch (_: RejectedExecutionException) {
      false
    }
  }

  private fun <T> submitOnControl(task: Callable<T>): Future<T>? = synchronized(controlLock) {
    if (controlShutdown || stopping.get()) return null
    try {
      controlExecutor.submit(task)
    } catch (_: RejectedExecutionException) {
      null
    }
  }

  private fun scheduleOnControl(delayMs: Long, action: () -> Unit): ScheduledFuture<*>? =
    synchronized(controlLock) {
      if (controlShutdown || stopping.get()) return null
      try {
        controlExecutor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
      } catch (_: RejectedExecutionException) {
        null
      }
    }

  private fun executeOnDns(action: () -> Unit): Boolean = synchronized(dnsLock) {
    if (dnsShutdown || stopping.get()) return false
    try {
      dnsExecutor.execute(action)
      true
    } catch (_: RejectedExecutionException) {
      false
    }
  }

  private fun <T> submitOnDns(task: Callable<T>): Future<T>? = synchronized(dnsLock) {
    if (dnsShutdown || stopping.get()) return null
    try {
      dnsExecutor.submit(task)
    } catch (_: RejectedExecutionException) {
      null
    }
  }

  private fun scheduleOnDns(delayMs: Long, action: () -> Unit): ScheduledFuture<*>? =
    synchronized(dnsLock) {
      if (dnsShutdown || stopping.get()) return null
      try {
        dnsExecutor.schedule(action, delayMs, TimeUnit.MILLISECONDS)
      } catch (_: RejectedExecutionException) {
        null
      }
    }

  override fun start(config: SipConfig) {
    val validation = SipConfigValidator.validate(config)
    if (validation is SipConfigValidator.Result.Invalid) {
      val msg = "Invalid SIP configuration: ${validation.summary}"
      Log.e(TAG, msg)
      listener?.onLog("ERROR: $msg")
      listener?.onFatalError(msg)
      throw IllegalArgumentException(msg)
    }
    val valid = validation as SipConfigValidator.Result.Valid
    for (warn in valid.warnings) {
      Log.w(TAG, warn)
      listener?.onLog("WARN: $warn")
    }

    val normalized = valid.normalized
    activeConfig = normalized
    backoff = RegistrationBackoffPolicy(
      initialDelayMs = normalized.regBackoffInitialSec * 1000L,
      maxDelayMs = normalized.regBackoffMaxSec * 1000L
    )
    stopping.set(false)

    val future = submitOnControl(Callable<Unit> {
      startOnControlThread(normalized)
    }) ?: throw IllegalStateException("PjSipEngine control executor already shut down")
    try {
      future.get(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      val cause = e.cause ?: e
      val msg = "PJSIP startup failed: ${cause.message ?: cause.javaClass.simpleName}"
      Log.e(TAG, msg, cause)
      listener?.onLog("ERROR: $msg")
      listener?.onFatalError(msg)
      throw RuntimeException(msg, cause)
    }
  }

  override fun stop() {
    if (!stopping.compareAndSet(false, true)) return
    pendingRegRetry?.cancel(false)
    pendingRegRetry = null
    pendingIpChange?.cancel(false)
    pendingIpChange = null
    pendingDnsRetry?.cancel(false)
    pendingDnsRetry = null

    synchronized(dnsLock) {
      dnsShutdown = true
      dnsExecutor.shutdownNow()
    }

    val stopFuture = synchronized(controlLock) {
      if (controlShutdown) {
        null
      } else {
        controlShutdown = true
        try {
          controlExecutor.submit { stopOnControlThread() }
        } catch (_: RejectedExecutionException) {
          null
        }
      }
    }
    try {
      stopFuture?.get(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      Log.w(TAG, "Error during PJSIP stop: ${e.message}")
    } finally {
      started.set(false)
      registeredFlag = false
      synchronized(controlLock) {
        controlShutdown = true
        controlExecutor.shutdown()
      }
    }
  }

  override fun retryRegistrationNow() {
    if (!started.get() || stopping.get()) return
    pendingRegRetry?.cancel(false)
    pendingRegRetry = null
    backoff.reset()
    activeConfig?.server?.let { refreshAllowedServerIpsAsync(it, "manual-retry") }
    executeOnControl {
      ensureThreadRegistered()
      val acc = account ?: return@executeOnControl
      try {
        emitLog("Manual registration retry triggered")
        acc.setRegistration(true)
      } catch (e: Exception) {
        Log.w(TAG, "setRegistration(true) failed: ${e.message}")
        scheduleRegistrationRetryLocked()
      }
    }
  }

  override fun handleIpChange(newLocalIp: String) {
    if (!started.get() || stopping.get()) return
    val normalizedIp = SipConfigValidator.normalizeLocalIp(newLocalIp)
    if (normalizedIp.isNotEmpty()) {
      pendingIpChangeLocalIp = normalizedIp
    }
    pendingIpChange?.cancel(false)
    // Coalesce bursty Android ConnectivityManager callbacks (1.5 s debounce).
    pendingIpChange = scheduleOnControl(IP_CHANGE_DEBOUNCE_MS) {
      if (!started.get() || stopping.get()) return@scheduleOnControl
      ensureThreadRegistered()
      val ep = endpoint ?: return@scheduleOnControl
      val cfg = activeConfig ?: return@scheduleOnControl
      try {
        val nextLocalIp = pendingIpChangeLocalIp
        val updatedCfg = if (nextLocalIp.isNotEmpty() && nextLocalIp != cfg.localIp) {
          val next = cfg.copy(localIp = nextLocalIp)
          activeConfig = next
          try {
            account?.modify(buildAccountConfig(next))
          } catch (e: Exception) {
            Log.w(TAG, "Account.modify for new localIp=$nextLocalIp failed: ${e.message}")
          }
          next
        } else {
          cfg
        }
        // Kick off non-blocking DNS refresh on sip-dns so sip-control never stalls on network flaps.
        refreshAllowedServerIpsAsync(updatedCfg.server, "ip-change")
        val cachedIps = lastAllowedServerIps
        emitLog(
          "Network IP change -> PJSIP handleIpChange " +
            "(localIp=${updatedCfg.localIp.ifEmpty { "auto" }}, " +
            "cached server IPs=${cachedIps.joinToString().ifEmpty { "<pending-dns>" }})"
        )
        val param = IpChangeParam()
        param.restartListener = true
        ep.handleIpChange(param)
        backoff.reset()
      } catch (e: Exception) {
        Log.w(TAG, "handleIpChange failed: ${e.message}")
        emitLog("WARN: handleIpChange failed: ${e.message}")
      }
    }
  }

  override fun makeCall(targetNumber: String, callerNumber: String?): SipCallHandle? {
    if (!started.get() || stopping.get()) return null
    val attempt = CancelableCallAttempt<SipCallHandle>()
    var future: Future<SipCallHandle?>? = null
    return try {
      future = submitOnControl(Callable<SipCallHandle?> {
        if (attempt.isAbandoned() || stopping.get() || !started.get()) return@Callable null
        ensureThreadRegistered()
        val acc = account ?: return@Callable null
        val cfg = activeConfig ?: return@Callable null

        val generation = nextDialogGeneration.incrementAndGet()
        val call = GatewayCall(acc, PJSUA_INVALID_ID, generation)
        val prm = CallOpParam(true)
        prm.opt.audioCount = 1L
        prm.opt.videoCount = 0L
        prm.opt.textCount = 0L

        // RFC 3325 P-Asserted-Identity (never P-Preferred-Identity); From stays gateway account.
        val paiHeader = SipHeader()
        paiHeader.hName = "P-Asserted-Identity"
        paiHeader.hValue = SipHeaderParser.buildPAssertedIdentityValue(callerNumber, cfg.server)
        val headers = SipHeaderVector()
        headers.add(paiHeader)
        prm.txOption.headers = headers

        val dstUri = SipHeaderParser.buildTargetSipUri(targetNumber, cfg.server, cfg.port)
        if (attempt.isAbandoned() || stopping.get()) {
          safeDeleteCall(call)
          return@Callable null
        }
        emitLog("Outgoing SIP INVITE -> $dstUri (PAI=${paiHeader.hValue})")
        try {
          call.makeCall(dstUri, prm)
        } catch (e: Exception) {
          safeDeleteCall(call)
          throw e
        }

        val callId = call.id
        call.boundCallId = callId
        val handle = SipCallHandle(callId = callId, generation = generation)
        if (!attempt.tryComplete(handle) || stopping.get()) {
          // Caller timed out while INVITE was being sent: hang up immediately and suppress
          // listener callbacks while waiting for PJSIP DISCONNECTED cleanup.
          call.abandoned = true
          activeCalls[callId] = call
          emitLog("WARN: makeCall timed out in flight (callId=$callId) — hanging up abandoned SIP dialog")
          try {
            call.hangup(CallOpParam(false))
          } catch (e: Exception) {
            Log.w(TAG, "Hangup of abandoned callId=$callId failed: ${e.message}")
            if (activeCalls.remove(callId, call)) {
              safeDeleteCall(call)
            }
          }
          return@Callable null
        }

        activeCalls[callId] = call
        handle
      }) ?: return null
      future.get(OP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      future?.cancel(false)
      val completedHandle = attempt.markAbandoned()
      if (completedHandle != null) {
        emitLog("WARN: makeCall completed after timeout (callId=${completedHandle.callId}) — hanging up")
        postCallOp(completedHandle, "abandonAfterTimeout") { call ->
          call.abandoned = true
          call.disconnectCallAudio()
          call.hangup(CallOpParam(false))
        }
      }
      Log.e(TAG, "makeCall failed: ${e.message}", e)
      emitLog("ERROR: makeCall failed: ${e.message}")
      null
    }
  }

  override fun sendRinging(handle: SipCallHandle) {
    postCallOp(handle, "sendRinging") { call ->
      val prm = CallOpParam(false)
      prm.statusCode = pjsip_status_code.PJSIP_SC_RINGING
      call.answer(prm)
    }
  }

  override fun answer(handle: SipCallHandle) {
    postCallOp(handle, "answer") { call ->
      val prm = CallOpParam(true)
      prm.statusCode = pjsip_status_code.PJSIP_SC_OK
      prm.opt.audioCount = 1L
      prm.opt.videoCount = 0L
      prm.opt.textCount = 0L
      call.answer(prm)
    }
  }

  override fun reject(handle: SipCallHandle, statusCode: Int, reason: String) {
    postCallOp(handle, "reject($statusCode)") { call ->
      val prm = CallOpParam(false)
      prm.statusCode = statusCode
      if (reason.isNotEmpty()) {
        prm.reason = reason
      }
      call.hangup(prm)
    }
  }

  override fun hangup(handle: SipCallHandle, statusCode: Int, reason: String) {
    postCallOp(handle, "hangup($statusCode)") { call ->
      val prm = CallOpParam(false)
      if (statusCode > 0) {
        prm.statusCode = statusCode
      }
      if (reason.isNotEmpty()) {
        prm.reason = reason
      }
      call.hangup(prm)
    }
  }

  override fun getCallStreamStats(handle: SipCallHandle): SipStreamStats? {
    if (!started.get() || stopping.get()) return null
    val future = submitOnControl(Callable<SipStreamStats?> {
      ensureThreadRegistered()
      val call = activeCalls[handle.callId] ?: return@Callable null
      if (call.generation != handle.generation) return@Callable null
      val medIdx = call.currentActiveMediaIdx()
      if (medIdx < 0) return@Callable null
      val stat = call.getStreamStat(medIdx.toLong())
      try {
        val rx = stat.rtcp?.rxStat
        val tx = stat.rtcp?.txStat
        val jb = stat.jbuf
        SipStreamStats(
          rxPackets = rx?.pkt ?: 0L,
          txPackets = tx?.pkt ?: 0L,
          rxLoss = rx?.loss ?: 0L,
          jitterMeanMs = (rx?.jitterUsec?.mean ?: 0) / 1000,
          jbSizeFrames = (jb?.size ?: 0L).toInt(),
          jbAvgDelayMs = (jb?.avgDelayMsec ?: 0L).toInt()
        )
      } finally {
        try {
          stat.delete()
        } catch (_: Exception) {
        }
      }
    }) ?: return null
    return try {
      future.get(STAT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
      null
    }
  }

  // ── Control-thread lifecycle ────────────────────────────────────────

  private fun startOnControlThread(cfg: SipConfig) {
    val nativeInfo = PjSipNativeBridge.loadAndVerify()
    emitLog("Native library verified: $nativeInfo")

    val ep = GatewayEndpoint()
    ep.libCreate()
    endpoint = ep

    val epCfg = EpConfig()
    epCfg.uaConfig.maxCalls = 4L
    epCfg.uaConfig.threadCnt = 1L
    epCfg.uaConfig.userAgent = "gsm2sip-pjsip/2.18"
    epCfg.uaConfig.mwiUnsolicitedEnabled = false

    val writer = GatewayLogWriter()
    logWriter = writer
    epCfg.logConfig.level = PJSIP_LOG_LEVEL
    epCfg.logConfig.consoleLevel = PJSIP_CONSOLE_LEVEL
    epCfg.logConfig.writer = writer
    epCfg.logConfig.decor = (epCfg.logConfig.decor.toInt() and
      (pj_log_decoration.PJ_LOG_HAS_CR or pj_log_decoration.PJ_LOG_HAS_NEWLINE).inv()).toLong()

    epCfg.medConfig.clockRate = 16000L
    epCfg.medConfig.sndClockRate = 16000L
    epCfg.medConfig.audioFramePtime = 20L
    epCfg.medConfig.noVad = true
    epCfg.medConfig.ecTailLen = 0L
    epCfg.medConfig.sndAutoCloseTime = -1

    // Endpoint::libDestroy releases LogConfig::writer, including on init failure.
    writer.swigReleaseOwnership()
    ep.libInit(epCfg)
    ensureThreadRegistered()

    // Install C++ pre-transaction SIP filter BEFORE creating transports so zero
    // unfiltered packets can ever reach the transaction layer.
    val (serverIps, resolved) = resolveServerIpsBounded(cfg.server)
    synchronized(dnsStateLock) {
      serverDnsResolved = resolved
      lastAllowedServerIps = serverIps
    }
    val filterRc = PjSipNativeBridge.installSipFilter(serverIps)
    if (filterRc != 0) {
      throw IllegalStateException("installSipFilter failed with status $filterRc")
    }
    if (resolved) {
      emitLog("SIP filter installed (allowed server IPs: ${serverIps.joinToString()})")
    } else {
      emitLog(
        "WARN: DNS resolution for ${cfg.server} failed/timed out at startup — " +
          "SIP filter installed with empty allowlist until DNS recovers"
      )
      scheduleDnsRetry(cfg.server)
    }

    val udpCfg = TransportConfig()
    udpCfg.port = cfg.localPort.toLong()
    if (cfg.localIp.isNotEmpty()) {
      udpCfg.publicAddress = cfg.localIp
    }
    ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_UDP, udpCfg)

    val tcpCfg = TransportConfig()
    tcpCfg.port = cfg.localPort.toLong()
    if (cfg.localIp.isNotEmpty()) {
      tcpCfg.publicAddress = cfg.localIp
    }
    ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TCP, tcpCfg)

    ep.libStart()
    ep.audDevManager().setNullDev()

    configureCodecPriorities(ep)

    val portRc = PjSipNativeBridge.createAudioPorts(targetFrames = 2, maxFrames = 6)
    if (portRc != 0) {
      throw IllegalStateException("nativeCreateAudioPorts failed with status $portRc")
    }

    // Optional 440 Hz tone generator (only allocated in diagnostic TONE mode).
    if (cfg.stage1AudioMode == Stage1AudioMode.TONE) {
      val tg = ToneGenerator()
      toneGenerator = tg
      tg.createToneGenerator(16000L, 1L)
      val td = ToneDesc()
      td.freq1 = 440.toShort()
      td.freq2 = 0.toShort()
      td.on_msec = 1000.toShort()
      td.off_msec = 0.toShort()
      td.volume = 3000.toShort()
      val tones = ToneDescVector()
      tones.add(td)
      tg.play(tones, true)
    }

    val accCfg = buildAccountConfig(cfg)
    val acc = GatewayAccount()
    account = acc
    started.set(true)
    acc.create(accCfg)
    emitLog(
      "PJSIP 2.18 started: localIp=${cfg.localIp.ifEmpty { "auto" }} localPort=${cfg.localPort} (UDP+TCP), " +
        "server=${cfg.server}:${cfg.port}, audioMode=${cfg.stage1AudioMode}"
    )
  }

  private fun stopOnControlThread() {
    val ep = endpoint ?: return
    ensureThreadRegistered()

    for ((_, call) in activeCalls) {
      try {
        call.disconnectCallAudio()
      } catch (_: Exception) {
      }
      try {
        call.hangup(CallOpParam(false))
      } catch (_: Exception) {
      }
      safeDeleteCall(call)
    }
    activeCalls.clear()

    val tg = toneGenerator
    toneGenerator = null
    if (tg != null) {
      try {
        tg.delete()
      } catch (_: Exception) {
      }
    }

    try {
      PjSipNativeBridge.destroyAudioPorts()
    } catch (_: Exception) {
    }

    account?.let { acc ->
      try {
        acc.setRegistration(false)
      } catch (_: Exception) {
      }
      try {
        acc.delete()
      } catch (_: Exception) {
      }
    }
    account = null

    try {
      PjSipNativeBridge.uninstallSipFilter()
    } catch (_: Exception) {
    }

    try {
      ep.libDestroy()
    } catch (e: Exception) {
      Log.w(TAG, "libDestroy exception: ${e.message}")
    }
    try {
      ep.delete()
    } catch (_: Exception) {
    }
    endpoint = null

    logWriter = null
    synchronized(dnsStateLock) {
      serverDnsResolved = false
      lastAllowedServerIps = emptyList()
    }
  }

  private fun buildAccountConfig(cfg: SipConfig): AccountConfig {
    val accCfg = AccountConfig()
    val serverAuthority = if (cfg.port == 5060) cfg.server else "${cfg.server}:${cfg.port}"
    accCfg.idUri = "sip:${cfg.username}@${cfg.server}"

    accCfg.regConfig.registrarUri = "sip:$serverAuthority"
    accCfg.regConfig.registerOnAdd = true
    accCfg.regConfig.timeoutSec = cfg.registrationExpiresSec.toLong()
    // Disable PJSIP's flat built-in retry timer; our RegistrationBackoffPolicy drives retries.
    accCfg.regConfig.retryIntervalSec = 0L
    accCfg.regConfig.firstRetryIntervalSec = 0L

    accCfg.sipConfig.authCreds.add(
      AuthCredInfo("digest", "*", cfg.username, 0, cfg.password)
    )
    // Do NOT auto-200 SIP MESSAGE (C++ filter replies 405 Method Not Allowed).
    accCfg.sipConfig.autoRespondSipMessage = false

    accCfg.natConfig.iceEnabled = false
    accCfg.natConfig.udpKaIntervalSec = 0L
    accCfg.natConfig.sipStunUse = pjsua_stun_use.PJSUA_STUN_USE_DISABLED
    accCfg.natConfig.mediaStunUse = pjsua_stun_use.PJSUA_STUN_USE_DISABLED

    // RFC 4028 Session Timers + RFC 3264 hold semantics (explicit to prevent silent drift).
    accCfg.callConfig.holdType = pjsua_call_hold_type.PJSUA_CALL_HOLD_TYPE_RFC3264
    accCfg.callConfig.prackUse = pjsua_100rel_use.PJSUA_100REL_NOT_USED
    accCfg.callConfig.timerUse = pjsua_sip_timer_use.PJSUA_SIP_TIMER_OPTIONAL
    accCfg.callConfig.timerMinSESec = SESSION_TIMER_MIN_SE_SEC
    accCfg.callConfig.timerSessExpiresSec = SESSION_TIMER_EXPIRES_SEC

    accCfg.mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_DISABLED
    accCfg.mediaConfig.transportConfig.port = cfg.rtpPortStart.toLong()
    accCfg.mediaConfig.transportConfig.portRange = cfg.rtpPortRange.toLong()
    if (cfg.localIp.isNotEmpty()) {
      accCfg.mediaConfig.transportConfig.publicAddress = cfg.localIp
    }

    return accCfg
  }

  private fun configureCodecPriorities(ep: Endpoint) {
    val codecs = ep.codecEnum2()
    for (i in 0 until codecs.size) {
      val id = codecs[i].codecId
      val prio: Short = when (id) {
        "PCMA/8000/1" -> 255.toShort()
        "PCMU/8000/1" -> 250.toShort()
        "G722/16000/1" -> 245.toShort()
        else -> 0.toShort()
      }
      ep.codecSetPriority(id, prio)
    }
    emitLog("Codecs configured: PCMA(255), PCMU(250), G722(245); all others disabled")
  }

  /**
   * Resolves [server] to numeric IP strings without ever falling back to inserting a raw
   * hostname into [SipFilterPolicy] (PJSIP `rdata->pkt_info.src_name` is always numeric).
   * IP literals short-circuit without invoking DNS.
   */
  internal fun resolveServerIpsSync(server: String): Pair<List<String>, Boolean> {
    val trimmed = server.trim()
    if (trimmed.isEmpty()) return emptyList<String>() to false
    if (isIpLiteral(trimmed)) {
      return listOf(stripBracketsAndScope(trimmed)) to true
    }
    val out = LinkedHashSet<String>()
    try {
      for (rawIp in dnsResolver(trimmed)) {
        val candidate = stripBracketsAndScope(rawIp)
        if (isIpLiteral(candidate)) {
          out.add(candidate)
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "DNS resolution for $trimmed failed: ${e.message}")
    }
    return if (out.isNotEmpty()) out.toList() to true else emptyList<String>() to false
  }

  /**
   * Bounded startup DNS resolution executed on `sip-dns` so startup never hangs on broken DNS.
   */
  internal fun resolveServerIpsBounded(server: String): Pair<List<String>, Boolean> {
    val trimmed = server.trim()
    if (trimmed.isEmpty()) return emptyList<String>() to false
    if (isIpLiteral(trimmed)) {
      return listOf(stripBracketsAndScope(trimmed)) to true
    }
    val future = submitOnDns(Callable { resolveServerIpsSync(trimmed) })
      ?: return emptyList<String>() to false
    return try {
      future.get(dnsResolveTimeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
      future.cancel(true)
      Log.w(TAG, "DNS resolution for $trimmed timed out after ${dnsResolveTimeoutMs}ms")
      emptyList<String>() to false
    } catch (e: Exception) {
      Log.w(TAG, "DNS resolution for $trimmed failed: ${e.message}")
      emptyList<String>() to false
    }
  }

  private fun applyResolvedServerIps(ips: List<String>, reason: String) {
    val changed: Boolean
    val recovered: Boolean
    synchronized(dnsStateLock) {
      recovered = !serverDnsResolved
      changed = recovered || lastAllowedServerIps != ips
      serverDnsResolved = true
      lastAllowedServerIps = ips
    }
    pendingDnsRetry?.cancel(false)
    pendingDnsRetry = null
    if (changed) {
      allowedIpsSink(ips)
      val tag = if (reason.isNotEmpty()) " ($reason)" else ""
      emitLog(
        if (recovered) {
          "SIP filter allowed server IPs updated after DNS recovery$tag: ${ips.joinToString()}"
        } else {
          "SIP filter allowed server IPs updated$tag: ${ips.joinToString()}"
        }
      )
    }
  }

  private fun scheduleDnsRetry(server: String) {
    if (stopping.get() || server.isBlank() || isIpLiteral(server.trim())) return
    pendingDnsRetry?.cancel(false)
    pendingDnsRetry = scheduleOnDns(dnsRetryDelayMs) {
      if (stopping.get()) return@scheduleOnDns
      refreshAllowedServerIpsOnDnsThread(server, "dns-retry")
    }
  }

  private fun refreshAllowedServerIpsOnDnsThread(server: String, reason: String) {
    if (stopping.get()) return
    val (ips, resolved) = resolveServerIpsSync(server)
    if (stopping.get()) return
    if (resolved && ips.isNotEmpty()) {
      applyResolvedServerIps(ips, reason)
    } else {
      Log.w(TAG, "DNS refresh for $server failed ($reason) — keeping previous SIP filter allowlist")
      scheduleDnsRetry(server)
    }
  }

  /**
   * Schedules a non-blocking SIP filter IP refresh on `sip-dns` so `sip-control` never blocks
   * on `InetAddress.getAllByName`. Safe to invoke from any thread.
   */
  internal fun refreshAllowedServerIpsAsync(server: String, reason: String = ""): Boolean {
    val trimmed = server.trim()
    if (trimmed.isEmpty() || stopping.get()) return false
    if (isIpLiteral(trimmed)) {
      applyResolvedServerIps(listOf(stripBracketsAndScope(trimmed)), reason)
      return true
    }
    return executeOnDns {
      refreshAllowedServerIpsOnDnsThread(trimmed, reason)
    }
  }

  internal fun runOnControlForTesting(action: () -> Unit): Boolean = executeOnControl(action)

  private fun ensureThreadRegistered() {
    val ep = endpoint ?: return
    if (!ep.libIsThreadRegistered()) {
      ep.libRegisterThread("sip-control")
    }
  }

  private fun postCallOp(handle: SipCallHandle, opName: String, block: (GatewayCall) -> Unit) {
    if (!started.get() || stopping.get()) return
    executeOnControl {
      ensureThreadRegistered()
      val call = activeCalls[handle.callId]
      if (call == null || call.generation != handle.generation) {
        Log.d(TAG, "$opName ignored — call ${handle.callId} (gen ${handle.generation}) not active")
        return@executeOnControl
      }
      try {
        block(call)
      } catch (e: Exception) {
        Log.w(TAG, "$opName failed for call ${handle.callId}: ${e.message}")
      }
    }
  }

  private fun scheduleRegistrationRetryLocked() {
    if (stopping.get() || !started.get()) return
    pendingRegRetry?.cancel(false)
    val delayMs = backoff.nextDelayMs()
    emitLog("Scheduling registration retry #${backoff.attempts()} in ${delayMs / 1000}s")
    pendingRegRetry = scheduleOnControl(delayMs) {
      if (stopping.get() || !started.get()) return@scheduleOnControl
      ensureThreadRegistered()
      activeConfig?.server?.let { refreshAllowedServerIpsAsync(it, "reg-retry") }
      val acc = account ?: return@scheduleOnControl
      try {
        acc.setRegistration(true)
      } catch (e: Exception) {
        Log.w(TAG, "Scheduled registration retry failed: ${e.message}")
        scheduleRegistrationRetryLocked()
      }
    }
  }

  private fun safeDeleteCall(call: GatewayCall) {
    try {
      call.delete()
    } catch (e: Exception) {
      Log.w(TAG, "call.delete() warning: ${e.message}")
    }
  }

  private fun emitLog(msg: String) {
    Log.i(TAG, msg)
    listener?.onLog(msg)
  }

  // ── PJSUA2 Director subclasses ──────────────────────────────────────

  private inner class GatewayLogWriter : LogWriter() {
    override fun write(entry: LogEntry) {
      val msg = entry.msg?.trim() ?: return
      if (msg.isEmpty()) return
      if (isSipWireTrace(msg)) {
        GatewayLog.sipTrace(PJ_LOG_TAG, msg)
        return
      }
      when {
        entry.level <= 1 -> GatewayLog.e(PJ_LOG_TAG, msg)
        entry.level == 2 -> GatewayLog.w(PJ_LOG_TAG, msg)
        entry.level == 3 -> GatewayLog.i(PJ_LOG_TAG, msg)
        else -> GatewayLog.d(PJ_LOG_TAG, msg)
      }
    }
  }

  private inner class GatewayAccount : Account() {
    override fun onRegState(prm: OnRegStateParam) {
      val code = prm.code
      val reason = prm.reason ?: ""
      val exp = prm.expiration.toInt()
      val ok = code in 200..299 && exp > 0
      registeredFlag = ok

      if (ok) {
        pendingRegRetry?.cancel(false)
        pendingRegRetry = null
        backoff.reset()
        emitLog("SIP REGISTERED ($code $reason, expires=${exp}s)")
        // Refresh allowed server IPs asynchronously on every successful registration/re-registration
        // so both initial DNS failures and later DNS failover / round-robin IP rotations are picked up
        // without blocking sip-control.
        val server = activeConfig?.server
        if (!server.isNullOrBlank()) {
          refreshAllowedServerIpsAsync(server, "reg-ok")
        }
      } else {
        emitLog("SIP registration state: $code $reason (expires=${exp}s)")
        executeOnControl { scheduleRegistrationRetryLocked() }
      }

      listener?.onRegistrationChanged(
        SipRegistrationState(
          registered = ok,
          statusCode = code,
          reason = reason,
          expirationSec = exp
        )
      )
    }

    override fun onIncomingCall(prm: OnIncomingCallParam) {
      val callId = prm.callId
      val gen = nextDialogGeneration.incrementAndGet()
      val call = GatewayCall(this, callId, gen)
      call.boundCallId = callId
      activeCalls[callId] = call

      val rawMsg = prm.rdata?.wholeMsg ?: ""
      val srcAddr = prm.rdata?.srcAddress ?: ""
      val parsed = SipHeaderParser.parseIncomingInvite(rawMsg, username)

      val invite = SipIncomingInvite(
        handle = SipCallHandle(callId = callId, generation = gen),
        rawSipMessage = rawMsg,
        sourceAddress = srcAddr,
        destinationNumber = parsed.destinationNumber,
        outboundCallerId = parsed.outboundCallerId,
        isMmiCode = parsed.isMmiCode
      )
      val dstLabel = when {
        parsed.isMmiCode -> "<mmi-forbidden>"
        parsed.destinationNumber != null -> parsed.destinationNumber
        else -> "<missing>"
      }
      emitLog(
        "Incoming SIP INVITE callId=$callId from=$srcAddr " +
          "dst=$dstLabel cid=${parsed.outboundCallerId ?: "<none>"}"
      )
      listener?.onIncomingCall(invite)
    }
  }

  private inner class GatewayEndpoint : Endpoint() {
    override fun onAudioMediaOpCompleted(prm: OnAudioMediaOpCompletedParam) {
      if (stopping.get()) return
      if (prm.opType != pjmedia_conf_op_type.PJMEDIA_CONF_OP_CONNECT_PORTS) return
      val ci = prm.opParam?.connectInfo ?: return
      val srcSlot = ci.mediaId.toInt()
      val dstSlot = ci.targetMediaId.toInt()
      val status = prm.status
      for ((_, call) in activeCalls) {
        if (call.onConfConnectCompleted(srcSlot, dstSlot, status)) {
          break
        }
      }
    }
  }

  private enum class AudioConnectOutcome {
    CONNECTED_NOW,
    PENDING_ASYNC,
    FAILED
  }

  private inner class GatewayCall(
    acc: Account,
    callId: Int,
    val generation: Long
  ) : Call(acc, callId) {

    @Volatile
    var boundCallId: Int = callId

    @Volatile
    var abandoned: Boolean = false

    private val audioLock = Any()
    private var connectedSlot: Int = -1
    private var boundPortRate: Int = 0
    private var activeMediaIdx: Int = -1
    private var connectedMedia: AudioMedia? = null
    private val connectTracker = BidirectionalConfConnectTracker()

    fun currentActiveMediaIdx(): Int = synchronized(audioLock) { activeMediaIdx }

    override fun onCallState(prm: OnCallStateParam) {
      val ci: CallInfo = try {
        info
      } catch (e: Exception) {
        Log.w(TAG, "onCallState getInfo failed: ${e.message}")
        return
      }

      val id = if (ci.id >= 0) ci.id else boundCallId
      val handle = SipCallHandle(callId = id, generation = generation)
      val statusCode = ci.lastStatusCode
      val reason = ci.lastReason ?: ""

      if (!abandoned) {
        val progress = when (ci.state) {
          pjsip_inv_state.PJSIP_INV_STATE_CALLING -> SipCallProgressState.CALLING
          pjsip_inv_state.PJSIP_INV_STATE_EARLY -> SipCallProgressState.EARLY
          pjsip_inv_state.PJSIP_INV_STATE_CONNECTING -> SipCallProgressState.CONNECTING
          pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED -> SipCallProgressState.CONFIRMED
          pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED -> SipCallProgressState.DISCONNECTED
          else -> null
        }

        if (progress != null) {
          listener?.onCallProgress(handle, progress, statusCode, reason)
        }
      }

      if (ci.state == pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED) {
        if (!abandoned) {
          listener?.onCallEnded(SipCallEndInfo(handle, statusCode, reason))
        }
        // NEVER delete this Call synchronously inside onCallState; post to sip-control.
        executeOnControl {
          ensureThreadRegistered()
          if (activeCalls.remove(id, this@GatewayCall)) {
            disconnectCallAudio()
          }
          safeDeleteCall(this@GatewayCall)
        }
      }
    }

    override fun onCallMediaState(prm: OnCallMediaStateParam) {
      if (abandoned) return
      val ci: CallInfo = try {
        info
      } catch (e: Exception) {
        Log.w(TAG, "onCallMediaState getInfo failed: ${e.message}")
        return
      }

      val id = if (ci.id >= 0) ci.id else boundCallId
      val handle = SipCallHandle(callId = id, generation = generation)
      val mediaVec = ci.media
      var audioHandled = false
      var audioConnectError: String? = null

      for (i in 0 until mediaVec.size) {
        val cmi = mediaVec[i]
        if (cmi.type != pjmedia_type.PJMEDIA_TYPE_AUDIO) continue

        val isRemoteHold = cmi.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_REMOTE_HOLD
        if (cmi.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE || isRemoteHold) {
          try {
            val am = getAudioMedia(i)
            val slot = am.portId
            val si = getStreamInfo(i.toLong())
            val codecName = si.codecName ?: "unknown"
            val clockRate = si.codecClockRate.toInt().let { if (it > 0) it else 8000 }

            val (outcome, reportedRate) = connectCallAudio(am, slot, i, codecName, clockRate, isRemoteHold)
            when (outcome) {
              AudioConnectOutcome.CONNECTED_NOW -> {
                audioHandled = true
                val stateLabel = if (isRemoteHold) "REMOTE_HOLD" else "ACTIVE"
                emitLog("Media $stateLabel callId=$id slot=$slot codec=$codecName/${clockRate}Hz portRate=${reportedRate}Hz")
                listener?.onCallMediaActive(handle, slot, codecName, reportedRate, onHold = isRemoteHold)
              }

              AudioConnectOutcome.PENDING_ASYNC -> {
                // Media readiness will be published once onAudioMediaOpCompleted confirms
                // BOTH conference directions succeeded.
                audioHandled = true
              }

              AudioConnectOutcome.FAILED -> {
                val detail = "Media connect failed callId=$id slot=$slot codec=$codecName/${clockRate}Hz"
                emitLog("ERROR: $detail")
                audioConnectError = detail
              }
            }
            break
          } catch (e: Exception) {
            val detail = "Failed connecting audio media idx=$i: ${e.message}"
            Log.w(TAG, detail)
            audioConnectError = detail
          }
        }
      }

      if (!audioHandled) {
        disconnectCallAudio()
        val connectError = audioConnectError
        if (connectError != null) {
          listener?.onCallMediaConnectFailed(handle, connectError)
        } else {
          listener?.onCallMediaInactive(handle)
        }
      }
    }

    fun onConfConnectCompleted(srcSlot: Int, dstSlot: Int, status: Int): Boolean {
      val result: Pair<BidirectionalConfConnectTracker.StepResult, BidirectionalConfConnectTracker.Pending?>
      val id: Int
      synchronized(audioLock) {
        result = connectTracker.onConnectCompleted(srcSlot, dstSlot, status)
        id = boundCallId
        if (result.first == BidirectionalConfConnectTracker.StepResult.READY) {
          val pending = result.second
          if (pending != null) {
            connectedSlot = pending.callSlot
            activeMediaIdx = pending.mediaIdx
          }
        } else if (result.first == BidirectionalConfConnectTracker.StepResult.FAILED) {
          connectedSlot = -1
          activeMediaIdx = -1
        }
      }

      val (step, pending) = result
      when (step) {
        BidirectionalConfConnectTracker.StepResult.IGNORED -> return false
        BidirectionalConfConnectTracker.StepResult.PENDING -> return true
        BidirectionalConfConnectTracker.StepResult.READY -> {
          if (pending != null && !abandoned && !stopping.get()) {
            val handle = SipCallHandle(callId = id, generation = generation)
            val stateLabel = if (pending.isRemoteHold) "REMOTE_HOLD" else "ACTIVE"
            emitLog(
              "Media $stateLabel callId=$id slot=${pending.callSlot} " +
                "codec=${pending.codecName}/${pending.clockRateHz}Hz portRate=${pending.reportedRateHz}Hz"
            )
            listener?.onCallMediaActive(
              handle,
              pending.callSlot,
              pending.codecName,
              pending.reportedRateHz,
              onHold = pending.isRemoteHold
            )
          }
          return true
        }

        BidirectionalConfConnectTracker.StepResult.FAILED -> {
          if (pending != null) {
            emitLog(
              "ERROR: Conference connect failed callId=$id ($srcSlot->$dstSlot status=$status) — rolling back slot=${pending.callSlot}"
            )
            // Roll back any remaining half-duplex direction off the media thread.
            executeOnControl {
              ensureThreadRegistered()
              try {
                PjSipNativeBridge.disconnectAudioPortFromCall(pending.reportedRateHz, pending.callSlot)
              } catch (_: Exception) {
              }
            }
            if (!abandoned && !stopping.get()) {
              listener?.onCallMediaConnectFailed(
                SipCallHandle(callId = id, generation = generation),
                "PJMEDIA conference connect failed ($srcSlot->$dstSlot status=$status)"
              )
            }
          }
          return true
        }
      }
    }

    override fun onDtmfEvent(prm: OnDtmfEventParam) {
      if (abandoned) return
      val digitStr = prm.digit ?: return
      if (digitStr.isEmpty()) return
      val id = boundCallId
      val flags = prm.flags
      val isRfc4733 = prm.method == pjsua_dtmf_method.PJSUA_DTMF_METHOD_RFC2833
      val isUpdate = (flags and PJMEDIA_STREAM_DTMF_IS_UPDATE) != 0L
      val isEnd = (flags and PJMEDIA_STREAM_DTMF_IS_END) != 0L

      listener?.onDtmfReceived(
        SipDtmfEvent(
          handle = SipCallHandle(callId = id, generation = generation),
          digit = digitStr[0],
          timestampMs = prm.timestamp,
          durationMs = prm.duration.toInt(),
          isUpdate = isUpdate,
          isEnd = isEnd,
          isRfc4733 = isRfc4733
        )
      )
    }

    override fun onCallTransferRequest(prm: OnCallTransferRequestParam) {
      // Explicitly decline REFER with 603 Decline (per TZ & migration plan).
      emitLog("Declining incoming REFER -> ${prm.dstUri} with 603 Decline")
      prm.statusCode = pjsip_status_code.PJSIP_SC_DECLINE
      prm.newCall = null
    }

    override fun onCallReplaceRequest(prm: OnCallReplaceRequestParam) {
      // Explicitly decline INVITE with Replaces using 603 Decline.
      emitLog("Declining incoming Replaces request with 603 Decline")
      prm.statusCode = pjsip_status_code.PJSIP_SC_DECLINE
      prm.reason = "Decline"
    }

    override fun onCallRxOffer(prm: OnCallRxOfferParam) {
      // Enforce audio-only SDP (no m=video, no m=text) on incoming re-INVITE / UPDATE offers;
      // PJSUA's pjsua_call_setting_default() otherwise defaults txt_cnt = 1.
      prm.opt?.let { opt ->
        opt.audioCount = 1L
        opt.videoCount = 0L
        opt.textCount = 0L
      }
      emitLog("Incoming SDP offer (re-INVITE/UPDATE) callId=$boundCallId -> audio=1 video=0 text=0")
    }

    override fun onCallRxReinvite(prm: OnCallRxReinviteParam) {
      prm.opt?.let { opt ->
        opt.audioCount = 1L
        opt.videoCount = 0L
        opt.textCount = 0L
      }
      emitLog("Incoming re-INVITE callId=$boundCallId -> audio=1 video=0 text=0")
    }

    override fun onCallTxOffer(prm: OnCallTxOfferParam) {
      prm.opt?.let { opt ->
        opt.audioCount = 1L
        opt.videoCount = 0L
        opt.textCount = 0L
      }
    }

    private fun connectCallAudio(
      am: AudioMedia,
      slot: Int,
      mediaIdx: Int,
      codecName: String,
      clockRateHz: Int,
      isRemoteHold: Boolean
    ): Pair<AudioConnectOutcome, Int> {
      synchronized(audioLock) {
        val normalizedRate = if (clockRateHz == 8000) 8000 else 16000
        if (stopping.get()) {
          try {
            am.delete()
          } catch (_: Exception) {
          }
          return AudioConnectOutcome.FAILED to (if (boundPortRate > 0) boundPortRate else normalizedRate)
        }
        val mode = activeConfig?.stage1AudioMode ?: Stage1AudioMode.GSM_BRIDGE

        when (mode) {
          Stage1AudioMode.GSM_BRIDGE,
          Stage1AudioMode.SILENCE -> {
            try {
              am.delete()
            } catch (_: Exception) {
            }
            if (boundPortRate == 0) {
              // Lock the GsmAudioPort rate on the first active media event for this call.
              // Hold/resume/re-INVITE/codec changes keep this port rate and let PJMEDIA resample.
              boundPortRate = normalizedRate
              PjSipNativeBridge.resetAudioSession(boundPortRate, generation.toInt(), true)
            }
            if (connectedSlot == slot && !connectTracker.hasPending()) {
              activeMediaIdx = mediaIdx
              return AudioConnectOutcome.CONNECTED_NOW to boundPortRate
            }
            if (connectTracker.updateIfSameSlot(slot, mediaIdx, codecName, clockRateHz, isRemoteHold)) {
              return AudioConnectOutcome.PENDING_ASYNC to boundPortRate
            }

            // Disconnect any previous confirmed or in-flight slot before connecting the new slot.
            disconnectCallAudioLocked()

            val portId = PjSipNativeBridge.getAudioPortId(boundPortRate)
            if (portId < 0 || slot < 0) {
              Log.e(TAG, "Invalid conference port IDs: portId=$portId callSlot=$slot rate=$boundPortRate")
              return AudioConnectOutcome.FAILED to boundPortRate
            }

            // Register pending state BEFORE enqueuing so an immediate conference tick matches it.
            connectTracker.begin(
              portId = portId,
              callSlot = slot,
              mediaIdx = mediaIdx,
              codecName = codecName,
              clockRateHz = clockRateHz,
              reportedRateHz = boundPortRate,
              isRemoteHold = isRemoteHold
            )
            val rc = PjSipNativeBridge.connectAudioPortToCall(boundPortRate, slot)
            if (rc != BidirectionalConfConnectTracker.PJ_SUCCESS) {
              connectTracker.clear()
              Log.e(TAG, "connectAudioPortToCall(rate=$boundPortRate, slot=$slot) failed with status=$rc")
              return AudioConnectOutcome.FAILED to boundPortRate
            }
            return AudioConnectOutcome.PENDING_ASYNC to boundPortRate
          }

          Stage1AudioMode.TONE -> {
            disconnectCallAudioLocked()
            val tg = toneGenerator
            if (tg == null) {
              try {
                am.delete()
              } catch (_: Exception) {
              }
              return AudioConnectOutcome.FAILED to normalizedRate
            }
            tg.startTransmit(am)
            connectedSlot = slot
            activeMediaIdx = mediaIdx
            boundPortRate = normalizedRate
            connectedMedia = am
            return AudioConnectOutcome.CONNECTED_NOW to normalizedRate
          }

          Stage1AudioMode.LOOPBACK -> {
            disconnectCallAudioLocked()
            am.startTransmit(am)
            connectedSlot = slot
            activeMediaIdx = mediaIdx
            boundPortRate = normalizedRate
            connectedMedia = am
            return AudioConnectOutcome.CONNECTED_NOW to normalizedRate
          }
        }
      }
    }

    fun disconnectCallAudio() {
      synchronized(audioLock) {
        disconnectCallAudioLocked()
      }
    }

    private fun disconnectCallAudioLocked() {
      val pending = connectTracker.clear()
      val slot = connectedSlot
      val media = connectedMedia
      if (slot < 0 && pending == null && media == null) {
        activeMediaIdx = -1
        return
      }
      connectedSlot = -1
      activeMediaIdx = -1
      connectedMedia = null
      val mode = activeConfig?.stage1AudioMode ?: Stage1AudioMode.GSM_BRIDGE
      when (mode) {
        Stage1AudioMode.TONE -> {
          if (media != null && !stopping.get()) {
            try {
              toneGenerator?.stopTransmit(media)
            } catch (_: Exception) {
            }
          }
        }

        Stage1AudioMode.LOOPBACK -> {
          if (media != null && !stopping.get()) {
            try {
              media.stopTransmit(media)
            } catch (_: Exception) {
            }
          }
        }

        Stage1AudioMode.GSM_BRIDGE,
        Stage1AudioMode.SILENCE -> {
          if (slot >= 0 && boundPortRate > 0) {
            try {
              PjSipNativeBridge.disconnectAudioPortFromCall(boundPortRate, slot)
            } catch (_: Exception) {
            }
          }
          if (pending != null && pending.callSlot != slot && pending.reportedRateHz > 0) {
            try {
              PjSipNativeBridge.disconnectAudioPortFromCall(pending.reportedRateHz, pending.callSlot)
            } catch (_: Exception) {
            }
          }
        }
      }
      if (media != null) {
        try {
          media.delete()
        } catch (_: Exception) {
        }
      }
    }
  }

  companion object {
    private const val TAG = "PjSipEngine"
    private const val PJ_LOG_TAG = "PJSIP"
    private const val PJSUA_INVALID_ID = -1
    private const val START_TIMEOUT_MS = 15_000L
    private const val STOP_TIMEOUT_MS = 8_000L
    private const val OP_TIMEOUT_MS = 5_000L
    private const val STAT_TIMEOUT_MS = 250L
    private const val IP_CHANGE_DEBOUNCE_MS = 1_500L
    private const val DNS_RESOLVE_TIMEOUT_MS = 3_000L
    private const val DNS_RETRY_DELAY_MS = 15_000L
    private const val SESSION_TIMER_MIN_SE_SEC = 90L
    private const val SESSION_TIMER_EXPIRES_SEC = 1800L

    // Both level and consoleLevel MUST be >= 4 so PJSIP 2.18 pjsua_core.c::log_writer
    // delivers PJ_LOG(4, ...) SIP RX/TX wire dumps to GatewayLogWriter (R4-05).
    // GatewayLogWriter routes wire traces exclusively to GatewayLog.sipTrace(...) which
    // suppresses both logcat and file output when logging.sip_trace=false and redacts
    // them via LogRedactor when logging.sip_trace=true.
    internal const val PJSIP_LOG_LEVEL = 4L
    internal const val PJSIP_CONSOLE_LEVEL = 4L

    internal fun isSipWireTrace(msg: String): Boolean =
      msg.contains("SIP/2.0") ||
        msg.contains("--begin msg--") ||
        (msg.contains("TX ") && msg.contains(" bytes ")) ||
        (msg.contains("RX ") && msg.contains(" bytes "))

    internal fun stripBracketsAndScope(raw: String): String {
      var s = raw.trim()
      if (s.length >= 2 && s.first() == '[' && s.last() == ']') {
        s = s.substring(1, s.length - 1).trim()
      }
      val pct = s.indexOf('%')
      if (pct >= 0) {
        s = s.substring(0, pct).trim()
      }
      return s
    }

    internal fun isIpLiteral(raw: String): Boolean {
      val s = stripBracketsAndScope(raw)
      if (s.isEmpty()) return false
      if (s.contains(':')) {
        val colonCount = s.count { it == ':' }
        if (colonCount < 2) return false
        return s.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' || ch == ':' || ch == '.' }
      }
      val parts = s.split('.')
      if (parts.size != 4) return false
      return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } && (part.toIntOrNull() ?: -1) in 0..255
      }
    }

    private fun defaultResolveServerIps(server: String): List<String> {
      val out = LinkedHashSet<String>()
      for (addr in InetAddress.getAllByName(server)) {
        val host = addr.hostAddress ?: continue
        val cleaned = stripBracketsAndScope(host)
        if (cleaned.isNotEmpty()) {
          out.add(cleaned)
        }
      }
      return out.toList()
    }

    // From PJPROJECT 2.18 pjmedia/include/pjmedia/stream.h (not re-exported in SWIG symbols.i).
    private const val PJMEDIA_STREAM_DTMF_IS_UPDATE: Long = 1L shl 0
    private const val PJMEDIA_STREAM_DTMF_IS_END: Long = 1L shl 1
  }
}
