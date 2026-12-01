# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Последняя проверка:** `R3` (`DONE`, 2026-12-01) — [ревью на ошибки](CODE_REVIEW_2026-12-01.md): 8 замечаний (2 × P1, 6 × P2), без исправления рабочего кода. Перед полевой приёмкой нужны отдельные исправления; прежние отметки `DONE` этапов отражают реализацию и исторические проверки, а не отсутствие обнаруженных дефектов.
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`), Этап 2 (`2.1`..`2.4`), Этап 3 (`3.1` + `3.2` + `R2` + `3.3`) и **Этап 4 (`4.1`)** завершены (`DONE`). Следующий шаг — устранение замечаний R3 и полевая приёмка Этапов 3–4 на физическом устройстве, затем Этап 5 (`5.1` — удаление `linux/` и заменённого legacy SIP/RTP-кода после приёмки).
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Последняя завершённая задача:** `4.1` (`DONE`) — INI-конфигурация (`/data/user/0/com.callagent.gateway/files/config/gateway.ini`, `0600`), 5-режимный безопасный атомарный reload (`FileObserver` + debounce `300 ms` + SHA-256 + `ACTION_RELOAD_CONFIG`), ротируемые файловые логи с маскированием секретов (`files/logs/gateway.log[.1..N]`), минимальная headless/read-only служебная `MainActivity` для `pjsip`-флейвора (legacy GUI перенесён в `app/src/legacy/`), операторский скрипт `tools/push-config.sh` и шаблон `docs/gateway.ini.example`.
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Открытые проблемы:** замечания `R3-01`..`R3-08` из отчёта ревью ещё не исправлены; приоритетны зависание очистки root-shell и выбор исходящей SIM из старых preferences. Сборочные проверки проходят. Полевые проверки Этапов 3–4 на физическом Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12 ожидают прогона на устройстве.

### Повторная проверка в R3 (2026-12-01)
- **Покрыто автотестами / фактически запущено:** Windows `check` — PASS (97 управляемых файлов с отчётом, CTest 2/2); Docker Linux CTest — PASS (3/3); Kotlin-тестовые задачи повторно выполнены с `--rerun` — PASS (145/145 pjsip, 87/87 legacy, 0 failures/errors/skipped).
- **Диагностические воспроизведения:** 8/8 дополнительных JVM/Robolectric-проб и Linux/inotify-проба (3 повтора) подтвердили ошибочные состояния. Это подтверждения дефектов, не регрессионные проверки исправлений. Подробности и границы доказательства — в отчёте R3.
- **Подтверждено в реальном / ручном прогоне R3:** новых полевых подтверждений нет; телефон и FreeSWITCH не использовались.
- **Ожидает ручной проверки после исправлений:** таймаут root-shell, настройка двух SIM только через INI, отказ аудио, последовательные reload, входящий GSM-вызов во время HAL drain, отсутствие цикла FileObserver, live-поля и сокращение размера логов.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`96` управляемых файлов, UTF-8 без BOM, строгие LF/CRLF, чистота доменных пакетов `sip.engine` + `config` + `logging` без `android.*`/`org.pjsip.*`, архитектурные границы `pjsip` vs `legacy`, закрепление PJPROJECT `2.18` @ `bd4a7189`, валидация структуры `docs/gateway.ini.example`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.64 s`, подтверждено в `R2`, C++-код в `3.3`–`4.1` не изменялся):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), `TestEndpoint::onAudioMediaOpCompleted` (`PJMEDIA_CONF_OP_CONNECT_PORTS` == `PJ_SUCCESS`), отказ `pjsua_conf_connect(port8k, 9999) == PJ_EINVAL`, ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz`, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS (`app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` + `libc++_shared.so`; C++-слой в `3.3`–`4.1` не менялся).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary`):** PASS (`BUILD SUCCESSFUL` за `1m 29s`, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **145/145** (`PjCallOrchestratorTest=22`, `DtmfTest=13`, `GsmAudioDspTest=10`, `PlaybackPacerTest=8`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `GatewayIniParserAndValidatorTest=6`, `PjSipEngineSupportTest=6`, `AudioHalDrainParserTest=6`, `GsmDisconnectSipMapperTest=6`, `DtmfTimestampTrackerTest=6`, `SipConfigValidatorTest=6`, `MixerCommandSerializerTest=6`, `ConfigReloadControllerTest=5`, `DefaultDialerHelperTest=5`, `NetworkRecoveryTrackerTest=5`, `GsmAudioEngineLifecycleTest=5`, `CallMediaReadinessTrackerTest=4`, `LogRedactorAndFileWriterTest=3`, `SharedPrefsMigratorTest=2`, `GatewayConfigManagerTest=2`, `ServiceMainActivityTest=2`, `RegistrationBackoffPolicyTest=2`);
  - `testLegacyDebugUnitTest`: **87/87** (`DtmfTest=13`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `GatewayIniParserAndValidatorTest=6`, `DtmfTimestampTrackerTest=6`, `GsmDisconnectSipMapperTest=6`, `MixerCommandSerializerTest=6`, `SipConfigValidatorTest=6`, `ConfigReloadControllerTest=5`, `DefaultDialerHelperTest=5`, `NetworkRecoveryTrackerTest=5`, `CallMediaReadinessTrackerTest=4`, `LogRedactorAndFileWriterTest=3`, `PcmaCodecTest=3`, `LogRedactorAndFileWriterTest` + `SharedPrefsMigratorTest=2`, `RegistrationBackoffPolicyTest=2`).
- **Сборка и верификация APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS:
  - `app-pjsip-debug.apk`: `android:extractNativeLibs=false`, `zipalign -c -v 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтверждает наличие Stage 4 классов (`GatewayIniParser`, `ConfigReloadController`, `LogRedactor`, `RotatingFileLogWriter`, `GatewayConfigManager`, `GatewayLog`) и `0` legacy SIP/RTP классов (`SipClient`, `SipCall`, `RtpSession`, `Srtp`, `StunClient`, `CallOrchestrator`);
  - `app-legacy-debug.apk`: собран без изменений legacy SIP/RTP и с оригинальным GUI `MainActivity` в `app/src/legacy/`.
- **Матрица соответствия RFC:** синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный исходящий звонок SIP → GSM с FreeSWITCH (`6f1b08ad`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён по PCAP: полные имена SIP-заголовков (`2.4`), чистый `PCMA/8000` (0% потерь), полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`), штатный `BYE sip:mod_sofia@172.16.10.113:5160` -> `200 OK`.

