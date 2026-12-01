# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Последняя завершённая задача:** `R3.1` (`DONE`, 2026-12-01) — устранены все 8 замечаний [ревью R3](CODE_REVIEW_2026-12-01.md) (2 × P1: `R3-01`..`R3-02`, 6 × P2: `R3-03`..`R3-08`) с 14 постоянными регрессионными автотестами (`RootShellTest`, `GsmSimSelectionTest`, `PjCallOrchestratorTest`, `ConfigReloadControllerTest`, `GatewayConfigManagerTest`, `LogRedactorAndFileWriterTest`) и пересборкой APK обоих flavors.
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`), Этап 2 (`2.1`..`2.4`), Этап 3 (`3.1` + `3.2` + `R2` + `3.3`), **Этап 4 (`4.1`)** и исправления **`R3.1`** завершены (`DONE`). Следующий шаг — полевая приёмка Этапов 3–4 и сценариев R3 на физическом Poco X3 NFC + FreeSWITCH 1.10.12, затем Этап 5 (`5.1` — удаление `linux/` и заменённого legacy SIP/RTP-кода после приёмки).
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest --rerun testLegacyDebugUnitTest --rerun assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary`
- **Открытые проблемы:** открытых дефектов из ревью R3 в коде не осталось (все 8 закрыты и покрыты автотестами в `R3.1`). Полевые проверки Этапов 3–4 и R3 на физическом Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12 ожидают прогона на устройстве.

## Реализовано и покрыто автотестами (фактически запущено и пройдено в `R3.1`)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`100` управляемых файлов, включая `RootShell.kt`, `RootShellTest.kt` и `GsmSimSelectionTest.kt`; UTF-8 без BOM, строгие LF/CRLF, чистота доменных пакетов `sip.engine` + `config` + `logging` без `android.*`/`org.pjsip.*`, архитектурные границы `pjsip` vs `legacy`, закрепление PJPROJECT `2.18` @ `bd4a7189`, валидация структуры `docs/gateway.ini.example`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `ctest --test-dir native/build-linux --output-on-failure`):** PASS (`3/3` за `1.68 s`; C++-слой в `3.3`–`R3.1` не изменялся):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), `TestEndpoint::onAudioMediaOpCompleted` (`PJMEDIA_CONF_OP_CONNECT_PORTS` == `PJ_SUCCESS`), отказ `pjsua_conf_connect(port8k, 9999) == PJ_EINVAL`, ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz`, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS (`app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` + `libc++_shared.so`; C++-слой в `3.3`–`R3.1` не менялся).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest --rerun testLegacyDebugUnitTest --rerun assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary`):** PASS (`BUILD SUCCESSFUL` за `55s`, 0 failures/errors/skipped, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **159/159** (`PjCallOrchestratorTest=26`, `DtmfTest=13`, `GsmAudioDspTest=10`, `ConfigReloadControllerTest=8`, `PlaybackPacerTest=8`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `AudioHalDrainParserTest=6`, `DtmfTimestampTrackerTest=6`, `GatewayIniParserAndValidatorTest=6`, `GsmDisconnectSipMapperTest=6`, `MixerCommandSerializerTest=6`, `PjSipEngineSupportTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=5`, `GsmAudioEngineLifecycleTest=5`, `NetworkRecoveryTrackerTest=5`, `CallMediaReadinessTrackerTest=4`, `LogRedactorAndFileWriterTest=4`, `GatewayConfigManagerTest=3`, `GsmSimSelectionTest=3`, `RegistrationBackoffPolicyTest=2`, `RootShellTest=2`, `ServiceMainActivityTest=2`, `SharedPrefsMigratorTest=2`);
  - `testLegacyDebugUnitTest`: **91/91** (`DtmfTest=13`, `ConfigReloadControllerTest=8`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `DtmfTimestampTrackerTest=6`, `GatewayIniParserAndValidatorTest=6`, `GsmDisconnectSipMapperTest=6`, `MixerCommandSerializerTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=5`, `NetworkRecoveryTrackerTest=5`, `CallMediaReadinessTrackerTest=4`, `LogRedactorAndFileWriterTest=4`, `PcmaCodecTest=3`, `RegistrationBackoffPolicyTest=2`, `SharedPrefsMigratorTest=2`).
