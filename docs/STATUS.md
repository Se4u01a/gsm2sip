# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`) и Этап 2 (`2.1`, `2.2` — `GsmAudioEngine`, `PlaybackPacer`, реальный двусторонний GSM↔SIP звук через `GsmAudioPort` 8/16 кГц, Qualcomm HAL drain, 10-секундная телеметрия; `2.3` — полевой хотфикс авто-назначения Default Dialer через root, привязки `localIp` в PJSIP и защиты от устаревшего `srtp_enabled`; `2.4` — полные имена SIP-заголовков вместо 1-буквенной компактной формы `use_compact_form = PJ_FALSE`) завершены (`DONE`). Режим по умолчанию в `pjsip` flavor — `Stage1AudioMode.GSM_BRIDGE`.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** пересборка и проверка обновлённого `pjsipDebug` APK на Xiaomi Poco X3 NFC + FreeSWITCH 1.10.12 (`FIELD-2.1`..`FIELD-2.4` + подтверждение авто-назначения Default Dialer и старта сразу с Wi-Fi `localIp`); при готовности — переход к Этапу 3.
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** отсутствуют для кодовой и сборочной части; для полевых замеров задержки и 30-минутного звонка требуется физический Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`64` управляемых файла, UTF-8 без BOM, строгие LF/CRLF, архитектурные границы `pjsip` vs `legacy` vs `sip.engine`, закрепление PJPROJECT `2.18` @ `bd4a7189`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.63 s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:` без 1-буквенных `v:/f:/t:/i:/l:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz` через конференц-мост PJMEDIA, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS — собраны `libpjsua2.so` (`5.3 MB` в APK, uncompressed) и `libc++_shared.so` (`1.3 MB`, uncompressed).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest`):** PASS (0 предупреждений в новом/изменённом коде):
  - `testPjsipDebugUnitTest`: **66/66** (`GsmAudioDspTest=10`, `PlaybackPacerTest=6`, `AudioHalDrainParserTest=5`, `PjCallOrchestratorTest=8`, `DefaultDialerHelperTest=5`, `SipHeaderParserTest=6`, `SipConfigValidatorTest=6`, `RegistrationBackoffPolicyTest=2`, `DtmfTimestampTrackerTest=3`, `CallMediaReadinessTrackerTest=2`, `DtmfTest=13`);
  - `testLegacyDebugUnitTest`: **40/40** (`PcmaCodecTest=3`, `DtmfTest=13`, `DefaultDialerHelperTest=5`, и общие тесты `sip.engine`).
- **Сборка APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS (обе сборки успешно завершены в Docker; `app-pjsip-debug.apk` без legacy SIP/RTP классов, `app-legacy-debug.apk` без изменений в legacy SIP/RTP исходниках).

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный звонок SIP → GSM с FreeSWITCH (`172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён пользователем после назначения приложения звонилкой по умолчанию (по `pcap` + `pjsip.log` SIP-сигналинг корректен по RFC 3261).

## Ожидает реальной / ручной проверки
- Полевая проверка хотфиксов `2.3`–`2.4` на Poco X3 NFC (самовосстановление Default Dialer через root на чистом запуске / после перезагрузки, публикация Wi-Fi `localIp` сразу при старте и полные имена SIP-заголовков в пакетах).
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.2`, `FIELD-1.5`, `FIELD-1.6` — оставшиеся проверки безопасности и отказа при TLS/SRTP Этапа 1.
- `FIELD-2.1` .. `FIELD-2.4` — Этап 2 (двусторонний голос GSM → SIP и SIP → GSM на PCMA/PCMU и G.722, проверка 10-секундной телеметрии `AudioTrack` / `GsmAudioPort` / `rtp(...)`, замер задержки SIP → GSM против эталона, два последовательных звонка подряд через Qualcomm HAL drain, 30-минутный звонок без нарастания задержки).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `stage1_audio_mode` и `stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Установить обновлённый `pjsipDebug` APK (или Magisk ZIP) на Poco X3 NFC и проверить авто-назначение Default Dialer, старт с Wi-Fi `localIp` и сценарии `FIELD-2.1`..`FIELD-2.4` (двусторонний голос, задержка, последовательные звонки, 30-минутный звонок).
2. После подтверждения голоса на устройстве перейти к Этапу 3 (полные сценарии вызовов, RFC-матрица, DTMF RFC 4733, hold/re-INVITE/UPDATE, RTP-таймаут, восстановление после сбоев).