## Ожидает реальной / ручной проверки
- **Полевая проверка `4.1` (Этап 4) на Poco X3 NFC:**
  - `FIELD-4.1`: однократная миграция существующих `SharedPreferences("gateway")` -> `files/config/gateway.ini` (`0600`, без `codec`/`call_monitor`), отсутствие потерь `SmsStore`/`SmsOutbox`/`CallLogStore`, и доставка нового INI через `tools/push-config.sh` с сохранением UID:GID, `0600` и SELinux-контекста.
  - `FIELD-4.2`: 5 сценариев reload (невалидный INI на старте → режим ожидания + автозапуск при исправлении; невалидный INI в работе → сохранение активного конфига; правка во время активного звонка → отложенное применение сразу после `IDLE` без разрыва звонка; недоступный SIP-сервер → без отката).
  - `FIELD-4.3`: ротируемые файловые логи `files/logs/gateway.log[.1..N]` (`0600`, формат `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`, соблюдение лимита `max_file_size_kb * max_files`, отсутствие паролей / Digest / SRTP / текста SMS даже при `sip_trace = true`).
  - `FIELD-4.4`: headless `MainActivity` в `pjsip`-флейворе (отсутствие интерактивных элементов legacy GUI, успешный автозапуск после `adb reboot` через `BOOT_COMPLETED` -> root `am start` с `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` и сохранением роли Default Dialer).
- **Полевая проверка `3.2` + `R2` + `3.3` на Poco X3 NFC:** время до первого живого кадра `VOICE_DOWNLINK` в записи (ожидаемо ~200–270 мс вместо 874 мс + строка `GsmAudioEngine init timing:` в `logcat`), входящий GSM → SIP и исходящий SIP → GSM вызовы, отмена SIP до ответа, отложенное восстановление Wi-Fi во время вызова, микшер `GsmMixer` без гонок на SM6150, `403 Forbidden` на MMI-кодах, MOH на remote hold.
- Полевая проверка хотфикса `2.3` (самовосстановление Default Dialer через root на чистом запуске / после перезагрузки, публикация Wi-Fi `localIp` сразу при старте).
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.2`, `FIELD-1.5`, `FIELD-1.6` — оставшиеся проверки безопасности и отказа при TLS/SRTP Этапа 1.
- `FIELD-2.1` .. `FIELD-2.4` — Этап 2 (двусторонний голос GSM → SIP и SIP → GSM на PCMA/PCMU и G.722, 10-секундная телеметрия, замер задержки, два последовательных звонка подряд через Qualcomm HAL drain, 30-минутный звонок).
- `FIELD-3.1` .. `FIELD-3.4` — Этап 3 (полные сценарии вызовов, DTMF RFC 4733, hold/resume, re-INVITE/UPDATE, Session Timers, RTP-таймаут, восстановление Wi-Fi и FreeSWITCH).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `[media].stage1_audio_mode` / `[media].stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Отдельными задачами устранить замечания R3 с регрессионными тестами; начать с P1.
2. Собрать `gateway-magisk.zip` (`SKIP_INSTALL=1 ./build.sh release pjsip`) и прогнать полевые проверки Этапов 3–4 и R3 на физическом Poco X3 NFC (`FIELD-3.x`, `FIELD-4.1`..`FIELD-4.4`, замер задержки начала разговора `3.3`).
3. После приёмки Этапа 4 перейти к Этапу 5 (`5.1`): удаление `linux/` и legacy SIP/RTP-кода, 100 звонков, 30-минутный вызов, 72 ч стабильности и 10 перезагрузок.