- **Постоянные регрессии `R3.1` (входят в прогон выше):**
  - `R3-01`: `RootShellTest` (2) — возврат по таймауту при блокирующем `BufferedReader.readLine()`, освобождение монитора, завершение процесса и последующая работа в новом shell; `destroy()` не зависает на заблокированном `readLine()`.
  - `R3-02`: `GsmSimSelectionTest` (3) — выбор SIM из INI без `SharedPreferences`, приоритет INI над устаревшими preferences + обновление при reload, сохранение legacy fallback.
  - `R3-03`: `PjCallOrchestratorTest` (+2) — полный teardown обоих плеч + `onError` + возврат в `IDLE` и восстановление `audioReady` при `start() == false` и при исключении из `start()`.
  - `R3-04` и `R3-07`: `ConfigReloadControllerTest` (+3) — дедупликация повторного reload во время in-flight `ApplyInitial`, сохранность более свежей правки `C` при завершении рестарта `B` (`A -> B -> C`), немедленное применение live-полей (`liveApplied`) внутри `DeferUntilIdle` при смешанных правках и коалесцировании.
  - `R3-05`: `PjCallOrchestratorTest` (+2) — `hasActiveOrPendingCall == true` во время ожидания HAL drain для `pendingIncomingGsm`, явный reject при `stop()`, публикация `IDLE` при раннем завершении pending-вызова.
  - `R3-06`: `GatewayConfigManagerTest` (+1) — фильтрация директории `ATTRIB` (`path == null`) и `.tmp`, отсутствие повторных `chmod`/изменений метаданных каталога при повторных `evaluateDiskConfig()`.
  - `R3-08`: `LogRedactorAndFileWriterTest` (+1) — немедленное соблюдение уменьшенного бюджета `maxFileSizeBytes * maxFiles` с обрезкой активного файла и архивов по границам строк UTF-8.
- **Сборка и верификация APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS:
  - `app-pjsip-debug.apk` (`13M`): `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтверждает `0` legacy SIP/RTP классов (`SipClient`, `SipCall`, `RtpSession`, `Srtp`, `StunClient`, `bridge/CallOrchestrator`);
  - `app-legacy-debug.apk`: собран без изменений legacy SIP/RTP и с оригинальным GUI `MainActivity` в `app/src/legacy/`.
- **Матрица соответствия RFC:** синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный исходящий звонок SIP → GSM с FreeSWITCH (`6f1b08ad`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён по PCAP: полные имена SIP-заголовков (`2.4`), чистый `PCMA/8000` (0% потерь), полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`), штатный `BYE sip:mod_sofia@172.16.10.113:5160` -> `200 OK`.
- Новых полевых прогонов после `R3.1` ещё не было; устройство и FreeSWITCH в этой задаче не использовались.

## Ожидает реальной / ручной проверки
- **Полевая проверка `R3.1` на Poco X3 NFC:** таймаут реального `su` в `RootShell` с восстановлением микшера/AppOps, настройка двух SIM только через INI и переназначение слотов на reload, отказ открытия аудио без залипания `BRIDGED`, последовательные reload `A -> B -> C` во время старта, входящий GSM-вызов во время HAL drain + reload/остановка, отсутствие самоподдерживающегося цикла `FileObserver`, немедленное применение live-полей (`logging.*`, `audio.agent_vol_step`) в смешанных правках во время звонка и немедленное соблюдение уменьшенного бюджета `files/logs/gateway.log*`.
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
1. Собрать `gateway-magisk.zip` (`SKIP_INSTALL=1 ./build.sh release pjsip`) и прогнать полевые проверки Этапов 3–4 и R3 на физическом Poco X3 NFC (`FIELD-3.x`, `FIELD-4.1`..`FIELD-4.4`, замер задержки начала разговора `3.3`, полевой чек-лист R3).
2. После приёмки Этапа 4 перейти к Этапу 5 (`5.1`): удаление `linux/` и legacy SIP/RTP-кода, 100 звонков, 30-минутный вызов, 72 ч стабильности и 10 перезагрузок.
