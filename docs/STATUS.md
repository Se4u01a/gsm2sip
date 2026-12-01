# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Последняя завершённая задача:** `5.1` (`DONE`, 2026-12-01) — выполнен кодовый объём Этапа 5 (ТЗ §4.5): перед удалением `linux/` перенесены полезные утилиты и тесты (`tools/ini-from-android-xml.py` + `tools/test_ini_from_android_xml.py`, `TransliterateTest.kt`, тест `DtmfTest.endWithoutBeginPlaysAsPulse`), удалены каталог `linux/`, flavor `legacy` (`app/src/legacy/`, `app/src/testLegacy/`) и заменённый legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI код, очищены `Dtmf.kt`, `GatewayService.kt`, `BootReceiver.kt`, `app/build.gradle.kts` и `build.sh`, добавлен Stage 5 инвариант в `tools/check_invariants.py`.
- **Текущая фаза / веха:** вся кодовая часть миграции на **PJSIP 2.18** (`1.1`..`1.3`, `R1`, `2.1`..`2.4`, `3.1`..`3.3`, `R2`, `4.1`, `R3`/`R3.1`, **`5.1`**) завершена (`DONE`). Единственный открытый пункт — **`5.2`** (`TODO`): итоговая полевая приёмка на физическом Xiaomi Poco X3 NFC (`surya`, LineageOS Android 15) + FreeSWITCH 1.10.12 (100 звонков, 30-минутный разговор, 72 ч стабильности, 10 перезагрузок, восстановление сети ≤ 6 мин, замер задержки).
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary`
- **Открытые проблемы:** открытых дефектов кода нет; все полевые проверки Этапов 3–5 и сценариев R3 на физическом Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12 ожидают прогона на устройстве (`5.2`).

## Реализовано и покрыто автотестами (фактически запущено и пройдено в `5.1`)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`102` управляемых файла; UTF-8 без BOM, строгие LF/CRLF, чистота ASCII в `.ps1`, чистота доменных пакетов `sip.engine` + `config` + `logging` без `android.*`/`org.pjsip.*`, изоляция `org.pjsip.*` в `app/src/pjsip/`, Stage 5 инвариант отсутствия `linux/`, `app/src/legacy/`, `app/src/testLegacy/`, всех удалённых legacy SIP/RTP/STUN/codec файлов и заглушки `callagent.pro` в `GatewayService.kt`, закрепление PJPROJECT `2.18` @ `bd4a7189`, валидация структуры `docs/gateway.ini.example`).
- **Python unit-тесты утилит (`.\tools\Dev.ps1 test-tools` / `check`):** PASS (`3/3` в `tools/test_ini_from_android_xml.py` — конвертация `shared_prefs/gateway.xml` → канонический 8-секционный `gateway.ini`, маскирование секретов на stdout, отбрасывание `codec`/`call_monitor`/заглушек, защита `--force`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `ctest --test-dir native/build-linux --output-on-failure`):** PASS (`3/3` за `1.63 s` + `bash -n build.sh` + `bash -n tools/push-config.sh`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), `TestEndpoint::onAudioMediaOpCompleted` (`PJMEDIA_CONF_OP_CONNECT_PORTS` == `PJ_SUCCESS`), отказ `pjsua_conf_connect(port8k, 9999) == PJ_EINVAL`, ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz`, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS (`app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` + `libc++_shared.so`; C++-слой в `5.1` не менялся).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary`):** PASS (`BUILD SUCCESSFUL` за `3m`, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **155/155** в 26 тест-классах (`PjCallOrchestratorTest=26`, `GsmAudioDspTest=10`, `ConfigReloadControllerTest=8`, `PlaybackPacerTest=8`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `AudioHalDrainParserTest=6`, `DtmfTest=6`, `DtmfTimestampTrackerTest=6`, `GatewayIniParserAndValidatorTest=6`, `GsmDisconnectSipMapperTest=6`, `MixerCommandSerializerTest=6`, `PjSipEngineSupportTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=5`, `GsmAudioEngineLifecycleTest=5`, `NetworkRecoveryTrackerTest=5`, `CallMediaReadinessTrackerTest=4`, `LogRedactorAndFileWriterTest=4`, `GatewayConfigManagerTest=3`, `GsmSimSelectionTest=3`, `TransliterateTest=3`, `RegistrationBackoffPolicyTest=2`, `RootShellTest=2`, `ServiceMainActivityTest=2`, `SharedPrefsMigratorTest=2`).
  - Разница с `R3.1` (`159 -> 155`): удалены 8 тестов для удалённых legacy-классов из `DtmfTest` (`Rfc4733`, `DtmfDetector`, `SipInfoDtmf`, `RtpPacket`), добавлены 4 перенесённых из `linux/tests/test_main.c` теста (`DtmfTest.endWithoutBeginPlaysAsPulse` + `TransliterateTest` × 3).
- **Сборка и верификация APK (`assemblePjsipDebug`, `assemblePjsipRelease`):** PASS для обоих артефактов:
  - `app/build/outputs/apk/pjsip/debug/app-pjsip-debug.apk` (`13M`): `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтверждает `0` legacy SIP/RTP/STUN/codec классов;
  - `app/build/outputs/apk/pjsip/release/app-pjsip-release.apk` (`12M`): `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтверждает `0` legacy SIP/RTP/STUN/codec классов.
- **Матрица соответствия RFC:** синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный исходящий звонок SIP → GSM с FreeSWITCH (`6f1b08ad`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён по PCAP: полные имена SIP-заголовков (`2.4`), чистый `PCMA/8000` (0% потерь), полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`), штатный `BYE sip:mod_sofia@172.16.10.113:5160` -> `200 OK`.
- Полевые прогоны после `5.1` ещё не выполнялись; физическое устройство и FreeSWITCH в этой задаче не использовались.

