package com.callagent.gateway.gsm

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.callagent.gateway.DeviceProfile
import com.callagent.gateway.RootShell
import com.callagent.gateway.service.DeviceSilenceHelper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * GSM call manager: answers/makes/hangs up GSM calls, tracks state.
 *
 * Calls are controlled through the InCallService (GsmCallService).
 * Audio routing uses device-specific mixer controls via [DeviceProfile].
 *
 * SIP→GSM: AudioTrack (USAGE_MEDIA / deep-buffer) → incall_music →
 * HAL injects STREAM_MUSIC digitally into voice TX (uplink).
 *
 * GSM→SIP: VOICE_CALL capture provides digital uplink+downlink audio.
 *
 * ALL tinymix commands are batched into a single su call to minimise
 * JVM spawning on low-end devices.
 */
object GsmCallManager {

    private const val TAG = "GsmCallManager"


    @Volatile private var cachedProfile: DeviceProfile? = null
    @Volatile private var activeProfileKey: String = "auto"

    /** Active device profile — initialized on first use (or via [setProfileOverride]). */
    val profile: DeviceProfile
        get() = cachedProfile ?: synchronized(this) {
            cachedProfile ?: DeviceProfile.forName(activeProfileKey).also { cachedProfile = it }
        }

    /** Override audio device profile from INI `[audio].profile` ("auto" restores auto-detect). */
    fun setProfileOverride(key: String) {
        val normalized = key.trim().lowercase().ifEmpty { "auto" }
        synchronized(this) {
            if (normalized != activeProfileKey || cachedProfile == null) {
                activeProfileKey = normalized
                cachedProfile = DeviceProfile.forName(normalized)
            }
        }
    }

    // Current active GSM call
    @Volatile var activeCall: Call? = null; private set
    @Volatile var activeCallState: Int = Call.STATE_NEW; private set

    /**
     * Why the last GSM call ended.
     *
     * Read at STATE_DISCONNECTED and kept, because the bridge tears down
     * afterwards and the Call object may be invalidated by then — and the
     * cause is what decides the SIP status the server is told.
     */
    @Volatile var lastDisconnectCause: DisconnectCause? = null
        private set
    @Volatile var inCallService: InCallService? = null; private set

    @Volatile var listener: Listener? = null

    /** Optional callback for routing important audio diagnostics to the
     *  app log viewer (Settings tab).  Set by GatewayService. */
    @Volatile var logCallback: ((String) -> Unit)? = null

    /** Log to both Android logcat AND the app log viewer. */
    private fun appLog(msg: String) {
        Log.i(TAG, msg)
        logCallback?.invoke(msg)
    }

    /**
     * Key presses from the SIP side, played on the GSM call.
     *
     * Call.playDtmfTone()/stopDtmfTone() go through Telecom to the telephony
     * stack, which signals them the right way for the bearer: RFC 4733 events
     * on VoLTE/VoWiFi, START/STOP DTMF to the modem on a circuit-switched
     * call.  Either way the IVR receives a clean digit, which in-band tones
     * squeezed through AMR do not reliably give it.
     */
    val dtmfRelay = com.callagent.gateway.rtp.DtmfRelay(
        sink = object : com.callagent.gateway.rtp.DtmfSink {
            override fun start(digit: Char) {
                val call = activeCall ?: throw IllegalStateException("no GSM call")
                if (activeCallState != Call.STATE_ACTIVE) {
                    throw IllegalStateException("GSM call not active (state=$activeCallState)")
                }
                call.playDtmfTone(digit)
            }
            override fun stop() {
                activeCall?.stopDtmfTone()
            }
        },
        log = { appLog(it) }
    )

    interface Listener {
        /** Incoming GSM call ringing — caller number provided */
        fun onIncomingGsmCall(call: Call, number: String)
        /** GSM call connected (active) */
        fun onGsmCallActive(call: Call)
        /** GSM call state changed */
        fun onGsmCallStateChanged(call: Call, state: Int)
        /** GSM call ended */
        fun onGsmCallEnded(call: Call)
    }

    // ── InCallService callbacks ─────────────────────────

