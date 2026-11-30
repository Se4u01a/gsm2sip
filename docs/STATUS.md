# Status — gsm2sip (2026-11-30)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`) и Этап 2 (`2.1`, `2.2` — выделение `GsmAudioEngine`, `PlaybackPacer`, подключение реального GSM↔SIP звука через `GsmAudioPort` 8/16 кГц, ожидание Qualcomm HAL drain и 10-секундная телеметрия) завершены (`DONE`). Режим по умолчанию в `pjsip` flavor переключён с заглушки 440 Гц на реальный двусторонний звук `Stage1AudioMode.GSM_BRIDGE`.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** ожидание полевой проверки реального двустороннего GSM↔SIP звука Этапа 2 (`FIELD-2.1`..`FIELD-2.4`) на Xiaomi Poco X3 NFC + FreeSWITCH 1.10.12; при готовности — переход к Этапу 3.
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** отсутствуют для кодовой и сборочной части; для полевых замеров задержки и 30-минутного звонка требуется физический Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`62` управляемых файла, UTF-8 без BOM, строгие LF/CRLF, архитектурные границы `pjsip` vs `legacy` vs `sip.engine`, закрепление PJPROJECT `2.18` @ `bd4a7189`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.71 s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz` через конференц-мост PJMEDIA, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS — собраны `libpjsua2.so` (`5.3 MB` в APK, uncompressed) и `libc++_shared.so` (`1.3 MB`, uncompressed).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest`):** PASS (0 предупреждений в новом/изменённом коде Stage 2):
  - `testPjsipDebugUnitTest`: **60/60** (`GsmAudioDspTest=10`, `PlaybackPacerTest=6`, `AudioHalDrainParserTest=5`, `PjCallOrchestratorTest=8`, `SipHeaderParserTest=6`, `SipConfigValidatorTest=5`, `RegistrationBackoffPolicyTest=2`, `DtmfTimestampTrackerTest=3`, `CallMediaReadinessTrackerTest=2`, `DtmfTest=13`);
  - `testLegacyDebugUnitTest`: **34/34** (`PcmaCodecTest=3`, `DtmfTest=13`, и общие тесты `sip.engine`).
- **Сборка и верификация APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS:
  - `app-pjsip-debug.apk`: `android:extractNativeLibs=false`, `zipalign -c -v 4` -> `Verification succesful`, `lib/arm64-v8a/{libpjsua2,libc++_shared}.so` STORED (`compress_type=0`), `dexdump` подтверждает наличие `GsmAudioEngine` и отсутствие legacy `Sip*`/`CallOrchestrator`/`RtpSession`/`G722Codec`/`StunClient` классов в DEX.
  - `app-legacy-debug.apk`: собирается без изменений в legacy SIP/RTP исходниках.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве (SIP-регистрация и установление вызова корректны).

## Ожидает реальной / ручной проверки
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.2`, `FIELD-1.5`, `FIELD-1.6` — оставшиеся проверки безопасности и отказа при TLS/SRTP Этапа 1.
- `FIELD-2.1` .. `FIELD-2.4` — Этап 2 (двусторонний голос GSM → SIP и SIP → GSM на PCMA/PCMU и G.722, проверка 10-секундной телеметрии `AudioTrack` / `GsmAudioPort` / `rtp(...)`, замер задержки SIP → GSM против эталона, два последовательных звонка подряд через Qualcomm HAL drain, 30-минутный звонок без нарастания задержки).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `stage1_audio_mode` и `stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Собрать и установить обновлённый `pjsipDebug` APK (или Magisk ZIP) на Poco X3 NFC и прогнать `FIELD-2.1`..`FIELD-2.4` (двусторонний голос, задержка, последовательные звонки, 30-минутный звонок).
2. После подтверждения голоса на устройстве перейти к Этапу 3 (полные сценарии вызовов, RFC-матрица, DTMF RFC 4733, hold/re-INVITE/UPDATE, RTP-таймаут, восстановление после сбоев).