## Ожидает реальной / ручной проверки (Этап `5.2` на Poco X3 NFC + FreeSWITCH 1.10.12)
- **Итоговая приёмка Этапа `5.2` (ТЗ §5.2):**
  - `FIELD-5.1`: 100 последовательных вызовов подряд (смешанные GSM → SIP и SIP → GSM, PCMA/PCMU/G.722, короткие и длительные) без крашей, зависаний и утечек памяти/дескрипторов.
  - `FIELD-5.2`: непрерывный 30-минутный голосовой вызов без деградации звука, нарастания задержки (`unplayedMs` стабильно в целевом диапазоне) и ложных разрывов.
  - `FIELD-5.3`: 72-часовой суточный прогон (стабильная регистрация, периодические звонки, контроль RSS/FD/потоков, ротация `files/logs/gateway.log[.1..N]` строго в пределах бюджета).
  - `FIELD-5.4`: 10 последовательных перезагрузок (`adb reboot`) без касания экрана — автоматический запуск через `BOOT_COMPLETED` → root `am start` → `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE`, сохранение роли Default Dialer, регистрация и прохождение вызова со звуком.
  - `FIELD-5.5`: восстановление регистрации после потери/возврата Wi-Fi (включая возврат того же IP) и перезапуска FreeSWITCH ≤ 6 минут; медианная задержка SIP → GSM сравнима с эталоном или лучше.
- **Открытые полевые проверки Этапов 0–4 и R3 (выполняются совместно с `5.2`):**
  - `FIELD-0.3` / `FIELD-0.4` (эталон задержки, откат Magisk ZIP);
  - `FIELD-1.2`, `FIELD-1.5` (отказ при TLS/SRTP, фильтр `403`/`405`/`603`/`484`);
  - `FIELD-2.1` .. `FIELD-2.4` (двусторонний голос PCMA/G.722, 10-с телеметрия, подряд два звонка через HAL drain);
  - `FIELD-3.1` .. `FIELD-3.4` + `3.3` (коды отбоя GSM, `183` early media, hold/MOH, `re-INVITE`/`UPDATE`, DTMF IVR `555`, 30 с RTP-таймаут активный vs hold, ранний `GSM-Capt` ~200–270 мс);
  - `FIELD-4.1` .. `FIELD-4.4` + чек-лист R3 (миграция `SharedPreferences` → `gateway.ini`, `tools/push-config.sh`, 5 сценариев reload вкл. `A -> B -> C` и смешанные live/deferred правки, ротация и обрезка логов при `updatePolicy`, маскирование секретов, таймаут `RootShell`, выбор SIM из INI).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `[media].stage1_audio_mode` / `[media].stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Собрать Magisk ZIP для физического устройства (`SKIP_INSTALL=1 ./build.sh release`), подготовить `gateway.ini` (при необходимости конвертировать из `shared_prefs/gateway.xml` через `python3 tools/ini-from-android-xml.py`) и доставить на Poco X3 NFC через `./tools/push-config.sh`.
2. Выполнить итоговую полевую приёмку **`5.2`** (`FIELD-5.1`..`FIELD-5.5` и открытые сценарии `FIELD-3.x`/`4.x`/R3) на Poco X3 NFC + FreeSWITCH 1.10.12 и зафиксировать результаты в `docs/STATUS.md` и `docs/JOURNAL.md`.