    fun onCallAdded(call: Call, service: InCallService) {
        inCallService = service
        // Keep the handset completely silent from the very first Telecom callback
        // (covers incoming ringtones, call-waiting beeps, ringback/busy tones during DIALING).
        silenceHandsetAudio(service, service = service, muteTelecom = true)
        val number = call.details?.handle?.schemeSpecificPart ?: "unknown"
        val existing = activeCall
        val hasLiveCall = existing != null && existing !== call && activeCallState != Call.STATE_DISCONNECTED
        if (hasLiveCall) {
            Log.i(TAG, "Secondary GSM call added while primary call is active (state=${call.state}, number=$number)")
            if (call.state == Call.STATE_RINGING) {
                val l = listener
                if (l != null) {
                    l.onIncomingGsmCall(call, number)
                } else {
                    rejectCall(call)
                }
            }
            return
        }

        activeCall = call
        activeCallState = call.state
        lastDisconnectCause = null
        // Release the previous call's object; the dedupe only needs to span
        // one call's own disconnect.
        endedCall = null

        when (call.state) {
            Call.STATE_RINGING -> {
                Log.i(TAG, "Incoming GSM call from $number")
                listener?.onIncomingGsmCall(call, number)
            }
            Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                Log.i(TAG, "Outgoing GSM call to $number")
                listener?.onGsmCallStateChanged(call, call.state)
            }
            Call.STATE_ACTIVE -> {
                Log.i(TAG, "GSM call active: $number")
                configureAudioBridge()
                listener?.onGsmCallActive(call)
            }
        }
    }

    /**
     * Re-assert handset stream muting whenever Telecom switches audio route
     * (e.g. EARPIECE -> SPEAKER), because Android AudioPolicyService keeps
     * independent stream volume/mute states per output device.
     */
    fun onCallAudioStateChanged(audioState: CallAudioState, service: InCallService) {
        inCallService = service
        if (activeCall == null) return
        if (profile.silenceLocalAudio && !monitoring) {
            silenceHandsetAudio(service, service = service, muteTelecom = !audioState.isMuted)
        }
    }

    private fun silenceHandsetAudio(
        context: Context?,
        service: InCallService? = inCallService,
        muteTelecom: Boolean = false
    ) {
        val silenceVoice = profile.silenceLocalAudio && !monitoring
        if (muteTelecom && silenceVoice) {
            try {
                service?.setMuted(true)
            } catch (e: Exception) {
                Log.w(TAG, "Telecom setMuted failed: ${e.message}")
            }
        }
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        DeviceSilenceHelper.silenceAudioStreams(
            am = am,
            silenceVoiceCall = silenceVoice,
            log = { msg -> Log.w(TAG, msg) }
        )
    }

    /** The call already reported as ended, so it is reported exactly once.
     *
     *  A disconnect arrives twice: once as a STATE_DISCONNECTED callback and
     *  again as onCallRemoved.  Both used to fire onGsmCallEnded, so the
     *  orchestrator tore the bridge down twice for one call — harmless only
     *  because tearDown happens to be state-guarded, which is not a property
     *  worth depending on. */
    @Volatile private var endedCall: Call? = null

    /**
     * The caller as the SIP side should see it: (number, display name).  A
     * withheld / unknown / payphone caller has no usable number; it is sent
     * as "anonymous" with a name instead of the literal word "unknown", which
     * softphones showed and offered to call back.
     */
    fun callerOf(call: Call?): Pair<String, String> {
        val d = call?.details
        val number = d?.handle?.schemeSpecificPart.orEmpty()
        return when {
            d?.handlePresentation == android.telecom.TelecomManager.PRESENTATION_RESTRICTED -> "anonymous" to "Withheld"
            d?.handlePresentation == android.telecom.TelecomManager.PRESENTATION_PAYPHONE -> "anonymous" to "Payphone"
            number.isBlank() || d?.handlePresentation == android.telecom.TelecomManager.PRESENTATION_UNKNOWN ->
                "anonymous" to "Unknown"
            else -> number to number
        }
    }



    private fun notifyCallEnded(call: Call) {
        if (endedCall === call) return
        endedCall = call
        listener?.onGsmCallEnded(call)
    }

    /**
     * Telecom has unbound the InCallService.
     *
     * [inCallService] is a static reference to a Service — a full Context —
     * and nothing ever cleared it, so every unbind/rebind cycle (dialer role
     * change, service restart) left the previous instance pinned for the life
     * of the process.
     */
    fun onServiceUnbound(service: InCallService) {
        if (inCallService === service) {
            inCallService = null
            Log.i(TAG, "InCallService unbound")
        }
    }

    fun onCallRemoved(call: Call) {
        val current = activeCall
        if (current != null && current !== call) {
            Log.i(TAG, "Ignoring removal of secondary GSM call while primary call is active")
            return
        }
        Log.i(TAG, "GSM call removed")
        if (current === call) {
            activeCall = null
            activeCallState = Call.STATE_DISCONNECTED
        }
        restoreAudio()
        notifyCallEnded(call)
    }

    fun onCallStateChanged(call: Call, state: Int) {
        val current = activeCall
        if (current != null && current !== call) {
            if (state == Call.STATE_RINGING) {
                val number = call.details?.handle?.schemeSpecificPart ?: "unknown"
                Log.i(TAG, "Secondary GSM call ringing: $number (via state change)")
                val l = listener
                if (l != null) {
                    l.onIncomingGsmCall(call, number)
                } else {
                    rejectCall(call)
                }
            } else {
                Log.d(TAG, "Ignoring state=$state for secondary GSM call while primary call is active")
            }
            return
        }
        activeCallState = state

        when (state) {
            Call.STATE_RINGING -> {
                silenceHandsetAudio(inCallService, service = inCallService, muteTelecom = true)
                // Handle calls that arrive as STATE_NEW in onCallAdded and
                // transition to RINGING via the callback.  Without this,
                // the orchestrator never learns about the incoming call.
                val number = call.details?.handle?.schemeSpecificPart ?: "unknown"
                Log.i(TAG, "GSM call ringing: $number (via state change)")
                listener?.onIncomingGsmCall(call, number)
            }
            Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                silenceHandsetAudio(inCallService, service = inCallService, muteTelecom = true)
            }
            Call.STATE_ACTIVE -> {
                Log.i(TAG, "GSM call active")
                configureAudioBridge()
                listener?.onGsmCallActive(call)
            }
            Call.STATE_DISCONNECTING -> {
                // Keep speaker muted so Telecom's disconnect/busy tones stay silent.
                silenceHandsetAudio(inCallService, service = inCallService, muteTelecom = false)
            }
            Call.STATE_DISCONNECTED -> {
                silenceHandsetAudio(inCallService, service = inCallService, muteTelecom = false)
                lastDisconnectCause = try {
                    call.details?.disconnectCause
                } catch (e: Exception) {
                    Log.w(TAG, "Disconnect cause unavailable: ${e.message}")
                    null
                }
                Log.i(TAG, "GSM call disconnected (cause=${lastDisconnectCause?.code})")
                notifyCallEnded(call)
                if (activeCall == call) {
                    activeCall = null
                }
            }
        }
        listener?.onGsmCallStateChanged(call, state)
    }

    // ── Call control ────────────────────────────────────

    /** Answer a ringing GSM call */
    fun answerCall(call: Call? = activeCall) {
        call?.let {
            Log.i(TAG, "Answering GSM call")
            it.answer(it.details.videoState)
            if (profile.answerRetry) retryAnswerWhileRinging(it, 1)
        }
    }

    // On the Ulefone Metal the modem accepts ATA ~1.6 s after the call
    // appears, so a short interval keeps the answer close to that.
    private const val ANSWER_RETRY_DELAY_MS = 250L
    private const val ANSWER_RETRY_MAX = 20

    /**
     * Ask again while the call is still ringing (profiles with
     * [DeviceProfile.answerRetry] only).
     *
     * The SIP side can answer before the modem is ready for it: the Ulefone
     * Metal (MediaTek) sends its first RING ~1.6 s after the incoming-call
     * notification and an ATA before that returns `+CME ERROR: 604`.  The
     * call then just keeps ringing for the caller; the gateway used to ask
     * once and never again.
     *
     * A retry sent after the modem has already accepted the answer, but before
     * Telecom reports ACTIVE, makes one more ATA that the modem rejects (604) —
     * harmless, and it stops as soon as the call is no longer ringing.
     */
    private fun retryAnswerWhileRinging(call: Call, attempt: Int) {
        if (attempt > ANSWER_RETRY_MAX) return
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                if (call.state == Call.STATE_RINGING) {
                    Log.i(TAG, "GSM call still ringing — answering again ($attempt/$ANSWER_RETRY_MAX)")
                    call.answer(call.details.videoState)
                    retryAnswerWhileRinging(call, attempt + 1)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Answer retry failed: ${e.message}")
            }
        }, ANSWER_RETRY_DELAY_MS)
    }

    /** Reject a ringing GSM call */
    fun rejectCall(call: Call? = activeCall) {
        call?.let {
            Log.i(TAG, "Rejecting GSM call")
            it.reject(false, "")
        }
    }

    /** Hang up active GSM call */
    fun hangupCall(call: Call? = activeCall) {
        call?.let {
            Log.i(TAG, "Hanging up GSM call")
            it.disconnect()
        }
    }

    /** Place outgoing GSM call via the SIM */
    /**
     * Place an outgoing GSM call.
     *
     * Uses TelecomManager.placeCall rather than startActivity(ACTION_CALL).
     * The gateway dials from a foreground service with no visible Activity,
     * and Android 15+ blocks background activity launches, so the intent form
     * never reaches Telecom at all — it is dropped with BAL_BLOCK and the call
     * simply never happens.  placeCall is a binder call into Telecom, needs no
     * Activity, and we hold CALL_PHONE (plus CALL_PRIVILEGED as a priv-app);
     * as the default dialer, Telecom hands the call back to our InCallService.
     *
     * The ACTION_CALL path is kept as a fallback for the case where Telecom
     * refuses the direct call — it still works whenever an Activity is up.
     */
    /**
     * True for dial strings that are MMI/USSD codes rather than phone numbers
     * — anything containing '*' or '#', e.g. *132# (balance) or *#06# (IMEI).
     *
     * These must never reach placeCall: Telecom rejects them with
     * "Connection is null, DIALED_MMI", and on this build that took
     * TelephonyConnectionService down with it.
     */
    fun isMmiCode(dialString: String): Boolean {
        val s = dialString.trim()
        return s.isNotEmpty() && (s.contains('*') || s.contains('#'))
    }

    /**
     * Run an MMI/USSD code and report the network's answer via [onResult].
     *
     * USSD codes (those ending in '#') go through sendUssdRequest, which hands
     * the reply back to us so it can be logged — useful on a headless gateway
     * where nobody is watching for a system dialog.  Anything else (IMEI
     * lookups, call-forwarding shortcuts) goes to Telecom's own MMI handling.
     */
    @SuppressLint("MissingPermission")
    fun sendMmi(context: Context, dialString: String, onResult: (String) -> Unit) {
        val code = dialString.trim()
        if (code.endsWith("#")) {
            try {
                val telephony =
                    context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                telephony.sendUssdRequest(
                    code,
                    object : TelephonyManager.UssdResponseCallback() {
                        override fun onReceiveUssdResponse(
                            tm: TelephonyManager, request: String, response: CharSequence
                        ) {
                            Log.i(TAG, "USSD $request → $response")
                            onResult(response.toString())
                        }

                        override fun onReceiveUssdResponseFailed(
                            tm: TelephonyManager, request: String, failureCode: Int
                        ) {
                            Log.w(TAG, "USSD $request failed (code $failureCode)")
                            onResult("USSD $request failed (code $failureCode)")
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
                return
            } catch (e: Exception) {
                Log.w(TAG, "sendUssdRequest failed (${e.message}) — falling back to Telecom")
            }
        }
        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val handled = telecom.handleMmi(code)
            onResult(if (handled) "MMI $code sent" else "MMI $code not recognised")
        } catch (e: Exception) {
            onResult("MMI $code failed: ${e.message}")
        }
    }

    /**
     * Explicit configured SIM phone numbers (used by INI-driven pjsip flavor so
     * outbound SIM selection never falls back to legacy SharedPreferences).
     */
    data class SimNumberLookup(
        val fallbackOwnNumber: String = "",
        val slotNumbers: Map<Int, String> = emptyMap()
    ) {
        fun numberForSlot(slot: Int): String? =
            slotNumbers[slot]?.trim()?.ifEmpty { null }
    }

    /** Active INI SIM numbers when running in INI mode; null uses legacy SharedPreferences. */
    @Volatile var configuredSimNumbers: SimNumberLookup? = null

    /**
     * [headless]: the call comes from SIP, with nobody at the screen to answer
     * Telecom's "which SIM?" — so it must name its SIM or be refused.  The
     * in-app dialler passes false and lets a dual-SIM phone ask.
     */
    @SuppressLint("MissingPermission")
    fun makeCall(
        context: Context,
        destination: String,
        outboundCid: String? = null,
        headless: Boolean = false,
        simNumberLookup: SimNumberLookup? = null,
    ): Boolean {
        if (isMmiCode(destination)) {
            Log.e(TAG, "Refusing to placeCall for MMI/USSD dial string: $destination")
            return false
        }
        // Pre-silence handset streams before Telecom dials so ringback/busy/DTMF tones never leak.
        silenceHandsetAudio(context, service = inCallService, muteTelecom = false)
        Log.i(TAG, "Making GSM call to $destination (outbound CID=${outboundCid ?: "none"})")
        val uri = Uri.fromParts("tel", destination, null)
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        // One SIM: it is the only way out, so the caller ID has nothing to
        // choose between.  Requiring it to match anyway refused every
        // outbound call from a server that sends an extension or an account
        // name as the caller ID — which was the README's own example.  The
        // match is only needed where a wrong guess would dial from the wrong
        // number: on a dual-SIM phone.
        val sims = simPhoneAccounts(context, telecom)
        val account = when {
            sims.size == 1 -> sims.single().also {
                if (outboundCid != null && findPhoneAccountForCid(context, telecom, outboundCid, simNumberLookup) == null) {
                    Log.i(TAG, "Outbound CID $outboundCid matches no SIM; single SIM, dialling on it anyway")
                }
            }
            outboundCid != null -> findPhoneAccountForCid(context, telecom, outboundCid, simNumberLookup)
            else -> null
        }
        if (account == null && (headless || outboundCid != null)) {
            Log.e(TAG, "Outbound CID ${outboundCid ?: "none"} selects no unique SIM among ${sims.size}; refusing to dial")
            return false
        }
        try {
            val extras = Bundle()
            if (account != null) {
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
                Log.i(TAG, "Dialling on SIM phone account ${account.id}")
            }
            telecom.placeCall(uri, extras)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "placeCall failed (${e.message}) — falling back to ACTION_CALL")
        }
        // An ACTION_CALL intent cannot reliably carry the selected account
        // from a background service.  Refuse rather than dial on the wrong
        // SIM — unless there is only one SIM to dial on.
        if (account != null && sims.size != 1) return false
        try {
            context.startActivity(
                Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return true
        } catch (e: Exception) {
            Log.e(TAG, "ACTION_CALL fallback failed: ${e.message}")
            return false
        }
    }

    /**
     * The subscription a telephony PhoneAccount belongs to, or
     * INVALID_SUBSCRIPTION_ID.
     *
     * TelephonyManager.getSubscriptionId(PhoneAccountHandle) only exists from
     * Android 11.  Below that the call throws NoSuchMethodError, an Error that
     * `catch (e: Exception)` lets through, and the gateway crashed on every
     * incoming call on the S4 Mini (Android 9).  There the account id is the
     * SIM's ICCID (PstnPhoneAccountHandle), so match it against the active
     * subscriptions; some builds use the subId itself as the id.
     */
    @SuppressLint("MissingPermission", "NewApi")
    fun subscriptionIdOf(context: Context, account: PhoneAccountHandle): Int {
        val invalid = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                context.getSystemService(TelephonyManager::class.java).getSubscriptionId(account)
            } else {
                val subs = context.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList.orEmpty()
                val id = account.id.orEmpty().trimEnd('F', 'f')
                subs.firstOrNull { sub ->
                    val icc = sub.iccId.orEmpty().trimEnd('F', 'f')
                    icc.isNotEmpty() && id.isNotEmpty() && (icc.startsWith(id) || id.startsWith(icc))
                }?.subscriptionId
                    ?: id.toIntOrNull()?.takeIf { n -> subs.any { it.subscriptionId == n } }
                    ?: subs.singleOrNull()?.subscriptionId
                    ?: invalid
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Could not resolve subscription for phone account: ${e.message}")
            invalid
        }
    }

    /** The call-capable accounts that belong to an active SIM. */
    @SuppressLint("MissingPermission")
    private fun simPhoneAccounts(context: Context, telecom: TelecomManager): List<PhoneAccountHandle> {
        return try {
            telecom.callCapablePhoneAccounts.filter {
                subscriptionIdOf(context, it) != SubscriptionManager.INVALID_SUBSCRIPTION_ID
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not enumerate SIM phone accounts: ${e.message}")
            emptyList()
        }
    }

    /**
     * Resolve an outbound caller ID to the PhoneAccount belonging to that SIM.
     * The configured own_number_slot_N values are deliberately used instead
     * of the number reported by the SIM: carriers often leave line1Number
     * blank or expose it in a different format.
     */
    @SuppressLint("MissingPermission")
    private fun findPhoneAccountForCid(
        context: Context,
        telecom: TelecomManager,
        outboundCid: String,
        simNumberLookup: SimNumberLookup? = null
    ): PhoneAccountHandle? {
        val lookup = simNumberLookup ?: configuredSimNumbers
        val prefs = if (lookup == null) {
            context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
        } else {
            null
        }
        val configuredFallback = if (lookup != null) {
            lookup.fallbackOwnNumber.trim()
        } else {
            prefs?.getString("own_number", "")?.trim().orEmpty()
        }
        val accounts = try {
            telecom.callCapablePhoneAccounts
        } catch (e: Exception) {
            Log.w(TAG, "Could not enumerate phone accounts: ${e.message}")
            return null
        }

        val sm = context.getSystemService(SubscriptionManager::class.java)
        val tm = context.getSystemService(TelephonyManager::class.java)
        val fallbackCountryIso = try {
            tm?.simCountryIso?.trim()?.uppercase()?.ifEmpty { null }
                ?: tm?.networkCountryIso?.trim()?.uppercase()?.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
        // The legacy own_number value was assigned to the lowest active slot
        // when the per-SIM fields were introduced.  Do not apply it to every
        // account on a dual-SIM phone, or an unset slot could steal the match.
        val lowestActiveSlot = try {
            sm.activeSubscriptionInfoList
                ?.map { it.simSlotIndex }
                ?.filter { it >= 0 }
                ?.minOrNull()
        } catch (_: Exception) {
            null
        }
        val matches = mutableListOf<PhoneAccountHandle>()
        for (account in accounts) {
            val subId = subscriptionIdOf(context, account)
            if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) continue

            val subInfo = try {
                sm.getActiveSubscriptionInfo(subId)
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve SIM slot for subscription $subId: ${e.message}")
                null
            }
            val slot = subInfo?.simSlotIndex ?: -1
            if (slot < 0) continue

            val simCountryIso = subInfo?.countryIso?.trim()?.uppercase()?.ifEmpty { null }
                ?: fallbackCountryIso

            val slotNumber = if (lookup != null) {
                lookup.numberForSlot(slot)
            } else {
                prefs?.getString("own_number_slot_$slot", "")
                    ?.trim()
                    ?.ifEmpty { null }
            }
            val configured = slotNumber ?: if (accounts.size == 1 || slot == lowestActiveSlot) {
                configuredFallback
            } else {
                ""
            }
            if (configured.isNotEmpty() && samePhoneNumber(outboundCid, configured, simCountryIso)) {
                Log.i(TAG, "Outbound CID $outboundCid matched SIM slot $slot (subscription $subId)")
                matches += account
            } else {
                Log.d(TAG, "SIM slot $slot candidate number=${configured.ifEmpty { "unset" }} did not match CID $outboundCid")
            }
        }
        if (matches.size != 1) {
            Log.w(TAG, "Outbound CID $outboundCid matched ${matches.size} SIM accounts; cannot select a unique SIM")
            return null
        }
        return matches.single()
    }

    /**
     * Compares an outbound SIP Caller ID with a SIM's configured number.
     *
     * Supports:
     *  - Exact digit match for both full numbers and short/extension CIDs (e.g. `1001`, `7378`).
     *  - Country-aware E.164 normalization via [PhoneNumberUtils.formatNumberToE164] plus
     *    deterministic national-prefix rules (RU/KZ `8XXXXXXXXXX` <-> `+7...`, US/CA `10d` <-> `+1...`)
     *    and international `00` prefix (`007...` <-> `+7...`).
     *  - Strictly rejects cross-country last-10 collisions (e.g. `+79001234567` vs `+19001234567`).
     */
    internal fun samePhoneNumber(first: String, second: String, countryIso: String? = null): Boolean {
        val aDigits = first.filter(Char::isDigit)
        val bDigits = second.filter(Char::isDigit)
        if (aDigits.isEmpty() || bDigits.isEmpty()) return false
        if (aDigits == bDigits) return true

        val iso = countryIso?.trim()?.uppercase()?.ifEmpty { null }
        val e164A = normalizeToE164(first, iso)
        val e164B = normalizeToE164(second, iso)
        if (e164A != null && e164B != null) {
            return e164A == e164B
        }

        // Legacy fallback when SIM country ISO is unavailable: allow US 10-digit <-> 11-digit `1`
        // only when the 10-digit side does not carry an explicit '+' country prefix.
        if (iso == null) {
            val aHasPlus = first.trim().startsWith('+')
            val bHasPlus = second.trim().startsWith('+')
            return (!bHasPlus && aDigits.length == 11 && aDigits.startsWith('1') && aDigits.drop(1) == bDigits) ||
                (!aHasPlus && bDigits.length == 11 && bDigits.startsWith('1') && bDigits.drop(1) == aDigits)
        }
        return false
    }

    private fun normalizeToE164(raw: String, countryIso: String?): String? {
        val trimmed = raw.trim()
        val digits = trimmed.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        if (trimmed.startsWith('+')) {
            return "+$digits"
        }
        if (trimmed.startsWith("00") && digits.length >= 9) {
            return "+${digits.drop(2)}"
        }
        if (countryIso != null) {
            val formatted = try {
                PhoneNumberUtils.formatNumberToE164(trimmed, countryIso)
            } catch (_: Throwable) {
                null
            }
            if (!formatted.isNullOrBlank() && formatted.startsWith('+')) {
                return formatted
            }
            when (countryIso) {
                "RU", "KZ" -> {
                    if (digits.length == 11 && digits.startsWith('8')) return "+7${digits.drop(1)}"
                    if (digits.length == 11 && digits.startsWith('7')) return "+$digits"
                    if (digits.length == 10) return "+7$digits"
                }
                "US", "CA" -> {
                    if (digits.length == 10) return "+1$digits"
                    if (digits.length == 11 && digits.startsWith('1')) return "+$digits"
                }
            }
        }
        return null
    }

    /** Music volume percent — from device profile. */
    /**
     * Manual trim on the agent's level into the GSM uplink, -3..+3, 0 being
     * the device profile's own value.
     *
     * It multiplies [DeviceProfile.playbackGain] rather than the music stream
     * volume, because the stream is not where the loudness lives: it clips
     * above about 14% on the devices that inject through incall_music, so
     * raising it buys distortion rather than level.  The digital gain applied
     * before the AudioTrack write is the one that carries.
     *
     * Steps are geometric so a step means the same thing on a profile that
     * starts at gain 1 and one that starts at 2.
     */
    @Volatile var agentVolumeStep: Int = 0

    private val AGENT_GAIN_FACTORS =
        doubleArrayOf(0.40, 0.55, 0.75, 1.0, 1.4, 2.0, 2.8)

    /** Multiplier the step asks for, 1.0 at step 0. */
    val agentGainFactor: Double
        get() = AGENT_GAIN_FACTORS[agentVolumeStep.coerceIn(-3, 3) + 3]

    val MUSIC_VOL_PERCENT: Int get() = profile.musicVolPercent

    /** Run mixer discovery once on first audio bridge setup. */
    @Volatile private var discoveryDone = false

    enum class MixerSetupWaitResult {
        COMPLETED,
        TIMED_OUT,
        FAILED,
        NOT_NEEDED
    }

    internal class MixerCommandSerializer(
        threadName: String = "GsmMixer"
    ) {
        private val generation = AtomicLong(0L)
        private val executor: ScheduledExecutorService =
            ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, threadName).apply { isDaemon = true }
            }.apply {
                setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
                removeOnCancelPolicy = true
            }
        private val stateLock = Any()
        private var pendingSetupFuture: ScheduledFuture<*>? = null
        private var pendingDelayedFuture: ScheduledFuture<*>? = null
        private var currentLatch: CountDownLatch? = null
        private var currentResult: MixerSetupWaitResult = MixerSetupWaitResult.NOT_NEEDED

        fun currentGeneration(): Long = generation.get()

        fun scheduleSetup(
            delayMs: Long,
            setupRequired: Boolean,
            setupAction: () -> Boolean,
            postVerify: (() -> Unit)? = null
        ): Long {
            val gen = generation.incrementAndGet()
            val latch = CountDownLatch(1)
            synchronized(stateLock) {
                pendingSetupFuture?.cancel(false)
                pendingDelayedFuture?.cancel(false)
                pendingDelayedFuture = null
                currentLatch?.countDown()
                currentLatch = latch
                currentResult = if (setupRequired) {
                    MixerSetupWaitResult.TIMED_OUT
                } else {
                    MixerSetupWaitResult.NOT_NEEDED
                }
            }
            val task = Runnable {
                var ok = false
                var stale = false
                try {
                    if (generation.get() != gen) {
                        stale = true
                        return@Runnable
                    }
                    ok = setupAction()
                } finally {
                    synchronized(stateLock) {
                        if (currentLatch === latch) {
                            currentResult = when {
                                stale -> MixerSetupWaitResult.NOT_NEEDED
                                !setupRequired -> MixerSetupWaitResult.NOT_NEEDED
                                ok -> MixerSetupWaitResult.COMPLETED
                                else -> MixerSetupWaitResult.FAILED
                            }
                        }
                    }
                    latch.countDown()
                }
                if (!stale && ok && postVerify != null && generation.get() == gen) {
                    postVerify()
                }
            }
            val future = executor.schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            synchronized(stateLock) {
                if (generation.get() == gen) {
                    pendingSetupFuture = future
                } else {
                    future.cancel(false)
                }
            }
            return gen
        }

        fun submitCallCommand(expectedGen: Long, action: () -> Unit) {
            executor.execute {
                if (generation.get() != expectedGen) return@execute
                action()
            }
        }

        fun scheduleDelayedCallCommand(expectedGen: Long, delayMs: Long, action: () -> Unit) {
            val future = executor.schedule({
                if (generation.get() != expectedGen) return@schedule
                action()
            }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            synchronized(stateLock) {
                if (generation.get() == expectedGen) {
                    pendingDelayedFuture?.cancel(false)
                    pendingDelayedFuture = future
                } else {
                    future.cancel(false)
                }
            }
        }

        fun scheduleRestore(restoreAction: () -> Unit): Long {
            val restoreGen = generation.incrementAndGet()
            synchronized(stateLock) {
                pendingSetupFuture?.cancel(false)
                pendingSetupFuture = null
                pendingDelayedFuture?.cancel(false)
                pendingDelayedFuture = null
                currentResult = MixerSetupWaitResult.NOT_NEEDED
                currentLatch?.countDown()
                currentLatch = null
            }
            executor.execute {
                if (generation.get() != restoreGen) return@execute
                restoreAction()
            }
            return restoreGen
        }

        fun awaitSetup(timeoutMs: Long): MixerSetupWaitResult {
            val latch = synchronized(stateLock) { currentLatch } ?: return MixerSetupWaitResult.NOT_NEEDED
            val finished = if (timeoutMs <= 0L) {
                latch.count == 0L
            } else {
                try {
                    latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return MixerSetupWaitResult.TIMED_OUT
                }
            }
            if (!finished) return MixerSetupWaitResult.TIMED_OUT
            return synchronized(stateLock) {
                if (currentLatch === latch) currentResult else MixerSetupWaitResult.NOT_NEEDED
            }
        }

        internal fun shutdown() {
            executor.shutdownNow()
        }
    }

    private val mixerSerializer = MixerCommandSerializer("GsmMixer")

    /** Monotonic timestamp (`System.nanoTime()`) of the latest [configureAudioBridge]. */
    @Volatile private var audioBridgeConfiguredAtNs: Long = 0L

    /**
     * Compute how many milliseconds remain of [settleDelayMs] since [configuredAtNs].
     * Conservatively returns [settleDelayMs] if [configuredAtNs] was not recorded.
     */
    internal fun computeRemainingRouteSettleDelayMs(
        settleDelayMs: Long,
        configuredAtNs: Long,
        nowNs: Long
    ): Long {
        if (settleDelayMs <= 0L) return 0L
        if (configuredAtNs <= 0L) return settleDelayMs
        val elapsedNs = nowNs - configuredAtNs
        if (elapsedNs < 0L) return settleDelayMs
        val elapsedMs = elapsedNs / 1_000_000L
        return (settleDelayMs - elapsedMs).coerceAtLeast(0L)
    }

    /** Remaining portion of [settleDelayMs] elapsed since the latest [configureAudioBridge]. */
    fun remainingRouteSettleDelayMs(settleDelayMs: Long, nowNs: Long = System.nanoTime()): Long =
        computeRemainingRouteSettleDelayMs(settleDelayMs, audioBridgeConfiguredAtNs, nowNs)

    /** Current mixer generation token, incremented on each call setup and restore. */
    fun currentMixerGeneration(): Long = mixerSerializer.currentGeneration()

    /**
     * Wait until the latest [configureAudioBridge] critical mixer setup pass has
     * completed, or up to [timeoutMs]. Diagnostic readback runs outside this wait.
     */
    fun awaitMixerSetupResult(timeoutMs: Long): MixerSetupWaitResult =
        mixerSerializer.awaitSetup(timeoutMs)

    /** Backwards-compatible boolean wrapper around [awaitMixerSetupResult]. */
    fun awaitMixerSetup(timeoutMs: Long): Boolean {
        val result = awaitMixerSetupResult(timeoutMs)
        return result == MixerSetupWaitResult.COMPLETED || result == MixerSetupWaitResult.NOT_NEEDED
    }

    /**
     * Execute a call-scoped ALSA mixer command (e.g. `mixerCaptureCmd` or
     * `mixerIncallMusicCmd`) strictly serialized behind [batchMixerSetup] on the
     * same mixer thread, automatically skipped if the call has already ended.
     */
    fun submitCallMixerCommand(expectedGen: Long, label: String, resolvedCmd: String) {
        if (resolvedCmd.isEmpty()) return
        mixerSerializer.submitCallCommand(expectedGen) {
            try {
                val out = RootShell.execForOutput(resolvedCmd, timeoutMs = 8_000L)
                if (out.isNotBlank()) {
                    Log.i(TAG, "Mixer $label: $out")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Mixer $label failed: ${e.message}")
            }
        }
    }

    private fun runMixerDiscovery() {
        if (discoveryDone) return
        discoveryDone = true
        Thread({
            try {
                val discovery = DeviceProfile.discoverMixerControls(profile)
                for (line in discovery.lines()) {
                    if (line.isNotBlank()) Log.i(TAG, "MixerDiscovery: $line")
                }
                // Send summary to app log viewer (not the full dump)
                val cards = discovery.lines()
                    .filter { it.contains("[") && it.contains("]") && it.contains(":") }
                    .joinToString(", ") { it.trim() }
                val tinymix = if (DeviceProfile.tinymixBin.isNotEmpty())
                    DeviceProfile.tinymixBin else "NOT FOUND"
                appLog("ALSA: tinymix=$tinymix cards=[$cards]")
            } catch (e: Exception) {
                appLog("Mixer discovery failed: ${e.message}")
            }
        }, "MixerDiscovery").start()
    }

    /** Configure audio for GSM↔SIP bridge using the active device profile. */
    private fun configureAudioBridge() {
        audioBridgeConfiguredAtNs = System.nanoTime()
        try {
            // Run ALSA mixer discovery on first call for diagnostics
            runMixerDiscovery()

            inCallService?.let { service ->
                val audioManager = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

                // Samsung HAL params (incall_music_enabled, g_call_path, etc.)
                // are NOT set here — they fire in RtpSession.enableIncallMusic()
                // AFTER the AudioRecord is running.  Setting them before capture
                // kills VOICE_CALL capture (confirmed v2.8.33).

                if (profile.requireSpeakerMode) {
                    service.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
                }

                if (profile.silenceLocalAudio) {
                    // Mute through Telecom as well as AudioManager.  Telecom
                    // owns the call's mute state and re-applies it whenever the
                    // audio route changes, so an AudioManager-only mute can be
                    // quietly undone underneath us.
                    try {
                        service.setMuted(true)
                        appLog("Telecom mute requested")
                    } catch (e: Exception) {
                        Log.w(TAG, "Telecom setMuted failed: ${e.message}")
                    }
                }

                audioManager?.let { am ->
                    // Do NOT set isMicrophoneMute = true here!
                    // v2.8.50: Samsung Exynos HAL interprets mic mute as "mute
                    // entire voice uplink to modem", which blocks NSRC-injected
                    // AudioTrack audio from reaching the caller.
                    // MSM8930: mic muting is handled at ALSA level (DEC MUX=ZERO,
                    // MICBIAS=0) in mixerSetupCmd — no need for API-level mute.
                    // Profiles that silence the handset re-mute in
                    // enforceVolumes() immediately below.
                    if (!profile.silenceLocalAudio) {
                        am.isMicrophoneMute = false
                    }
                    enforceVolumes(am)

                    // Serialize critical mixer/volume setup on GsmMixer so stale setups cannot
                    // outlive restoreAudio() or clobber mixerCaptureCmd. On profiles with
                    // immediateMixerSetup (SM6150), run critical ALSA setup immediately and
                    // schedule a separate post-route enforceVolumes() pass after routeChangeDelayMs.
                    val mixerDelayMs = if (profile.immediateMixerSetup) 0L else profile.routeChangeDelayMs
                    val mixerGen = mixerSerializer.scheduleSetup(
                        delayMs = mixerDelayMs,
                        setupRequired = profile.mixerSetupCmd.isNotEmpty(),
                        setupAction = {
                            enforceVolumes(am)
                            applyCriticalMixerSetup()
                        },
                        postVerify = {
                            scheduleMixerVerifyReadback()
                        }
                    )
                    if (profile.immediateMixerSetup && profile.routeChangeDelayMs > 0L) {
                        mixerSerializer.scheduleDelayedCallCommand(mixerGen, profile.routeChangeDelayMs) {
                            enforceVolumes(am)
                        }
                    }

                    // Samsung Exynos re-route dance REMOVED (v2.8.39):
                    // v2.8.38 tried earpiece→speaker re-route at t=3s to force HAL
                    // voice path recreation with incall_music ausage.  Results:
                    //   - Audio moved from speaker to earpiece and STAYED there
                    //   - 300ms delay was insufficient for route to settle
                    //   - No incall_music mixer controls exist on Exynos 9820 anyway
                    //     (confirmed: 1267 tinymix controls, zero match incall/inject)
                    //   - No ausage config files on this firmware
                    // The re-route served no purpose and broke speaker mode.

                    val tinymixStatus = if (DeviceProfile.tinymixBin.isNotEmpty()) "available" else "NOT FOUND"
                    val route = if (profile.requireSpeakerMode) "speaker" else "earpiece"
                    appLog("Audio bridge: $route, mode=${am.mode}, tinymix=$tinymixStatus, profile=${profile.name}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure audio: ${e.message}")
        }
    }

    /** True while SNOOP is on — see the first branch of [enforceVolumes]. */
    @Volatile var monitoring = false
        private set

    /** Turn SNOOP's speaker path on or off and re-apply the volumes. */
    fun setMonitoring(am: AudioManager, on: Boolean) {
        monitoring = on
        enforceVolumes(am)
    }

    /** True when the call itself plays on the speaker while snooping, so the
     *  monitor track must carry only the agent (or the caller is heard twice). */
    val monitorCarriesCallAudio: Boolean get() = profile.silenceLocalAudio

    /** Set audio stream volumes for the GSM↔SIP bridge.
     *  Called multiple times: immediately, after delayed route change,
     *  and from RtpSession as a secondary safeguard. */
    fun enforceVolumes(am: AudioManager) {
        if (profile.silenceLocalAudio && monitoring) {
            // SNOOP on: the call itself is what plays on the speaker — unmute
            // and raise the voice stream (the caller), and monitor track adds
            // the agent on the same stream.  The microphone stays muted.
            DeviceSilenceHelper.silenceAudioStreams(am, silenceVoiceCall = false)
            try {
                am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (max * 7 + 9) / 10, 0)
            } catch (_: SecurityException) {}
            try { am.isMicrophoneMute = true } catch (_: Exception) {}
            appLog("Snoop: call audio on the speaker, mic muted")
            return
        }

        if (profile.silenceLocalAudio) {
            // Digital bridge: silence the handset itself WITHOUT ever issuing a
            // preceding ADJUST_UNMUTE on STREAM_VOICE_CALL (which caused brief
            // speaker bursts/clicks on each enforceVolumes() pass). Also keeps
            // STREAM_DTMF/RING/NOTIFICATION/SYSTEM/ALARM muted while leaving
            // STREAM_MUSIC untouched for incall_music injection.
            DeviceSilenceHelper.silenceAudioStreams(
                am = am,
                silenceVoiceCall = true,
                log = { msg -> Log.w(TAG, msg) }
            )
            try {
                am.isMicrophoneMute = true
            } catch (e: Exception) {
                Log.w(TAG, "Mic mute failed: ${e.message}")
            }
            val vcVol = runCatching { am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(-1)
            val vcMuted = runCatching { am.isStreamMute(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(false)
            val dtmfVol = runCatching { am.getStreamVolume(AudioManager.STREAM_DTMF) }.getOrDefault(-1)
            appLog("Local audio silenced: speaker muted (voice=$vcVol(m=$vcMuted), dtmf=$dtmfVol), mic muted (digital only)")
            return
        }

        // Keep non-call system/ring/DTMF streams silent on non-digital profiles too.
        DeviceSilenceHelper.silenceAudioStreams(am, silenceVoiceCall = false)

        // Clear any stale ADJUST_MUTE flag from a previous call.
        // CRITICAL: Do NOT use ADJUST_MUTE on STREAM_VOICE_CALL — on
        // MSM8930 it kills the incall_music injection path, preventing
        // the agent's audio from reaching the GSM caller.  Speaker
        // silencing is handled by muteVoiceRx() at the ALSA mixer level.
        try {
            am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: SecurityException) {}

        // Voice call volume: controls caller's voice on speaker.
        // MSM8930: minimum (1) — speaker silenced by muteVoiceRx via tinymix.
        // Exynos 9820: 80% — no muteVoiceRx, need loud speaker for mic capture.
        // Volume=0 can confuse audio policy into treating call as inactive.
        try {
            val vcVol = if (profile.voiceCallVolPercent > 0) {
                val maxVc = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                (maxVc * profile.voiceCallVolPercent / 100).coerceAtLeast(1)
            } else {
                1
            }
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, vcVol, 0)
        } catch (_: SecurityException) {}
        // Music stream controls incall_music injection level into
        // the modem uplink.  Lower value = quieter speaker + quieter
        // agent voice for the GSM caller.
        val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val musicVol = (maxMusic * MUSIC_VOL_PERCENT / 100).coerceAtLeast(1)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, musicVol, 0)
        // Read back actual values to confirm they stuck
        val actualVoice = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val actualMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val muted = am.isStreamMute(AudioManager.STREAM_VOICE_CALL)
        appLog("Vol: voice=$actualVoice(m=$muted), music=$actualMusic/$maxMusic(target=$musicVol)")
    }

    /** Restore audio state when call ends */
    private fun restoreAudio() {
        audioBridgeConfiguredAtNs = 0L
        // Bump generation, cancel any pending delayed setup for the ended call,
        // and serialize restore behind any in-flight su command on GsmMixer.
        mixerSerializer.scheduleRestore { batchMixerRestore() }
        try {
            inCallService?.let { service ->
                service.setAudioRoute(CallAudioState.ROUTE_EARPIECE)

                val audioManager = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                audioManager?.let { am ->
                    am.isMicrophoneMute = false
                    // Clear incall_music HAL parameter for clean state on next call
                    if (profile.incallMusicParam.isNotEmpty()) {
                        am.setParameters("${profile.incallMusicParam}=false")
                    }
                    // In-call HAL parameters (MediaTek): back to the defaults, so
                    // the next ordinary call on this phone has a live earpiece.
                    for (p in profile.halCallParamsRestore) am.setParameters(p)

                    restoreStreamsAfterCall(am)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore audio: ${e.message}")
        }
    }

    internal fun restoreStreamsAfterCall(am: AudioManager) {
        if (profile.silenceLocalAudio) {
            // Dedicated digital gateway: keep STREAM_VOICE_CALL and system/DTMF
            // streams muted between calls so Telecom's call-ended beep and the next
            // call's ringback/busy tones never leak through earpiece or speaker.
            DeviceSilenceHelper.silenceAudioStreams(
                am = am,
                silenceVoiceCall = true,
                log = { msg -> Log.w(TAG, msg) }
            )
            Log.i(TAG, "Audio restored: earpiece, local speaker kept muted (digital gateway), incall_music=false")
        } else {
            // Unmute voice call stream and restore volume for non-digital profiles
            try {
                try { am.isMicrophoneMute = false } catch (_: Exception) {}
                am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: SecurityException) {}
            try {
                val maxVc = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (maxVc * 2 / 3).coerceAtLeast(1), 0)
            } catch (_: SecurityException) {}
            DeviceSilenceHelper.silenceAudioStreams(am, silenceVoiceCall = false)
            Log.i(TAG, "Audio restored: earpiece, VoiceRx unmuted, echoRef=SLIM_RX, incall_music=false")
        }
    }

    /**
     * Set up mixer controls for audio bridge using the device profile.
     * All commands batched into a single su call for efficiency.
     *
     * Commands reference bare 'tinymix' — [DeviceProfile.resolveCmd] replaces
     * it with the discovered full path at runtime.
     */
    fun batchMixerSetup() {
        if (applyCriticalMixerSetup()) {
            scheduleMixerVerifyReadback()
        }
    }

    /**
     * Write critical ALSA controls first without blocking on diagnostic readback.
     * Returns true when commands executed cleanly (or no commands are required).
     */
    private fun applyCriticalMixerSetup(): Boolean {
        if (profile.mixerSetupCmd.isEmpty()) {
            appLog("Mixer: no commands for ${profile.name}")
            return true
        }
        val resolvedSetup = DeviceProfile.resolveCmd(profile.mixerSetupCmd)
        if (resolvedSetup.isEmpty()) {
            appLog("Mixer: tinymix NOT FOUND — cannot set controls for ${profile.name}")
            return false
        }
        return try {
            val setupOutput = RootShell.execForOutput(resolvedSetup, timeoutMs = 8000)
            if (setupOutput.isNotBlank()) appLog("Mixer setup: $setupOutput")
            true
        } catch (e: Exception) {
            appLog("Mixer setup FAILED: ${e.message}")
            false
        }
    }

    /**
     * Read-only diagnostic mixer readback executed outside the critical audio-open
     * wait path so slow `su` readbacks never stall AudioRecord/AudioTrack creation.
     */
    private fun scheduleMixerVerifyReadback() {
        val verify = DeviceProfile.resolveCmd(profile.mixerVerifyCmd)
        if (verify.isEmpty()) return
        Thread({
            try {
                appLog("Mixer AFTER: ${RootShell.execForOutput(verify, timeoutMs = 10000)}")
            } catch (e: Exception) {
                Log.w(TAG, "Mixer AFTER verify warning: ${e.message}")
            }
        }, "MixerVerify").start()
    }

    /** Restore mixer state when call ends using the device profile. */
    fun batchMixerRestore() {
        if (profile.mixerRestoreCmd.isEmpty()) {
            Log.i(TAG, "batchMixerRestore: no mixer commands for ${profile.name}")
            return
        }
        val resolvedRestore = DeviceProfile.resolveCmd(profile.mixerRestoreCmd)
        if (resolvedRestore.isEmpty()) {
            Log.i(TAG, "batchMixerRestore: tinymix not found, skipping")
            return
        }
        try {
            RootShell.exec(resolvedRestore)
            appLog("Mixer restored")
        } catch (e: Exception) {
            appLog("Mixer restore FAILED: ${e.message}")
        }
    }

    /** Check if a GSM call is currently active */
    val isCallActive: Boolean
        get() = activeCall != null && activeCallState == Call.STATE_ACTIVE

    /** Get current call number */
    val currentNumber: String?
        get() = activeCall?.details?.handle?.schemeSpecificPart
}
