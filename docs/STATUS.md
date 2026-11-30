# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`), Этап 2 (`2.1`..`2.4` — `GsmAudioEngine`, `PlaybackPacer`, двусторонний GSM↔SIP звук через `GsmAudioPort` 8/16 кГц, Qualcomm HAL drain, 10-секундная телеметрия, авто-назначение Default Dialer через root, привязка `localIp`, полные имена SIP-заголовков `use_compact_form = PJ_FALSE`) и **Этап 3 (`3.1` — полные сценарии вызовов, RFC-маппинг причин разрыва GSM, `STATE_DISCONNECTING` + 250 мс GSM watchdog, 30 с / 70 с таймеры и `183` early media, hold-aware 30 с RTP-таймаут, явные Session Timers RFC 4028 и audio-only guard на `re-INVITE`/`UPDATE`, расширенные тесты DTMF RFC 4733, восстановление Wi-Fi при сохранении IP, `docs/RFC_MATRIX.md`)** завершены (`DONE`). Режим по умолчанию в `pjsip` flavor — `Stage1AudioMode.GSM_BRIDGE`.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** нет открытых кодовых задач в Этапе 3; проект готов к полевой проверке Этапов 2–3 на Poco X3 NFC (`surya`) и переходу к Этапу 4 (INI-конфигурация, атомарный reload, файловые логи, служебная Activity).
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** отсутствуют для кодовой и сборочной части; для полевых замеров и приёмки Этапов 2–3 требуется физический Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`69` управляемых файлов, UTF-8 без BOM, строгие LF/CRLF, архитектурные границы `pjsip` vs `legacy` vs `sip.engine`, закрепление PJPROJECT `2.18` @ `bd4a7189`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.64 s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:` без 1-буквенных `v:/f:/t:/i:/l:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz` через конференц-мост PJMEDIA, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS — собраны `libpjsua2.so` (`5.3 MB` в APK, uncompressed) и `libc++_shared.so` (`1.3 MB`, uncompressed).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest --no-daemon`):** PASS (0 предупреждений в новом/изменённом коде):
  - `testPjsipDebugUnitTest`: **89/89** (`PjCallOrchestratorTest=14`, `GsmAudioDspTest=10`, `PlaybackPacerTest=6`, `AudioHalDrainParserTest=5`, `RtpInactivityMonitorTest=7`, `GsmDisconnectSipMapperTest=6`, `DtmfTimestampTrackerTest=6`, `SipHeaderParserTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=5`, `CallMediaReadinessTrackerTest=3`, `RegistrationBackoffPolicyTest=2`, `DtmfTest=13`);
  - `testLegacyDebugUnitTest`: **57/57** (`PcmaCodecTest=3`, `DtmfTest=13`, `DefaultDialerHelperTest=5`, и все общие тесты `sip.engine`, включая `GsmDisconnectSipMapperTest=6` и `RtpInactivityMonitorTest=7`).
- **Сборка APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS (обе сборки успешно завершены в Docker; `app-pjsip-debug.apk` без legacy SIP/RTP классов, `app-legacy-debug.apk` без изменений в legacy SIP/RTP исходниках).
- **Матрица соответствия RFC:** создана и синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный звонок SIP → GSM с FreeSWITCH (`172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён пользователем после назначения приложения звонилкой по умолчанию (по `pcap` + `pjsip.log` SIP-сигналинг корректен по RFC 3261).

## Ожидает реальной / ручной проверки
- Полевая проверка хотфиксов `2.3`–`2.4` на Poco X3 NFC (самовосстановление Default Dialer через root на чистом запуске / после перезагрузки, публикация Wi-Fi `localIp` сразу при старте и полные имена SIP-заголовков в пакетах).
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.2`, `FIELD-1.5`, `FIELD-1.6` — оставшиеся проверки безопасности и отказа при TLS/SRTP Этапа 1.
- `FIELD-2.1` .. `FIELD-2.4` — Этап 2 (двусторонний голос GSM → SIP и SIP → GSM на PCMA/PCMU и G.722, проверка 10-секундной телеметрии `AudioTrack` / `GsmAudioPort` / `rtp(...)`, замер задержки SIP → GSM против эталона, два последовательных звонка подряд через Qualcomm HAL drain, 30-минутный звонок без нарастания задержки).
- `FIELD-3.1` .. `FIELD-3.4` — Этап 3 (отмена до ответа `CANCEL`/отбой, маппинг занят/отклонён/несуществующий номер `486`/`603`/`404`, автоповторы при отсутствии `180`/`183`, `183` early media → `200 OK`, hold/resume с MOH и смена кодека по `re-INVITE`/`UPDATE` без `m=text`, Session Timers на долгом звонке, DTMF RFC 4733 на реальном IVR включая повторы, 30 с RTP-таймаут на активном звонке vs отсутствие разрыва на hold, восстановление Wi-Fi с сохранением IP и после перезапуска FreeSWITCH).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `stage1_audio_mode` и `stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Установить обновлённый `pjsip` APK (или Magisk ZIP) на Poco X3 NFC и прогнать полевые сценарии `FIELD-2.1`..`FIELD-2.4` и `FIELD-3.1`..`FIELD-3.4` вместе с хотфиксами `2.3`–`2.4`.
2. Перейти к Этапу 4 (`4.1`): INI-конфигурация, атомарное перечитывание, файловые логи с ротацией и служебная Activity вместо обычного GUI.
