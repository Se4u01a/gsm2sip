package com.callagent.gateway.service

import android.content.Context
import android.media.AudioManager
import com.callagent.gateway.DeviceProfile
import com.callagent.gateway.gsm.GsmCallManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceSilenceHelperTest {

  @After
  fun tearDown() {
    GsmCallManager.setProfileOverride("auto")
  }

  @Test
  fun nonCallSilentStreamsIncludesAllSystemAlertStreamsAndExcludesMusicAndVoice() {
    val streams = DeviceSilenceHelper.NON_CALL_SILENT_STREAMS.toSet()
    assertTrue(AudioManager.STREAM_RING in streams)
    assertTrue(AudioManager.STREAM_NOTIFICATION in streams)
    assertTrue(AudioManager.STREAM_SYSTEM in streams)
    assertTrue(AudioManager.STREAM_DTMF in streams)
    assertTrue(AudioManager.STREAM_ALARM in streams)
    assertFalse("STREAM_MUSIC carries incall_music and must never be muted", AudioManager.STREAM_MUSIC in streams)
    assertFalse("STREAM_VOICE_CALL is controlled separately", AudioManager.STREAM_VOICE_CALL in streams)
  }

  @Test
  fun buildRootSilenceCommandDisablesDtmfSystemSoundsVibrationAndNeverTouchesStreamMusic() {
    val cmdWithVoice = DeviceSilenceHelper.buildRootSilenceCommand(silenceVoiceCall = true)
    assertTrue(cmdWithVoice.contains("settings put system dtmf_tone 0"))
    assertTrue(cmdWithVoice.contains("settings put system sound_effects_enabled 0"))
    assertTrue(cmdWithVoice.contains("settings put system lockscreen_sounds_enabled 0"))
    assertTrue(cmdWithVoice.contains("settings put secure charging_sounds_enabled 0"))
    assertTrue(cmdWithVoice.contains("settings put system vibrate_when_ringing 0"))
    assertTrue(cmdWithVoice.contains("settings put system haptic_feedback_enabled 0"))
    assertTrue(cmdWithVoice.contains("settings put global mode_ringer 0"))
    assertTrue(cmdWithVoice.contains("for s in 1 2 4 5 8;"))
    assertTrue(cmdWithVoice.contains("--stream 0 --set 0"))
    assertFalse("Root silence command must never mute STREAM_MUSIC (stream 3)", cmdWithVoice.contains("--stream 3"))

    val cmdNoVoice = DeviceSilenceHelper.buildRootSilenceCommand(silenceVoiceCall = false)
    assertFalse("Non-digital profile must not force STREAM_VOICE_CALL to 0", cmdNoVoice.contains("--stream 0"))
    assertFalse("Root silence command must never mute STREAM_MUSIC (stream 3)", cmdNoVoice.contains("--stream 3"))
  }

  @Test
  fun silenceAudioStreamsMutesVoiceAndSystemStreamsWithoutTouchingStreamMusic() {
    val context = RuntimeEnvironment.getApplication()
    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    am.setStreamVolume(AudioManager.STREAM_MUSIC, 7, 0)
    am.setStreamVolume(AudioManager.STREAM_RING, 5, 0)
    am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 5, 0)
    am.setStreamVolume(AudioManager.STREAM_SYSTEM, 5, 0)
    am.setStreamVolume(AudioManager.STREAM_DTMF, 5, 0)
    am.setStreamVolume(AudioManager.STREAM_ALARM, 5, 0)
    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 4, 0)

    DeviceSilenceHelper.silenceAudioStreams(am, silenceVoiceCall = true)

    assertEquals(7, am.getStreamVolume(AudioManager.STREAM_MUSIC))
    assertFalse(am.isStreamMute(AudioManager.STREAM_MUSIC))
    for (s in DeviceSilenceHelper.NON_CALL_SILENT_STREAMS) {
      assertEquals("Expected stream $s volume to be 0", 0, am.getStreamVolume(s))
    }
    assertTrue("Expected STREAM_VOICE_CALL muted", am.isStreamMute(AudioManager.STREAM_VOICE_CALL))
  }

  @Test
  fun silenceAudioStreamsLeavesVoiceCallAloneWhenSilenceVoiceCallIsFalse() {
    val context = RuntimeEnvironment.getApplication()
    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    am.setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 4, 0)
    am.setStreamVolume(AudioManager.STREAM_DTMF, 5, 0)

    DeviceSilenceHelper.silenceAudioStreams(am, silenceVoiceCall = false)

    assertEquals(6, am.getStreamVolume(AudioManager.STREAM_MUSIC))
    assertEquals(4, am.getStreamVolume(AudioManager.STREAM_VOICE_CALL))
    assertFalse(am.isStreamMute(AudioManager.STREAM_VOICE_CALL))
    assertEquals(0, am.getStreamVolume(AudioManager.STREAM_DTMF))
  }

  @Test
  fun sm6150ProfileMutesVoiceRxDeviceInSetupCaptureAndIncallMusic() {
    val p = DeviceProfile.sm6150()
    assertTrue(p.silenceLocalAudio)
    assertTrue(
      "sm6150 mixerSetupCmd must mute Voice Rx Device immediately",
      p.mixerSetupCmd.contains("'Voice Rx Device Mute' 1 4294967295 20")
    )
    assertFalse(
      "sm6150 mixerSetupCmd must not unmute Voice Rx Device",
      p.mixerSetupCmd.contains("'Voice Rx Device Mute' 0")
    )
    assertTrue(
      "sm6150 mixerCaptureCmd must mute Voice Rx Device",
      p.mixerCaptureCmd.contains("'Voice Rx Device Mute' 1 4294967295 20")
    )
    assertTrue(
      "sm6150 mixerIncallMusicCmd must re-assert Voice Rx Device Mute",
      p.mixerIncallMusicCmd.contains("'Voice Rx Device Mute' 1 4294967295 20")
    )
  }

  @Test
  fun enforceVolumesOnSm6150MutesVoiceAndDtmfWithoutUnmutingOrTouchingMusic() {
    val context = RuntimeEnvironment.getApplication()
    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    GsmCallManager.setProfileOverride("sm6150")
    GsmCallManager.setMonitoring(am, false)

    am.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 4, 0)
    am.setStreamVolume(AudioManager.STREAM_DTMF, 4, 0)
    am.setStreamVolume(AudioManager.STREAM_RING, 4, 0)

    val logLines = mutableListOf<String>()
    val prevCb = GsmCallManager.logCallback
    GsmCallManager.logCallback = { logLines.add(it) }
    try {
      GsmCallManager.enforceVolumes(am)
    } finally {
      GsmCallManager.logCallback = prevCb
    }

    assertTrue("Expected STREAM_VOICE_CALL muted", am.isStreamMute(AudioManager.STREAM_VOICE_CALL))
    assertTrue("Expected microphone muted", am.isMicrophoneMute)
    assertEquals(0, am.getStreamVolume(AudioManager.STREAM_DTMF))
    assertEquals(0, am.getStreamVolume(AudioManager.STREAM_RING))
    assertEquals("STREAM_MUSIC must stay untouched for incall_music", 5, am.getStreamVolume(AudioManager.STREAM_MUSIC))
    assertTrue(
      "Expected diagnostic voice/dtmf mute line in logs: $logLines",
      logLines.any { it.contains("Local audio silenced:") && it.contains("dtmf=0") }
    )
  }

    @Test
    fun restoreStreamsAfterCallKeepsVoiceCallMutedOnSm6150AndUnmutesOnAcousticProfile() {
        val context = RuntimeEnvironment.getApplication()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        GsmCallManager.setProfileOverride("sm6150")
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
        am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 4, 0)
        am.setStreamVolume(AudioManager.STREAM_DTMF, 3, 0)

        GsmCallManager.restoreStreamsAfterCall(am)

        assertTrue("sm6150 must keep STREAM_VOICE_CALL muted after call end", am.isStreamMute(AudioManager.STREAM_VOICE_CALL))
        assertEquals(0, am.getStreamVolume(AudioManager.STREAM_DTMF))
        assertEquals("STREAM_MUSIC must remain intact", 6, am.getStreamVolume(AudioManager.STREAM_MUSIC))

        GsmCallManager.setProfileOverride("generic")
        GsmCallManager.restoreStreamsAfterCall(am)

        assertFalse("Non-digital profile restores STREAM_VOICE_CALL unmuted", am.isStreamMute(AudioManager.STREAM_VOICE_CALL))
        assertTrue(am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) >= 1)
        assertEquals(0, am.getStreamVolume(AudioManager.STREAM_DTMF))
    }
}
