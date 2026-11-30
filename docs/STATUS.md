# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`), Этап 2 (`2.1`..`2.4`) и **Этап 3 (`3.1` + `3.2` — полные сценарии вызовов, RFC-матрица, и полевой хотфикс звука SM6150: deep-buffer `PlaybackPacer`, синхронизация `GsmAudioEngine` с `GsmCallManager.batchMixerSetup`, ранняя диагностика `AUDIO:` и срез `AUDIO_DEVICE_OUT_TELEPHONY_TX`)** завершены (`DONE`). Режим по умолчанию в `pjsip` flavor — `Stage1AudioMode.GSM_BRIDGE`.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** нет открытых кодовых задач в Этапе 3; свежий `app/build/outputs/apk/pjsip/debug/app-pjsip-debug.apk` собран и готов к повторной полевой проверке входящего GSM → SIP звука на Poco X3 NFC (`surya`), далее — переход к Этапу 4 (INI-конфигурация, атомарный reload, файловые логи, служебная Activity).
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** отсутствуют для кодовой и сборочной части; требуется ручная проверка хотфикса `3.2` на физическом Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`69` управляемых файлов, UTF-8 без BOM, строгие LF/CRLF, архитектурные границы `pjsip` vs `legacy` vs `sip.engine`, закрепление PJPROJECT `2.18` @ `bd4a7189`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.64 s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:` без 1-буквенных `v:/f:/t:/i:/l:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz` через конференц-мост PJMEDIA, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS — собраны `libpjsua2.so` (`5.3 MB` в APK, uncompressed) и `libc++_shared.so` (`1.3 MB`, uncompressed).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest --no-daemon`):** PASS (0 предупреждений в новом/изменённом коде):
  - `testPjsipDebugUnitTest`: **92/92** (`PjCallOrchestratorTest=14`, `GsmAudioDspTest=10`, `PlaybackPacerTest=8`, `AudioHalDrainParserTest=6`, `RtpInactivityMonitorTest=7`, `GsmDisconnectSipMapperTest=6`, `DtmfTimestampTrackerTest=6`, `SipHeaderParserTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=5`, `CallMediaReadinessTrackerTest=3`, `RegistrationBackoffPolicyTest=2`, `DtmfTest=13`);
  - `testLegacyDebugUnitTest`: **57/57** (`PcmaCodecTest=3`, `DtmfTest=13`, `DefaultDialerHelperTest=5`, и все общие тесты `sip.engine`, включая `GsmDisconnectSipMapperTest=6` и `RtpInactivityMonitorTest=7`).
- **Сборка APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS (обе сборки успешно завершены в Docker; `app-pjsip-debug.apk` без legacy SIP/RTP классов, `app-legacy-debug.apk` без изменений в legacy SIP/RTP исходниках).
- **Матрица соответствия RFC:** создана и синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный исходящий звонок SIP → GSM с FreeSWITCH (`6f1b08ad`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён по PCAP: полные имена SIP-заголовков (`2.4`), чистый `PCMA/8000` (0% потерь), полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`), штатный `BYE sip:mod_sofia@172.16.10.113:5160` -> `200 OK`.

## Ожидает реальной / ручной проверки
- **Полевая проверка хотфикса `3.2` на Poco X3 NFC:** входящий GSM → SIP вызов (наличие музыки/голоса `SIP -> GSM` через `incall_music_uplink` без `playbackHeadPosition stalled at 0`, полноценный голос `VOICE_DOWNLINK` `GSM -> SIP` после ожидания `batchMixerSetup` с `Voc Rec Config = 2`, строка `AUDIO:` на `t = 5 s` и поведение `AUDIO_DEVICE_OUT_TELEPHONY_TX` drain).
- Полевая проверка хотфикса `2.3` (самовосстановление Default Dialer через root на чистом запуске / после перезагрузки, публикация Wi-Fi `localIp` сразу при старте).
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.2`, `FIELD-1.5`, `FIELD-1.6` — оставшиеся проверки безопасности и отказа при TLS/SRTP Этапа 1.
- `FIELD-2.1` .. `FIELD-2.4` — Этап 2 (двусторонний голос GSM → SIP и SIP → GSM на PCMA/PCMU и G.722, проверка 10-секундной телеметрии `AudioTrack` / `GsmAudioPort` / `rtp(...)`, замер задержки SIP → GSM против эталона, два последовательных звонка подряд через Qualcomm HAL drain, 30-минутный звонок без нарастания задержки).
- `FIELD-3.1` .. `FIELD-3.4` — Этап 3 (отмена до ответа `CANCEL`/отбой, маппинг занят/отклонён/несуществующий номер `486`/`603`/`404`, автоповторы при отсутствии `180`/`183`, `183` early media → `200 OK`, hold/resume с MOH и смена кодека по `re-INVITE`/`UPDATE` без `m=text`, Session Timers на долгом звонке, DTMF RFC 4733 на реальном IVR включая повторы, 30 с RTP-таймаут на активном звонке vs отсутствие разрыва на hold, восстановление Wi-Fi с сохранением IP и после перезапуска FreeSWITCH).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `stage1_audio_mode` и `stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Установить обновлённый `app/build/outputs/apk/pjsip/debug/app-pjsip-debug.apk` на Poco X3 NFC и проверить входящий GSM → SIP и исходящий SIP → GSM звонки (проверить музыку `SIP -> GSM`, голос `GSM -> SIP`, строку `AUDIO:` на `t = 5 s` и drain `TELEPHONY_TX`).
2. Прогнать оставшиеся полевые сценарии `FIELD-2.1`..`FIELD-3.4` и перейти к Этапу 4 (`4.1`): INI-конфигурация, атомарное перечитывание, файловые логи с ротацией и служебная Activity вместо обычного GUI.
