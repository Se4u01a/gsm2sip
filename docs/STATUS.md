# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`), Этап 2 (`2.1`..`2.4`), Этап 3 (`3.1` + `3.2`) и **R2 (устранение всех 10 замечаний ревью кода: 3 × P1, 5 × P2, 2 × P3)** завершены (`DONE`). Режим по умолчанию в `pjsip` flavor — `Stage1AudioMode.GSM_BRIDGE`.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** `R2` завершена; пересобран `libpjsua2.so` (`arm64-v8a`) и оба debug APK (`app-pjsip-debug.apk`, `app-legacy-debug.apk`). Следующая задача — анализ и устранение ~1.2 с тишины в начале исходящего SIP → GSM разговора по дампу `7fe362e5-67b5-1240-42a1-c6c5217529b5.pcap`.
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** отсутствуют для кодовой и сборочной части; требуется полевая проверка на физическом Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`76` управляемых файлов, UTF-8 без BOM, строгие LF/CRLF, архитектурные границы `pjsip` vs `legacy` vs `sip.engine`, закрепление PJPROJECT `2.18` @ `bd4a7189`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.64 s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), `TestEndpoint::onAudioMediaOpCompleted` (`PJMEDIA_CONF_OP_CONNECT_PORTS` == `PJ_SUCCESS`), отказ `pjsua_conf_connect(port8k, 9999) == PJ_EINVAL`, ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz`, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS — пересобран `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` с откатом `pjsua_conf_disconnect` при ошибке второго направления.
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest --no-daemon`):** PASS (0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **119/119** (`PjCallOrchestratorTest=21`, `GsmAudioDspTest=10`, `PlaybackPacerTest=8`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `PjSipEngineSupportTest=6`, `AudioHalDrainParserTest=6`, `GsmDisconnectSipMapperTest=6`, `DtmfTimestampTrackerTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=5`, `NetworkRecoveryTrackerTest=5`, `CallMediaReadinessTrackerTest=4`, `MixerCommandSerializerTest=4`, `GsmAudioEngineLifecycleTest=2`, `RegistrationBackoffPolicyTest=2`, `DtmfTest=13`);
  - `testLegacyDebugUnitTest`: **69/69** (`PcmaCodecTest=3`, `DtmfTest=13`, `DefaultDialerHelperTest=5`, `MixerCommandSerializerTest=4`, `NetworkRecoveryTrackerTest=5`, и все общие тесты `sip.engine`).
- **Сборка APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS (обе сборки успешно завершены в Docker; legacy SIP/RTP исходники не изменены).
- **Матрица соответствия RFC:** синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный исходящий звонок SIP → GSM с FreeSWITCH (`6f1b08ad`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён по PCAP: полные имена SIP-заголовков (`2.4`), чистый `PCMA/8000` (0% потерь), полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`), штатный `BYE sip:mod_sofia@172.16.10.113:5160` -> `200 OK`.

## Ожидает реальной / ручной проверки
- **Полевая проверка `3.2` + `R2` на Poco X3 NFC:** входящий GSM → SIP и исходящий SIP → GSM вызовы, отмена SIP до ответа, отложенное восстановление Wi-Fi во время вызова, микшер `GsmMixer` без гонок на SM6150, `403 Forbidden` на MMI-кодах, MOH на remote hold.
- Полевая проверка хотфикса `2.3` (самовосстановление Default Dialer через root на чистом запуске / после перезагрузки, публикация Wi-Fi `localIp` сразу при старте).
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.2`, `FIELD-1.5`, `FIELD-1.6` — оставшиеся проверки безопасности и отказа при TLS/SRTP Этапа 1.
- `FIELD-2.1` .. `FIELD-2.4` — Этап 2 (двусторонний голос GSM → SIP и SIP → GSM на PCMA/PCMU и G.722, 10-секундная телеметрия, замер задержки, два последовательных звонка подряд через Qualcomm HAL drain, 30-минутный звонок).
- `FIELD-3.1` .. `FIELD-3.4` — Этап 3 (полные сценарии вызовов, DTMF RFC 4733, hold/resume, re-INVITE/UPDATE, Session Timers, RTP-таймаут, восстановление Wi-Fi и FreeSWITCH).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `stage1_audio_mode` и `stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Разобрать и исправить ~1.2 с тишины в начале исходящего SIP → GSM вызова (`7fe362e5-67b5-1240-42a1-c6c5217529b5.pcap`).
2. Прогнать полевые проверки `3.2` + `R2` + `FIELD-2.1`..`FIELD-3.4` на физическом Poco X3 NFC и перейти к Этапу 4 (`4.1`).
