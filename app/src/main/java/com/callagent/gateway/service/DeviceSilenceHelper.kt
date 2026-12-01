package com.callagent.gateway.service

import android.media.AudioManager
import android.os.Build

/**
 * Keeps the dedicated gateway handset silent to the physical environment:
 * no ringtones, notification chimes, system clicks, charging sounds,
 * local DTMF beeps, vibration, or in-call tones (ringback / busy / call-waiting
 * / disconnect beeps) leaking through earpiece or speaker.
 *
 * CRITICAL INVARIANT: never mutes or zeroes [AudioManager.STREAM_MUSIC], because
 * digital `incall_music` injection (e.g. SM6150 `AUDIO_DEVICE_OUT_TELEPHONY_TX`)
 * scales the agent's uplink voice by `STREAM_MUSIC`.
 */
object DeviceSilenceHelper {

  /**
   * Non-voice streams that must stay silent on a headless gateway.
   * Intentionally excludes [AudioManager.STREAM_MUSIC] (carries `incall_music`)
   * and [AudioManager.STREAM_VOICE_CALL] (handled explicitly via [silenceVoiceCall]).
   */
  val NON_CALL_SILENT_STREAMS: IntArray = intArrayOf(
    AudioManager.STREAM_RING,
    AudioManager.STREAM_NOTIFICATION,
    AudioManager.STREAM_SYSTEM,
    AudioManager.STREAM_DTMF,
    AudioManager.STREAM_ALARM,
  )

  /**
   * Best-effort in-process silencing via [AudioManager] (no root needed, runs in < 1 ms).
   *
   * When [silenceVoiceCall] is true (digital-bridge profiles such as SM6150), also lowers
   * [AudioManager.STREAM_VOICE_CALL] to its minimum index and applies [AudioManager.ADJUST_MUTE]
   * without ever issuing a preceding `ADJUST_UNMUTE`.
   */
  fun silenceAudioStreams(
    am: AudioManager,
    silenceVoiceCall: Boolean,
    log: (String) -> Unit = {},
  ) {
    for (stream in NON_CALL_SILENT_STREAMS) {
      try {
        am.setStreamVolume(stream, 0, 0)
      } catch (_: SecurityException) {
        // Some ROMs require DND policy access to drop RING/NOTIFICATION to 0;
        // root pass below enforces it via cmd media_session.
      } catch (e: Exception) {
        log("setStreamVolume(stream=$stream, 0) warning: ${e.message}")
      }
      try {
        am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
      } catch (_: SecurityException) {
      } catch (e: Exception) {
        log("adjustStreamVolume(stream=$stream, MUTE) warning: ${e.message}")
      }
    }

    if (silenceVoiceCall) {
      val minVc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        try {
          am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL)
        } catch (_: Exception) {
          0
        }
      } else {
        0
      }
      try {
        am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, minVc, 0)
      } catch (e: Exception) {
        log("setStreamVolume(VOICE_CALL, $minVc) warning: ${e.message}")
      }
      try {
        am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_MUTE, 0)
      } catch (e: Exception) {
        log("adjustStreamVolume(VOICE_CALL, MUTE) warning: ${e.message}")
      }
    }
  }

  /**
   * Build a single batched root shell command that disables Android system tones,
   * local DTMF key-beeps (`dtmf_tone=0`), vibration, charging/lock sounds, sets ringer
   * mode to silent (no vibrate), and zeroes non-music audio streams via `cmd media_session`.
   *
   * Never touches stream 3 ([AudioManager.STREAM_MUSIC]).
   */
  fun buildRootSilenceCommand(silenceVoiceCall: Boolean): String = buildString {
    // System & Telecom local tone / vibration settings
    append("settings put system dtmf_tone 0 2>/dev/null; ")
    append("settings put system dtmf_tone_type 0 2>/dev/null; ")
    append("settings put system sound_effects_enabled 0 2>/dev/null; ")
    append("settings put system lockscreen_sounds_enabled 0 2>/dev/null; ")
    append("settings put secure charging_sounds_enabled 0 2>/dev/null; ")
    append("settings put global charging_sounds_enabled 0 2>/dev/null; ")
    append("settings put system vibrate_when_ringing 0 2>/dev/null; ")
    append("settings put system haptic_feedback_enabled 0 2>/dev/null; ")
    append("settings put system ring_vibration_intensity 0 2>/dev/null; ")
    append("settings put system notification_vibration_intensity 0 2>/dev/null; ")
    append("settings put system alarm_vibration_intensity 0 2>/dev/null; ")
    // Silent ringer mode (0 = RINGER_MODE_SILENT, prevents fallback to vibrate)
    append("settings put global mode_ringer 0 2>/dev/null; ")
    append("cmd audio set-ringer-mode SILENT 2>/dev/null || true; ")
    // Zero system/ring/alarm/notification/DTMF streams (1, 2, 4, 5, 8) — never stream 3 (MUSIC)
    append("for s in 1 2 4 5 8; do cmd media_session volume --stream \"\$s\" --set 0 2>/dev/null || true; done")
    if (silenceVoiceCall) {
      append("; (cmd media_session volume --stream 0 --set 0 2>/dev/null || cmd media_session volume --stream 0 --set 1 2>/dev/null || true)")
    }
  }

  /**
   * Apply both fast in-process stream muting and the one-shot root system-silence pass.
   */
  fun applyDeviceSilence(
    am: AudioManager?,
    silenceVoiceCall: Boolean,
    execRoot: (String) -> Unit,
    log: (String) -> Unit = {},
  ) {
    if (am != null) {
      silenceAudioStreams(am, silenceVoiceCall = silenceVoiceCall, log = log)
    }
    try {
      execRoot(buildRootSilenceCommand(silenceVoiceCall = silenceVoiceCall))
    } catch (e: Exception) {
      log("Root device silence warning: ${e.message}")
    }
  }
}
