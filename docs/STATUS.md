# Status — gsm2sip (2026-12-01)

## Быстрое восстановление контекста (Handover)
- **Текущий релиз-кандидат:** локальный pre-release **`v1.5.0-rc.1`** (`versionCode = 458`, `app/build.gradle.kts`; `magisk/module.prop` не изменялся; собраны локальные release-артефакты `gateway.apk` и `gateway-magisk.zip`, без `git push`).
- **Последний этап реализации:** `R4.1` (`DONE`, 2026-12-01) — устранены все 8 подтверждённых замечаний ревью [R4](CODE_REVIEW_R4.md) (`R4-01`..`R4-08`: 3 × P1, 4 × P2, 1 × P3) в конвертере XML→INI, доставке `push-config.sh` + правах `100755`, обработке терминального отказа GSM-аудио и отказа подключения медиа PJMEDIA, трассировке SIP (`consoleLevel = 4`), восстановлении статуса `ConfigReloadController` на `NoChange` и live-телеметрии `audio.audio_diag`, с постоянными регрессионными автотестами (+2 Python, +10 Kotlin/Robolectric) и новым инвариантом `check_scripts_and_git_modes`.
- **Предыдущий этап:** `5.1` (`DONE`, 2026-12-01) — кодовая очистка до единственного стека **PJSIP 2.18** (удалены `linux/`, flavor `legacy` и заменённый legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI код).
- **Текущая фаза:** все этапы реализации `1`–`5.1` и ревью-циклы `R2`, `R3.1`, `R4.1` завершены и покрыты автотестами. Открыта только итоговая полевая приёмка **`5.2`** на физическом Poco X3 NFC + FreeSWITCH 1.10.12.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary`
- **Открытые проблемы:** кодовых блокеров нет; полевая верификация на реальном Poco X3 NFC + FreeSWITCH (`5.2`, а также реальный нерутованный `adbd` + Magisk для `tools/push-config.sh` и живые логи `sip_trace` / `audio_diag`) ожидает физического устройства.

## Реализовано и покрыто автотестами (фактически запущено и пройдено в `R4.1`)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`104` управляемых файла; UTF-8 без BOM, строгие LF/CRLF, чистота ASCII в `.ps1`, чистота доменных пакетов `sip.engine` + `config` + `logging` без `android.*`/`org.pjsip.*`, изоляция `org.pjsip.*` в `app/src/pjsip/`, Stage 5 инвариант отсутствия `linux/`, `app/src/legacy/`, `app/src/testLegacy/`, всех удалённых legacy SIP/RTP/STUN/codec файлов и заглушки `callagent.pro` в `GatewayService.kt`, инвариант `check_scripts_and_git_modes` — Git-индекс `100755` на всех 7 исполняемых скриптах и передача root-команд в `tools/push-config.sh` через stdin `shell -T su <<`, закрепление PJPROJECT `2.18` @ `bd4a7189`, валидация структуры `docs/gateway.ini.example`).
- **Python unit-тесты утилит (`.\tools\Dev.ps1 test-tools` / `check`):** PASS (`5/5` в `tools/test_ini_from_android_xml.py` — канонические ключи сверены напрямую с `GatewayIniValidator.kt` `ALLOWED_KEYS`, ограничение `agent_vol_step` в `[-3, 3]` с предупреждением, отбрасывание `codec`/`call_monitor`/заглушек `+49123123123123` и `49123123123123`/MMI-номеров, экранирование спецсимволов в пароле, маскирование секретов в stdout, защита `--force`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 + проверка shell-скриптов (Docker Linux):** PASS (`ctest --test-dir native/build-linux --output-on-failure` `3/3` за `1.65 s` + `bash -n build.sh tools/push-config.sh` + функциональный прогон `tools/push-config.sh` со stub-`adb` — подтверждены единый root-shell через stdin `adb shell -T su` для установки и reload, флаги `--serial` и `--no-reload`, режим `100755` в `git ls-files -s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow:` без `MESSAGE`), полные имена SIP-заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:`), кодеки (`PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), `TestEndpoint::onAudioMediaOpCompleted` (`PJMEDIA_CONF_OP_CONNECT_PORTS` == `PJ_SUCCESS`), отказ `pjsua_conf_connect(port8k, 9999) == PJ_EINVAL`, ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz`, корректный `onUnload`.
- **Android `arm64-v8a` нативная сборка (`native/build-pjsip.sh --target=android`):** PASS (`app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` + `libc++_shared.so`; C++-слой в `5.1`/`R4.1` не менялся).
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary`):** PASS (`BUILD SUCCESSFUL` за `57s`, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 предупреждений компилятора):
  - `testPjsipDebugUnitTest`: **169/169** в 27 тест-классах (`PjCallOrchestratorTest=29`, `ConfigReloadControllerTest=10`, `GsmAudioDspTest=10`, `PlaybackPacerTest=8`, `RtpInactivityMonitorTest=8`, `GatewayIniParserAndValidatorTest=7`, `GsmAudioEngineLifecycleTest=7`, `PjSipEngineSupportTest=7`, `SipHeaderParserTest=7`, `AudioHalDrainParserTest=6`, `DtmfTest=6`, `DtmfTimestampTrackerTest=6`, `GsmDisconnectSipMapperTest=6`, `MixerCommandSerializerTest=6`, `SipConfigValidatorTest=6`, `DefaultDialerHelperTest=6`, `NetworkRecoveryTrackerTest=5`, `CallMediaReadinessTrackerTest=4`, `LogRedactorAndFileWriterTest=4`, `GatewayConfigManagerTest=3`, `GsmSimSelectionTest=3`, `TransliterateTest=3`, `RegistrationBackoffPolicyTest=2`, `RootShellTest=2`, `ServiceMainActivityTest=5`, `SharedPrefsMigratorTest=2`, `GatewayLogSipTraceTest=1`).
  - Прирост в `R4.1` (`155 -> 165`, `+10` тестов и `+1` класс `GatewayLogSipTraceTest`): сквозной прогон реального `tools/ini-from-android-xml.py` через `GatewayIniValidator` (`R4-01`), терминальный отказ `GSM-Play` и разрыв обоих плеч + безопасность позднего callback старой сессии (`R4-03`), разрыв обоих плеч при `onCallMediaConnectFailed` до моста и во время активного звонка (`R4-04`), проверка `PJSIP_CONSOLE_LEVEL == 4` + классификатора SIP RX/TX + Robolectric-проверка `GatewayLog.sipTrace` в `logcat` и `files/logs/gateway.log` (`R4-05`), восстановление `lastError == null` и статуса `OK`/`PENDING_RELOAD`/`AUTOCONNECT_OFF` на `NoChange` (`R4-06`), live-переключение `audio.audio_diag` с сохранением обязательной строки `AUDIO:` (`R4-08`).
- **Сборка и верификация APK (`assemblePjsipDebug`, `assemblePjsipRelease`):** PASS для обоих артефактов:
  - `app/build/outputs/apk/pjsip/debug/app-pjsip-debug.apk` (`13M`): `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтверждает `0` legacy SIP/RTP/STUN/codec классов;
  - `app/build/outputs/apk/pjsip/release/app-pjsip-release.apk` / `gateway.apk` (`12M`, `versionCode=458`, `versionName=1.5.0-rc.1`): `debuggable=false`, `android:extractNativeLibs=false`, `zipalign -c 4` OK, `apksigner verify` (v2) OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтверждает `0` legacy SIP/RTP/STUN/codec классов; SHA-256 `de62894be40f488adb4b105e12f04124e7876a43726b1ad7acced8deaa780f62`;
  - `gateway-magisk.zip` (`8.9M`): `unzip -t` OK, встроенный `system/priv-app/Gateway/Gateway.apk` побитно совпадает с `gateway.apk`; SHA-256 `deb1eb0188857d46dfd17a402cab046a2ad4bf7b60608434dd50452f26707fe4`.
- **Матрица соответствия RFC:** синхронизирована с кодом и PJSIP 2.18 в `docs/RFC_MATRIX.md`.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве.
- Реальный исходящий звонок SIP → GSM с FreeSWITCH (`6f1b08ad`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`, `X-GSM-Forward`) подтверждён по PCAP: полные имена SIP-заголовков (`2.4`), чистый `PCMA/8000` (0% потерь), полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`), штатный `BYE sip:mod_sofia@172.16.10.113:5160` -> `200 OK`.
- Полевые прогоны после `5.1` и `R4.1` ещё не выполнялись; физическое устройство и FreeSWITCH в этой задаче не использовались.

## Ожидает реальной / ручной проверки (Этап `5.2` на Poco X3 NFC + FreeSWITCH 1.10.12)
- **Итоговая приёмка Этапа `5.2` (ТЗ §5.2):**
  - `FIELD-5.1`: 100 последовательных вызовов подряд (смешанные GSM → SIP и SIP → GSM, PCMA/PCMU/G.722, короткие и длительные) без крашей, зависаний и утечек памяти/дескрипторов.
  - `FIELD-5.2`: непрерывный 30-минутный голосовой вызов без деградации звука, нарастания задержки (`unplayedMs` стабильно в целевом диапазоне) и ложных разрывов.
  - `FIELD-5.3`: 72-часовой суточный прогон (стабильная регистрация, периодические звонки, контроль RSS/FD/потоков, ротация `files/logs/gateway.log[.1..N]` строго в пределах бюджета).
  - `FIELD-5.4`: 10 последовательных перезагрузок (`adb reboot`) без касания экрана — автоматический запуск через `BOOT_COMPLETED` → root `am start` → `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE`, сохранение роли Default Dialer, регистрация и прохождение вызова со звуком.
  - `FIELD-5.5`: восстановление регистрации после потери/возврата Wi-Fi (включая возврат того же IP) и перезапуска FreeSWITCH ≤ 6 минут; медианная задержка SIP → GSM сравнима с эталоном или лучше.
- **Открытые полевые проверки Этапов 0–4, R3 и R4 (выполняются совместно с `5.2`):**
  - `FIELD-0.3` / `FIELD-0.4` (эталон задержки, откат Magisk ZIP);
  - `FIELD-1.2`, `FIELD-1.5` (отказ при TLS/SRTP, фильтр `403`/`405`/`603`/`484`);
  - `FIELD-2.1` .. `FIELD-2.4` (двусторонний голос PCMA/G.722, 10-с телеметрия `AUDIO:` + live `AUDIO-DIAG:` при `audio.audio_diag=true`, подряд два звонка через HAL drain);
  - `FIELD-3.1` .. `FIELD-3.4` + `3.3` (коды отбоя GSM, `183` early media, hold/MOH, `re-INVITE`/`UPDATE`, DTMF IVR `555`, 30 с RTP-таймаут активный vs hold, ранний `GSM-Capt` ~200–270 мс);
  - `FIELD-4.1` .. `FIELD-4.4` + чек-лист R3/R4 (миграция `SharedPreferences` → `gateway.ini`, оффлайн-конвертер `tools/ini-from-android-xml.py`, доставка `./tools/push-config.sh` через обычный нерутованный `adbd` + Magisk с проверкой UID:GID/`0600`/`restorecon`, 5 сценариев reload вкл. `A -> B -> C`, смешанные live/deferred правки и возврат идентичного INI после `CONFIG_ERROR`, ротация и обрезка логов при `updatePolicy`, живой `logging.sip_trace=true` в `logcat`/`gateway.log` с маскированием, таймаут `RootShell`, выбор SIM из INI).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- Диагностические режимы Этапа 1 (`tone`/`loopback`/`silence` через `[media].stage1_audio_mode` / `[media].stage1_sip_only`) сохранены для отладки, но по умолчанию используется `GSM_BRIDGE`.

## Следующие шаги
1. Собрать Magisk ZIP для физического устройства (`SKIP_INSTALL=1 ./build.sh release`), подготовить `gateway.ini` (при необходимости конвертировать из `shared_prefs/gateway.xml` через `python3 tools/ini-from-android-xml.py`) и доставить на Poco X3 NFC через `./tools/push-config.sh`.
2. Выполнить итоговую полевую приёмку **`5.2`** (`FIELD-5.1`..`FIELD-5.5` и открытые сценарии `FIELD-3.x`/`4.x`/R3/R4) на Poco X3 NFC + FreeSWITCH 1.10.12 и зафиксировать результаты в `docs/STATUS.md` и `docs/JOURNAL.md`.
