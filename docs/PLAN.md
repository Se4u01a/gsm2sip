# План разработки — gsm2sip (миграция SIP/RTP на PJSIP 2.18)

Единый источник правды по этапам, задачам, критериям приёмки и статусам (`TODO`, `IN_PROGRESS`, `BLOCKED`, `DONE`).
Основа: `gsm2sip ТЗ на прототип GSM↔SIP-шлюза` и `gsm2sip переход на PJSIP — проект и план`, базовая ветка `pulpoff/gsm2sip` @ `535c4a6`.

---

## Этап 0 — Полевые замеры и проверка отката (на телефоне, без правок кода)

### 0.1. Эталон, замер задержки, откат и перезагрузка на Poco X3 NFC
- **Статус:** `TODO` (ручные полевые работы на устройстве заказчика, код не меняется)
- **Цель:** снять эталонный лог (`Capture: source=...`, звуковые команды), задержку SIP → GSM, проверить причину пачек RTP (Wi-Fi power save), проверить откат Magisk ZIP и 3 перезагрузки без касания телефона.
- **Критерии приёмки:**
  - сохранены эталонный лог, захваты на телефоне/сервере и медианная задержка SIP → GSM;
  - проверен откат прежним ZIP модуля;
  - пройдены 3 перезагрузки с автоматическим восстановлением регистрации и звука.

---

## Этап 1 — Инженерный каркас и прототип PJSIP без GSM-звука

### 1.1. Инженерный каркас, документация, инварианты и Docker-окружение
- **Статус:** `DONE`
- **Цель:** настроить воспроизводимую проверку (`check`), быстрые авто-инварианты, pre-commit хук, документацию (`AGENTS.md`, `docs/`) и Docker-окружение для сборки PJSIP 2.18 / Linux-тестов / Android APK.
- **Изменения:**
  - заполнена карта проекта в `AGENTS.md`;
  - актуализированы `docs/PLAN.md`, `docs/ARCHITECTURE.md`, `docs/TESTING.md`, `docs/STATUS.md`, `docs/JOURNAL.md`;
  - созданы `tools/check_invariants.py`, `tools/Dev.ps1`, `.githooks/pre-commit`, `native/Dockerfile`;
  - настроены `.gitattributes` и `.gitignore`.
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` проходит без ошибок и предупреждений;
  - `python tools/check_invariants.py` выполняется < 1 с и проходит чисто;
  - `.githooks/pre-commit` подключён через `core.hooksPath`;
  - исходники legacy-стека не изменены.

### 1.2. Нативный C++-слой и сборка PJSIP 2.18 (`FrameQueue`, `GsmAudioPort`, SIP-фильтр, JNI, `build-pjsip.sh`)
- **Статус:** `DONE`
- **Зависимости:** `1.1`
- **Цель:** реализовать воспроизводимую сборку PJSIP 2.18 (`bd4a7189`), lock-free SPSC-очереди кадров PCM 20 мс, `GsmAudioPort` для PJMEDIA (8/16 кГц), модуль-фильтр SIP (`PJSIP_MOD_PRIORITY_TSX_LAYER - 1`) и JNI-мост, линкуемый в единую `libpjsua2.so`, с автотестами.
- **Изменения:**
  - `native/config_site.h` (G.711/G.722, resample ON, без видео, без TLS/SRTP, `PJMEDIA_SDP_NEG_PREFER_REMOTE_CODEC_ORDER=1`);
  - `native/src/frame_queue.hpp` (SPSC lock-free без `pjlib`, тишина при пустой очереди, поколения, контроль clock drift со сбросом тихого кадра, счётчики и флаг `wasEmpty`);
  - `native/src/sip_filter_policy.hpp` и `native/src/sip_filter.cpp` (403 stateless не с IP сервера, молчаливое поглощение чужого ACK, 405 с `Allow` без `MESSAGE` на входящий `MESSAGE`, вычищение `MESSAGE` из исходящего `Allow`, `use_compact_form = PJ_TRUE`);
  - `native/src/gsm_audio_port.hpp/.cpp` (`pjmedia_port` + `pj::AudioMedia` через `registerMediaPort2`, `on_destroy` по group lock);
  - `native/src/gsm2sip_jni.cpp` (JNI в пакете `org.pjsip.gsm2sip.Gsm2SipJni` для совместимости с `pjsua2jni.map` и без дублирования `JNI_OnLoad`);
  - `native/build-pjsip.sh` (цели `--target=linux-test` и `--target=android` для `arm64-v8a`, `APP_PLATFORM=android-26`, верификация коммита `bd4a7189...`);
  - `native/CMakeLists.txt` и `native/tests/` (`test_frame_queue.cpp`, `test_sip_filter_policy.cpp`, `test_pjsip_integration.cpp`).
- **Критерии приёмки:**
  - host C++ тесты (`test_frame_queue`, `test_sip_filter_policy`) собираются с `-Wall -Wextra -Werror -Wpedantic` и проходят 100%;
  - `.\tools\Dev.ps1 check` запускает инварианты + сборку + все host C++ тесты и проходит без ошибок;
  - `native/build-pjsip.sh` верифицирует точный коммит `bd4a7189d83d94237b6f42f3b8274664dbe6ff94` и поддерживает сборку Linux-тестов и Android `arm64-v8a`.

### 1.3. Kotlin-слой: `SipEngine`, доменные протокольные правила, `PjSipEngine` (Этап 1 без GSM-звука) и Gradle flavor `pjsip`
- **Статус:** `DONE`
- **Зависимости:** `1.2`
- **Цель:** ввести чистый интерфейс `SipEngine` без утечки типов PJSUA2, реализовать доменные правила протокола (запрет TLS/SRTP в MVP, PAI/X-GSM-Forward/484, backoff регистрации 15 с..5 мин, DTMF отсев по timestamp, раздельная готовность медиа/200) и реализацию `PjSipEngine` + сборку одного SIP-стека в APK через Gradle product flavor `pjsip` (не изменяя и не удаляя legacy-стек).
- **Изменения:**
  - `com.callagent.gateway.sip.engine`: `SipEngine.kt`, `SipModels.kt`, `SipConfigValidator.kt`, `SipHeaderParser.kt`, `RegistrationBackoffPolicy.kt`, `DtmfTimestampTracker.kt`, `CallMediaReadinessTracker.kt`, `SipGatewayRuntime.kt`;
  - `app/src/pjsip/`: `Gsm2SipJni.kt`, `PjSipNativeBridge.kt`, `PjSipEngine.kt`, `PjCallOrchestrator.kt`, `SipGatewayRuntimeFactory.kt`;
  - `app/src/legacy/`: `SipGatewayRuntimeFactory.kt` (делегирует существующим `SipClient`/`CallOrchestrator` без изменений их логики);
  - `GatewayService.kt`: минимальная привязка к `SipGatewayRuntime` через `SipGatewayRuntimeFactory` (legacy SIP/RTP файлы не изменены);
  - `app/build.gradle.kts`: flavor dimension `sipStack` (`pjsip`, `legacy`), `packaging.jniLibs.useLegacyPackaging = false` (`extractNativeLibs=false`), ABI `arm64-v8a` для `pjsip`;
  - JVM unit-тесты в `app/src/test/java/com/callagent/gateway/sip/engine/` (5 тест-классов).
- **Критерии приёмки:**
  - инвариант «в APK только один SIP-стек» и «общий/доменный слой не импортирует `org.pjsip.*`» подтверждён авто-инвариантом;
  - TLS или SRTP в конфиге блокируют запуск `PjSipEngine` с явной ошибкой;
  - `X-GSM-Forward` / `Request-URI` без номера дают `484 Address Incomplete`;
  - GSM → SIP добавляет `P-Asserted-Identity` (или `anonymous@anonymous.invalid`) без `P-Preferred-Identity`, From = аккаунт шлюза;
  - `.\tools\Dev.ps1 check` проходит чисто;
  - задокументированы шаги сборки и ручной приёмки Этапа 1 на Poco X3 NFC.

### R1. Ревью проекта и полная верификация сборки/тестов перед полевой приёмкой
- **Статус:** `DONE`
- **Зависимости:** `1.3`
- **Цель:** провести сквозное ревью от скриптов сборки APK и C++ фильтра до разбора INVITE, жизненного цикла PJSUA2, обработки сетевых событий, dual-SIM, MMI/USSD и освобождения ресурсов; устранить найденные дефекты и подтвердить полную сборку и прогон всех автотестов в Docker/Linux/Android и на Windows.
- **Изменения:**
  - **Сборка и изоляция одного стека:** compile-time исключение legacy SIP/RTP/CallOrchestrator/G722Codec из `compilePjsip*` (`app/build.gradle.kts`), перенос `PcmaCodecTest` в `testLegacy`, поддержка выбора flavor в `build.sh`, поддержка `ANDROID_NDK_HOME` / `PJPROJECT_DIR` / `PJSIP_JOBS` / `--disable-libsrtp` / `--disable-android-mediacodec` в `native/build-pjsip.sh`, `PJMEDIA_HAS_SPEEX_AEC 0` в `native/config_site.h`.
  - **C++ SIP-фильтр (`native/src/sip_filter.cpp`):** добавлен `onUnload` callback для автоматического сброса `g_installed` при `libDestroy()`, удаление пустого `Allow:` после вычищения `MESSAGE`; в `test_pjsip_integration.cpp` добавлены живые UDP-проверки `403`, тихого drop `ACK`, `405` без `MESSAGE` в `Allow:` и `onUnload`.
  - **PJSIP runtime (`PjSipEngine.kt`, `GatewayService.kt`, `SipGatewayRuntime.kt`):** устранение double-free `LogWriter` (`swigReleaseOwnership`), защита от `RejectedExecutionException` в SWIG-колбэках, восстановление списка IP фильтра при запоздалом DNS, `@Volatile toneGenerator` и `stopTransmit` при hold/inactive; в `GatewayService.kt` устранён шторм пересоздания PJSIP на `onCapabilitiesChanged` и бесконечный цикл перезапуска при ошибке TLS/SRTP, остановка runtime вынесена с Main Thread.
  - **Оркестрация и GSM (`PjCallOrchestrator.kt`, `GsmCallManager.kt`, `SipHeaderParser.kt`, `SmsReceiver.kt`):** однопоточная сериализация событий (`pj-bridge`), полное сопоставление `SipCallHandle(callId, generation)`, исправлена обработка раннего отбоя GSM в `GSM_DIALING`, защита от MMI/USSD (`*`/`#`) на всех уровнях, dual-SIM выбор `own_number_slot_<slot>` + E.164, таймаут `SIP_ANSWER_TIMEOUT_MS` для dialler-вызовов, изоляция второго входящего GSM-вызова (call waiting) без разрушения активного аудио, запрет набора цифр из хостнеймов/аккаунтов и строгая очистка `P-Asserted-Identity`.
  - **Гигиена и инварианты:** нормализация CRLF → LF, расширение `tools/check_invariants.py` на 54 файла (включая `build.sh`, `setup.sh`, `gradlew`, `app/build.gradle.kts`, `GatewayService.kt`, `GsmCallManager.kt`, `SmsReceiver.kt`, `testPjsip`, `testLegacy`).
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` — PASS (`54` файла, `2/2` host C++ теста);
  - `./native/build-pjsip.sh --target=linux-test` — PASS (`3/3`, включая живые UDP-тесты фильтра);
  - `./native/build-pjsip.sh --target=android` (с `ANDROID_NDK_HOME`) — PASS (`libpjsua2.so` + `libc++_shared.so`);
  - `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug` — PASS (`35/35` pjsip + `34/34` legacy);
  - `extractNativeLibs=false`, `zipalign -c -v 4` OK, `dexdump` подтверждает отсутствие legacy SIP/RTP классов в `app-pjsip-debug.apk`.

---

## Этап 2 — Выделение `GsmAudioEngine` и подключение GSM-звука через PJMEDIA

### 2.1. Выделение `GsmAudioEngine` из `RtpSession.kt` и проверка темпа вывода (`AudioTrack` / `playbackHeadPosition`)
- **Статус:** `DONE`
- **Зависимости:** подтверждение базового SIP-обмена Этапа 1 на устройстве
- **Цель:** выделить весь проверенный GSM-аудиотракт (`AudioRecord`, `AudioTrack`, `RootPcm`, `RootPcmCapture`, HAL-параметры SM6150/Qualcomm/Exynos/Tensor, микшер, `appops RECORD_AUDIO`, переключение тихих/медленных источников, эхо/шумоподавление, soft limiter, dump_audio) в независимый модуль `app/src/pjsip/.../audio/` без изменения legacy `RtpSession.kt`, реализовать точное тактирование `AudioTrack` по беззнаковому 32-битному `playbackHeadPosition` с резервным переключением на wall-clock и дописыванием неполных записей, покрыть чистую DSP/pacing/HAL-логику детерминированными unit-тестами.
- **Изменения:**
  - `app/src/pjsip/java/com/callagent/gateway/pjsip/audio/GsmAudioDsp.kt`: чистые функции `pcmRms`, `softLimit`, `applyDownlinkGainAndLimit`, `applyFadeIn`, `applyUplinkGainAndClamp`, `monoToStereo`, `upsample8kTo16k`, `downsample16kTo8k`, `EchoNoiseGate`;
  - `app/src/pjsip/java/com/callagent/gateway/pjsip/audio/PlaybackPacer.kt`: 64-битное разворачивание unsigned 32-bit `playbackHeadPosition`, удержание целевого запаса 40 мс ниже размера буфера трека, автоматический fallback на монотонный 20 мс wall-clock при замирании счётчика (100 мс) с обратным возвратом, `writeCompleteFrame` с завершением неполных записей и без busy-spin;
  - `app/src/pjsip/java/com/callagent/gateway/pjsip/audio/AudioFramePipe.kt`: абстракция lock-free канала кадров 20 мс + `PjSipAudioFramePipe` поверх `PjSipNativeBridge` (`DirectByteBuffer`, без вызовов `pjlib`);
  - `app/src/pjsip/java/com/callagent/gateway/pjsip/audio/AudioHalDrainParser.kt`: чистый парсер `dumpsys media.audio_flinger` для контроля освобождения `AUDIO_DEVICE_OUT_TELEPHONY_TX`;
  - `app/src/pjsip/java/com/callagent/gateway/pjsip/audio/GsmAudioEngine.kt`: полный GSM-аудиодвижок с сериализацией `stop()` во время `initAudio()`, приоритетом `THREAD_PRIORITY_URGENT_AUDIO`, гарантией однократного `onAudioStopped()` и 10-секундной телеметрией;
  - unit-тесты: `GsmAudioDspTest.kt` (10), `PlaybackPacerTest.kt` (6), `AudioHalDrainParserTest.kt` (5).
- **Критерии приёмки:**
  - legacy `RtpSession.kt` не изменён;
  - `.\tools\Dev.ps1 check` проходит чисто;
  - `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest` проходит на 100% (`56/56` pjsip + `34/34` legacy), 0 предупреждений в новых файлах.

### 2.2. Подключение `GsmAudioEngine` к `GsmAudioPort` (8/16 кГц), ожидание drain Qualcomm HAL и телеметрия
- **Статус:** `DONE`
- **Зависимости:** `2.1`
- **Цель:** переключить `pjsip` flavor с заглушки 440 Гц на реальный двусторонний GSM↔SIP аудиотракт (`Stage1AudioMode.GSM_BRIDGE` по умолчанию, с сохранением диагностических режимов `tone`/`loopback`/`silence`), подключить `GsmAudioPort` 8/16 кГц в `PjSipEngine` без переоткрытия при hold/re-INVITE/смене кодека, реализовать в `PjCallOrchestrator` запуск/остановку `GsmAudioEngine`, ожидание drain `AUDIO_DEVICE_OUT_TELEPHONY_TX` до 18 с (независимо от `callGeneration`) для входящих GSM и исходящих SIP→GSM вызовов, передачу `setAgentMuted` и 10-секундную телеметрию (AudioTrack + `GsmAudioPort` + PJSIP `getStreamStat`).
- **Изменения:**
  - `SipModels.kt` / `SipEngine.kt` / `SipGatewayRuntimeFactory.kt`: добавлен режим `Stage1AudioMode.GSM_BRIDGE` (по умолчанию в `SipConfig` и `SipGatewayRuntimeFactory`; диагностические `tone`/`loopback`/`silence` сохранены), добавлен метод `SipEngine.getCallStreamStatSummary(handle)`.
  - `PjSipEngine.kt`: подключение `GsmAudioPort` (8/16 кГц) в режиме `GSM_BRIDGE` с фиксацией `boundPortRate` на всё время звонка (hold/resume/re-INVITE/смена кодека используют ресемплер конференц-моста PJMEDIA без переоткрытия `GsmAudioEngine`), условное выделение `ToneGenerator` только в режиме `TONE`, безопасная выборка `Call.getStreamStat()` с `stat.delete()` и таймаутом 250 мс.
  - `PjCallOrchestrator.kt` + `GsmAudioSession`: асинхронный запуск `GsmAudioEngine` на выделенном `pj-audio-life` (с `ensureRecordAudioAppOps`), независимый от `callGeneration` поллер drain `AUDIO_DEVICE_OUT_TELEPHONY_TX` на `pj-hal-drain` (до 18 с на SM6150), удержание входящих GSM и исходящих SIP→GSM (с `180 Ringing`) до готовности HAL, передача `setAgentMuted` и 10-секундной телеметрии в `BridgeListener.onRtpStats`.
  - `PjCallOrchestratorTest.kt`: добавлены 4 Robolectric-теста Stage 2.2 (жизненный цикл `GSM_BRIDGE` + hold/re-INVITE + mute + telemetry, ожидание Qualcomm HAL drain для SIP→GSM и GSM→SIP, разрыв во время медленного `start()`, отсутствие старта GSM-аудио в режиме `TONE`).
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` — PASS (`62` файла, `2/2` C++ host теста);
  - Linux PJSIP 2.18 `ctest` — PASS (`3/3`);
  - `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug` — PASS (`60/60` pjsip + `34/34` legacy, 0 предупреждений в новом/изменённом коде Stage 2);
  - `app-pjsip-debug.apk`: `extractNativeLibs=false`, `zipalign -c -v 4` OK, `dexdump` подтверждает наличие `GsmAudioEngine` и отсутствие legacy SIP/RTP классов.

### 2.3. Полевой хотфикс: авто-назначение Default Dialer через root, привязка `localIp` в PJSIP и защита от устаревшего `srtp_enabled`
- **Статус:** `DONE`
- **Зависимости:** `2.2`
- **Цель:** устранить дефекты, выявленные по результатам первого реального вызова на Poco X3 NFC (`pjsip.log` + `pcap`):
  1. Автоматически восстанавливать роль Default Dialer через root при запуске `GatewayService` (на устройствах с Magisk-модулем `PermissionController` скрыт, и системный диалог выбора звонилки недоступен, из-за чего `GsmCallService` не привязывался и SIP → GSM звонки истекали по 45 с таймауту с `408 Request Timeout`).
  2. Передавать `localIp` (`GatewayService.getLocalIp()`) в `TransportConfig.publicAddress` (UDP + TCP) и `AccountConfig.mediaConfig.transportConfig.publicAddress` при старте и обновлять при смене IP, чтобы PJSIP не публиковал сотовый IP (`rmnet`) вместо Wi-Fi LAN IP.
  3. Не блокировать запуск `pjsip`-флейвора из-за устаревшего `srtp_enabled=true` в `SharedPreferences` при выключенном `sip_tls=false` (в UI чекбокс `SRTP` отключён без TLS, как в legacy `SipClient`).
- **Изменения:**
  - `DefaultDialerHelper.kt` + `GatewayService.kt` + `MainActivity.kt`: самовосстановление Default Dialer через root (`cmd telecom set-default-dialer` / `cmd role add-role-holder` / `telecom` + `settings`) и защита `MainActivity.requestDefaultDialerRole()` от отсутствующего `PermissionController`.
  - `SipModels.kt`, `SipConfigValidator.kt`, `SipEngine.kt`, `SipGatewayRuntime.kt`, `PjSipEngine.kt`, `SipGatewayRuntimeFactory.kt` (`pjsip` + `legacy`), `GatewayService.kt`: нормализация и проброс `localIp` в PJSIP UDP/TCP/медиа транспорты и `handleIpChange(newLocalIp)`.
  - `SipGatewayRuntimeFactory.kt` (`pjsip`): `srtpEnabled = tlsEnabled && prefs.getBoolean("srtp_enabled", false)` (явные `tlsEnabled=true` или `srtpEnabled=true` в `SipConfigValidator` по-прежнему жёстко отклоняются без fallback).
  - Unit-тесты: `DefaultDialerHelperTest.kt` (5), новый тест нормализации `localIp` в `SipConfigValidatorTest.kt` (+1).
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` — PASS (`64` файла, `2/2` host C++ теста);
  - Docker Linux `ctest` — PASS (`3/3`);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug` — PASS (`66/66` pjsip + `40/40` legacy, 0 предупреждений в новом/изменённом коде).

### 2.4. Полные имена SIP-заголовков вместо 1-буквенной компактной формы (`use_compact_form = PJ_FALSE`)
- **Статус:** `DONE`
- **Зависимости:** `2.3`
- **Цель:** переключить исходящие SIP-запросы и ответы PJSIP со сжатых 1-буквенных заголовков RFC 3261 (`v:`, `f:`, `t:`, `i:`, `m:`, `l:`) на стандартные полные имена (`Via:`, `From:`, `To:`, `Call-ID:`, `Contact:`, `Content-Type:`, `Content-Length:`), чтобы пакеты соответствовали формату FreeSWITCH и читаемо логировались/трассировались; запросы длиннее порога 1300 байт по-прежнему уходят по TCP.
- **Изменения:**
  - `native/src/sip_filter.cpp` / `native/src/sip_filter.hpp`: явно установлен `pjsip_cfg()->endpt.use_compact_form = PJ_FALSE`.
  - `native/tests/test_pjsip_integration.cpp`: проверка `use_compact_form == PJ_FALSE` и wire-level проверки живых UDP-ответов `403`/`405` на наличие `Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:` и отсутствие 1-буквенных заголовков `v:`, `f:`, `t:`, `i:`, `l:`.
  - `app/src/pjsip/java/com/callagent/gateway/pjsip/PjSipEngine.kt`: обновлён KDoc.
  - Пересобран `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` (`./native/build-pjsip.sh --target=android`) и пересобран `app-pjsip-debug.apk`.
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` — PASS (`64` файла, `2/2` host C++ теста);
  - Docker Linux `ctest` — PASS (`3/3`, включая wire-level проверку полных заголовков в `pjsip_integration`);
  - Docker `./native/build-pjsip.sh --target=android` — PASS (`libpjsua2.so` 7.1M, экспорты `nm -D` OK);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug` — PASS.

---

## Этап 3 — Все сценарии звонков, DTMF, re-INVITE/UPDATE, RTP-таймаут, RFC-матрица

### 3.1. Полные сценарии вызовов, RFC-матрица, DTMF RFC 4733, hold/re-INVITE/UPDATE, RTP-таймаут и восстановление сети
- **Статус:** `DONE`
- **Зависимости:** Этап 2 (`2.1`–`2.4`)
- **Цель:** закрыть все сигнальные, медийные и сетевые сценарии ТЗ §3–4 на новом PJSIP 2.18 стеке без изменения legacy SIP/RTP:
  - точный маппинг причин разрыва GSM в SIP-коды (`486`, `603`, `404`, `484`, `403`, `480`, `503`, `487`), немедленный разрыв по `Call.STATE_DISCONNECTING` и 250 мс GSM state watchdog;
  - 30 с таймаут ожидания предварительного ответа (`180`/`183`) с автоповторами на GSM → SIP и 70 с таймаут ответа, корректный переход `183 Session Progress` (early media) → `200 OK` → `BRIDGED`;
  - явные RFC 4028 Session Timers (`OPTIONAL`, `Min-SE: 90`, `Session-Expires: 1800`), RFC 3264 hold и перехват `onCallRxOffer` / `onCallRxReinvite` / `onCallTxOffer` для строгого аудио-SDP (`audioCount=1, videoCount=0, textCount=0` без утечки `m=text` из `pjsua_call_setting_default`);
  - hold-aware 30 с таймаут отсутствия входящего RTP (не срабатывает на hold / при `mediaInactive` / при MOH и обновляет окно при возобновлении или пересоздании потока);
  - расширенная проверка DTMF RFC 4733 (потери пакетов, перестановки END/non-END, подряд одинаковые цифры при `IS_UPDATE`, игнорирование SIP INFO);
  - немедленное восстановление PJSIP транспортов и `REGISTER` после обрыва Wi-Fi даже при возврате того же самого IP (`networkWasLost`);
  - единая матрица соответствия RFC (`docs/RFC_MATRIX.md`).
- **Изменения:**
  - Чистый домен (`app/src/main/java/com/callagent/gateway/sip/engine/`): `GsmDisconnectSipMapper.kt`, `RtpInactivityMonitor.kt`, `SipStreamStats` в `SipModels.kt`, `SipEngine.getCallStreamStats()` + флаг `onHold` в `SipEngine.Listener.onCallMediaActive`, поддержка `mediaOnHold` в `CallMediaReadinessTracker.kt`.
  - PJSIP адаптер (`app/src/pjsip/`): `PjSipEngine.kt` (RFC 4028 Session Timers, `PJSUA_CALL_HOLD_TYPE_RFC3264`, `onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer` audio-only guard, различение `PJSUA_CALL_MEDIA_ACTIVE` vs `PJSUA_CALL_MEDIA_REMOTE_HOLD`, `getCallStreamStats()` с `stat.delete()`), `PjCallOrchestrator.kt` (`GsmDisconnectSipMapper`, `STATE_DISCONNECTING` + 250 мс GSM watchdog, 30 с no-provisional / 70 с answer таймеры, hold-aware 30 с RTP inactivity watchdog, защита `onDtmfReceived`).
  - Сетевой слой (`GatewayService.kt`): флаг `networkWasLost` в `ConnectivityManager.NetworkCallback` для немедленного `handleNetworkIpChanged(newIp)` при возврате Wi-Fi с тем же IP.
  - Автотесты: `GsmDisconnectSipMapperTest.kt` (6), `RtpInactivityMonitorTest.kt` (7), расширенные `DtmfTimestampTrackerTest.kt` (6), `CallMediaReadinessTrackerTest.kt` (3), `PjCallOrchestratorTest.kt` (14, +6 Robolectric-тестов Stage 3).
  - Документация: создана `docs/RFC_MATRIX.md`, обновлены `docs/PLAN.md`, `docs/STATUS.md`, `docs/ARCHITECTURE.md`, `docs/TESTING.md`, `docs/JOURNAL.md`, `README.md`.
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` — PASS (`69` файлов, `2/2` host C++ теста);
  - Docker Linux `ctest` — PASS (`3/3`);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`89/89` pjsip + `57/57` legacy, 0 предупреждений в новом/изменённом коде Stage 3);
  - legacy SIP/RTP исходники не изменены; `docs/RFC_MATRIX.md` отражает фактическое поведение кода и PJSIP 2.18.

### 3.2. Полевой хотфикс звука SM6150: deep-buffer `PlaybackPacer`, синхронизация `batchMixerSetup` и диагностика HAL
- **Статус:** `DONE`
- **Зависимости:** `3.1`
- **Цель:** устранить дефекты входящего GSM → SIP звука на Poco X3 NFC (`SM6150`, Android 15), подтверждённые по реальным дампам (`fccf730d`, `8c2ecf3a`) и `logcat` (`full.log`, `gsmae.log`):
  1. Устранить голодание/замирание deep-buffer `AudioTrack` (`minFrames=648, grantedFrames=800, lowLat=false`), где `PlaybackPacer` держал цель `320f (40 ms)` ниже `minFrames` и `startThresholdInFrames`, вызывая `playbackHeadPosition stalled at 0` и циклы underrun на `incall_music_uplink`.
  2. Устранить гонку между `GsmCallManager.VolEnforce` (`batchMixerSetup`: `Voc Rec Config = 2`, `Incall_Music MM1/2/5/9 = On`) и `GsmAudioEngine.initAudio()`, из-за которой на быстром входящем ответе `AudioRecord(VOICE_DOWNLINK)` открывался с `Voc Rec Config = 1` (`rawCapRMS=0..6`), `AudioTrack.play()` стартовал при `Incall_Music = Off`, а `VolEnforce` затем перетирал `mixerCaptureCmd`.
  3. Добавить раннюю диагностику (`AUDIO:` на `t = 5 s`), логирование `AudioManager.mode`, `STREAM_MUSIC` (с защитой от нулевой/выключенной громкости для `incall_music`), `startThresholdInFrames` и 1-строчный срез блока `AUDIO_DEVICE_OUT_TELEPHONY_TX` при таймауте drain.
- **Изменения:**
  - `GsmCallManager.kt`: добавлен `mixerSetupLatch` + `awaitMixerSetup(timeoutMs)` для завершения `VolEnforce` / `batchMixerSetup` (со сбросом в `restoreAudio()`; поведение legacy не меняется).
  - `PlaybackPacer.kt`: добавлены `allowFullBufferTarget` и `recommendedTargetFrames(...)` (для deep-buffer треков `target >= max(minFrames, startThreshold)` без голодания ниже периода HAL; для low-latency сохраняется запас 40 мс строго ниже размера буфера).
  - `GsmAudioEngine.kt`: ожидание `GsmCallManager.awaitMixerSetup(2500 ms)` + повторное подтверждение `setHalCallState(2)` до открытия `AudioRecord`/`AudioTrack`; понижение `AudioTrack.startThresholdInFrames` до `minFrames` на API 31+ и расчёт `targetBufferedFrames` через `PlaybackPacer.recommendedTargetFrames`; сохранение достаточного числа свежих downlink-кадров при `drainStaleDownlinkFrames`; проверка и логирование `AudioManager.mode`, `STREAM_MUSIC` (с подъёмом из нуля/mute при `silenceLocalAudio && playbackToTelephonyTx`) и `startThr`; логирование возврата из `CLOCK_FALLBACK` в `HEAD_TRACKED`; первая строка `AUDIO:` на `t = 5 s` (далее каждые `10 s`).
  - `AudioHalDrainParser.kt` + `PjCallOrchestrator.kt`: добавлен `describeTelephonyTxState(...)` для 1-строчной диагностики блока `AUDIO_DEVICE_OUT_TELEPHONY_TX` при таймауте drain.
  - Unit-тесты: `PlaybackPacerTest.kt` (+2: `8/8`), `AudioHalDrainParserTest.kt` (+1: `6/6`).
- **Критерии приёмки:**
  - `.\tools\Dev.ps1 check` — PASS (`69` файлов, `2/2` host C++ теста);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`92/92` pjsip + `57/57` legacy, 0 предупреждений в новом/изменённом коде);
  - legacy SIP/RTP исходники не изменены.

### R2. Устранение всех 10 замечаний ревью кода (P1/P2/P3) перед полевой приёмкой Этапа 3
- **Статус:** `DONE`
- **Зависимости:** `3.2`
- **Цель:** устранить все 10 подтверждённых замечаний ревью кода (3 × P1, 5 × P2, 2 × P3) в управлении вызовами, GSM-аудио, JNI/PJMEDIA, микшере SM6150, сетевом восстановлении и SIP-парсере с регрессионными автотестами и пересборкой `libpjsua2.so` и APK:
  1. **(P1)** Отслеживание отменённой попытки исходящего GSM-набора до позднего `InCallService.onCallAdded()` — немедленный отбой осиротевшего `Call` без возможности привязки к следующему SIP-диалогу (`PjCallOrchestrator.kt`).
  2. **(P1)** Единый владелец остановки `GsmAudioEngine` (`lifecycleLock` + явный конечный автомат `NEW/STARTING/RUNNING/STOPPING/STOPPED`): повторный `stop()` никогда не вызывает `onAudioStopped()` раньше завершения очистки `GSM-Stop` и HAL (`GsmAudioEngine.kt`).
  3. **(P1)** Отменяемая попытка `PjSipEngine.makeCall()` (`CancelableCallAttempt` + флаг `GatewayCall.abandoned`): при таймауте `sip-control` задача отменяется до `INVITE` либо немедленно завершает созданный в полёте диалог без утечки в `activeCalls` (`PjSipEngine.kt`).
  4. **(P2)** Сброс SIP-части `CallMediaReadinessTracker` (`resetSipLeg()`) и привязка `scheduleSipAnswerTimeout(gen, handle)` к конкретному `SipCallHandle` перед повтором после `183` + `503` (`CallMediaReadinessTracker.kt`, `PjCallOrchestrator.kt`).
  5. **(P2)** Сериализация операций микшера (`GsmMixer` executor + `mixerGeneration` guard) с выполнением критичной записи `resolvedSetup` до диагностического readback, снятие `Mixer BEFORE` с критического пути, маршрутизация `mixerCaptureCmd`/`mixerIncallMusicCmd` через ту же очередь и явная обработка таймаута (`GsmCallManager.kt`, `GsmAudioEngine.kt`).
  6. **(P2)** Откат первого направления `pjsua_conf_connect()` при ошибке второго в `native/src/gsm2sip_jni.cpp` и проверка результата постановки в очередь + асинхронного `Endpoint.onAudioMediaOpCompleted()` для обоих направлений (`BidirectionalConfConnectTracker`) до публикации `onCallMediaActive` в `PjSipEngine.kt`.
  7. **(P2)** Фиксация потери Wi-Fi и смены IP (`onLost`, `onAvailable`, `onCapabilitiesChanged`, `onLinkPropertiesChanged`) во время активного вызова (`NetworkRecoveryTracker`) и отложенное восстановление при возврате моста в `IDLE` (`GatewayService.kt`).
  8. **(P2)** Чтение `DisconnectCause` сначала из конкретного `Call.details?.disconnectCause` и ограниченное ожидание причины (500 мс) при `STATE_DISCONNECTING` в `GSM_DIALING` (с сохранением немедленного отбоя уже соединённых вызовов) (`PjCallOrchestrator.kt`).
  9. **(P3)** Проброс флага `isMmiCode` от `SipHeaderParser` через `SipIncomingInvite` до `PjCallOrchestrator` с ответом `403 Forbidden` вместо `484 Address Incomplete` на сквозном пути входящего `INVITE` (`SipHeaderParser.kt`, `SipModels.kt`, `PjSipEngine.kt`, `PjCallOrchestrator.kt`).
  10. **(P3)** Обновление счётчика `rxPackets` во время remote hold (при активном медиапотоке) и фиксация базового счётчика в момент resume (`RtpInactivityMonitor.setHold(..., currentRxPackets)`), чтобы MOH-пакеты не продлевали 30-секундное окно RTP-таймаута (`RtpInactivityMonitor.kt`, `PjCallOrchestrator.kt`).
- **Критерии приёмки (выполнено):**
  - все 10 замечаний покрыты детерминированными unit-/integration-тестами (включая все 4 целевых сценария ревью);
  - `.\tools\Dev.ps1 check` — PASS (`76` управляемых файлов, `2/2` host C++ теста);
  - Docker `./native/build-pjsip.sh --target=linux-test` — PASS (`3/3` в `1.64 s`, включая `TestEndpoint::onAudioMediaOpCompleted` и `pjsua_conf_connect` error check);
  - Docker `./native/build-pjsip.sh --target=android` — PASS (пересобран `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so`);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`119/119` pjsip + `69/69` legacy, 0 новых предупреждений);
  - legacy SIP/RTP исходники не изменены.

### 3.3. Устранение ~0.9–1.2 с тишины в начале разговора на SM6150 (разбор `7fe362e5-67b5-1240-42a1-c6c5217529b5.pcap`)
- **Статус:** `DONE`
- **Зависимости:** `R2`
- **Цель:** устранить потерю первой ~1 с голоса абонента в начале разговора (по дампу `7fe362e5`: 43 подряд RTP-пакета PCMA с чистыми нулями `0xd5` в первые `+874 ms` после `200 OK` до первого кадра `VOICE_DOWNLINK`), не нарушая 500 мс защиту стабилизации маршрута для `AudioTrack` (`incall_music_uplink`) на SM6150:
  1. Убрать синхронный `su` вызов `ensureRecordAudioAppOps()` с критического пути старта аудио: добавить быструю in-process проверку (`checkSelfPermission(RECORD_AUDIO)` + `AppOpsManager.unsafeCheckOpNoThrow/checkOpNoThrow == MODE_ALLOWED`) с fallback на `RootShell` и асинхронный прогрев `preWarmAudioAppOps(gen)` на этапах `GSM_DIALING`/`GSM_RINGING` (`GsmAudioEngine.kt`, `PjCallOrchestrator.kt`).
  2. На цифровых профилях с `immediateMixerSetup = true` (`sm6150()`) запускать критичную запись микшера (`applyCriticalMixerSetup`: `Voc Rec Config 2`, `VOC_REC_DL = 1`) немедленно при `configureAudioBridge()` (`delayMs = 0`) и отдельно планировать отложенный проход `enforceVolumes(am)` через `routeChangeDelayMs` (`500 ms`) с защитой по поколению и отменой при `restoreAudio()` (`DeviceProfile.kt`, `GsmCallManager.kt`).
  3. Фиксировать метку времени `audioBridgeConfiguredAtNs` в `configureAudioBridge()` и ожидать в `GsmAudioEngine` только остаток окна `audioRouteSettleDelayMs` (`remainingRouteSettleDelayMs`) вместо повторного полного сна `500 ms` (`GsmCallManager.kt`, `GsmAudioEngine.kt`).
  4. На профилях с `primeCaptureBeforePlayback = true` (SM6150) запускать поток `GSM-Capt` немедленно после `AudioRecord.startRecording()` — до сна остатка `audioRouteSettleDelayMs` и создания `AudioTrack` (`initPlaybackTrack`), с сохранением полной 500 мс защиты для `AudioTrack`, единой корректной очистки раннего `GSM-Capt` при `stop()`/`initAudio()` failure и структурированным логом таймингов старта (`GsmAudioEngine.kt`).
- **Критерии приёмки (выполнено):**
  - добавлены 6 детерминированных unit-/Robolectric-тестов (`MixerCommandSerializerTest` +2, `GsmAudioEngineLifecycleTest` +3, `PjCallOrchestratorTest` +1);
  - `.\tools\Dev.ps1 check` — PASS (`76` управляемых файлов, `2/2` host C++ теста);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`125/125` pjsip + `71/71` legacy, 0 новых предупреждений);
  - legacy SIP/RTP исходники не изменены.

---

## Этап 4 — INI-конфигурация, безопасное перечитывание, файловые логи, удаление обычного GUI

### 4.1. INI-конфиг, атомарный reload, файловые логи с ротацией, служебная Activity
- **Статус:** `DONE`
- **Зависимости:** `3.3`
- **Цель:** перевести `pjsip`-флейвор с `SharedPreferences` и интерактивного GUI на единый INI-файл с безопасным атомарным перечитыванием, ротируемыми файловыми логами с маскированием секретов и минимальной служебной Activity (ТЗ §4.1–4.4), сохранив полную работоспособность `legacy`-флейвора до Этапа 5:
  1. **INI-конфигурация (`[sip]`, `[security]`, `[media]`, `[gsm]`, `[audio]`, `[sms]`, `[logging]`, `[recovery]`):**
     - строгий парсер и валидатор (синтаксис, дубликаты, типы, диапазоны, перечисления, неизвестные секции/ключи, запрет `codec`/`call_monitor`, запрет заглушек `callagent.pro`/`+49123123123123`, запрет MMI `*`/`#` в номерах SIM, отказ при `sip_tls=true`/`srtp_enabled=true` без тихого fallback);
     - размещение в приватном каталоге приложения `/data/user/0/com.callagent.gateway/files/config/gateway.ini` (права `0600`), скрипт `tools/push-config.sh` с сохранением владельца UID:GID, прав `0600`, SELinux-контекста (`restorecon`) и атомарным `mv`, шаблон `docs/gateway.ini.example`;
     - однократная миграция из `SharedPreferences("gateway")` (без потери `SmsStore`/`SmsOutbox`/`CallLogStore` и без переноса `codec`, `call_monitor` и заглушек).
  2. **Безопасное атомарное перечитывание (`ConfigReloadController` + `GatewayConfigManager`):**
     - наблюдение за каталогом `files/config/` (`FileObserver` + debounce `300 ms` + дедупликация по SHA-256) и ручной триггер `ACTION_RELOAD_CONFIG` / `ACTION_APPLY_CONFIG`;
     - все 5 сценариев ТЗ §4.2: ошибка на старте → режим ожидания валидного INI с автозапуском при исправлении; ошибка в работе → сохранение последней валидной конфигурации; правки во время активного звонка → очередь последней валидной версии и применение сразу на `IDLE` (неразрушающие правки логирования/громкости применяются сразу); локальный сбой применения → откат на предыдущую рабочую конфигурацию; недоступность SIP-сервера → конфиг не откатывается.
  3. **Файловые логи с ротацией и маскирование секретов (`LogRedactor`, `RotatingFileLogWriter`, `GatewayLog`):**
     - запись в `logcat` и ротируемые файлы `files/logs/gateway.log[.1..N]` (`0600`, строгий лимит `max_file_size_kb * max_files`);
     - формат строки `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`;
     - обязательная редактура паролей, `Authorization`/`Proxy-Authorization`, SRTP `a=crypto inline:...` и тела SIP `MESSAGE`/SMS; трассировка SIP-пакетов только при `logging.sip_trace = true` (и с маскированием); `audio.dump_audio = false` по умолчанию.
  4. **Удаление обычного GUI в `pjsip`-флейворе:**
     - перенос legacy GUI `MainActivity` в `app/src/legacy/` без изменения поведения `legacy`-флейвора;
     - минимальная read-only служебная `MainActivity` в `app/src/pjsip/`: запускает `GatewayService` в состоянии TOP (сохраняя `BOOT_COMPLETED` -> root `am start` -> `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` для `targetSdk 34` и `ACTION_DIAL` для Default Dialer), отображает только статус/пути конфига и логов без ручного набора, USSD, mute, Snoop, истории вызовов и редактора настроек.
- **Критерии приёмки (выполнено):**
  - чистые доменные пакеты `com.callagent.gateway.config` и `com.callagent.gateway.logging` не импортируют `android.*` и `org.pjsip.*` (`python tools/check_invariants.py` — `96` файлов, PASS);
  - добавлено 20 детерминированных unit-/Robolectric-тестов (`GatewayIniParserAndValidatorTest=6`, `SharedPrefsMigratorTest=2`, `ConfigReloadControllerTest=5`, `LogRedactorAndFileWriterTest=3`, `GatewayConfigManagerTest=2`, `ServiceMainActivityTest=2`);
  - `.\tools\Dev.ps1 check` — PASS (`96` управляемых файлов, `2/2` host C++ теста);
  - Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary` — PASS (`145/145` pjsip + `87/87` legacy, 0 новых предупреждений);
  - `app-pjsip-debug.apk`: `android:extractNativeLibs=false`, `zipalign -c -v 4` OK, `dexdump` подтверждает наличие Stage 4 классов и `0` legacy SIP/RTP классов; legacy SIP/RTP исходники не изменены.

---

## Этап 5 — Очистка legacy-кода и итоговая приёмка

### 5.1. Перенос полезного из `linux/`, удаление `linux/` и заменённого legacy SIP/RTP/GUI-кода (ТЗ §4.5)
- **Статус:** `DONE`
- **Зависимости:** `4.1`, `R3.1`
- **Цель:** выполнить полную очистку кодовой базы до единственного стека **PJSIP 2.18** без затрагивания `magisk/`, GSM, SMS, `RootPcm`, `RootPcmCapture`, `CaptureSource`, `DeviceProfile`, `RootShell`, `CallLogStore`:
  1. До удаления `linux/` перенести полезные утилиты и тесты: оффлайн-конвертер `tools/ini-from-android-xml.py` + `tools/test_ini_from_android_xml.py` (из `linux/tools/ini-from-android-xml.py`, адаптированный под каноническую 8-секционную схему Android `gateway.ini` и правила безопасности), тесты ASCII-транслитерации `TransliterateTest.kt` (3 теста из `linux/tests/test_main.c`) и тест `DtmfTest.endWithoutBeginPlaysAsPulse`.
  2. Удалить каталог `linux/`, Gradle flavor `legacy` (`app/src/legacy/`, `app/src/testLegacy/`) и все заменённые файлы legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI (`SipAuth.kt`, `SipCall.kt`, `SipClient.kt`, `SipMessage.kt`, `SipTransport.kt`, `bridge/CallOrchestrator.kt`, `RtpSession.kt`, `RtpPacket.kt`, `Srtp.kt`, `G722Codec.kt`, `StunClient.kt`).
  3. Очистить смешанный `Dtmf.kt` (оставить только `DtmfSink` и `DtmfRelay`, удалить `TelephoneEvent`, `Rfc4733`, `DtmfDetector`, `SipInfoDtmf`) и `DtmfTest.kt` (6 тестов `DtmfRelay`), убрать мёртвые legacy-ветки и заглушку `"callagent.pro"` из `GatewayService.kt` и `BootReceiver.kt`, упростить `app/build.gradle.kts`, `build.sh`, `SipGatewayRuntime.kt`.
  4. Добавить Stage 5 инвариант (`check_stage5_cleanup`) в `tools/check_invariants.py` и включить Python unit-тесты (`tools/test_*.py`) в `.\tools\Dev.ps1 check`.
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`102` управляемых файла, `3/3` Python-теста `test_ini_from_android_xml.py`, `2/2` Windows host CTest);
  - Docker Linux `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` за `1.63 s`) + `bash -n build.sh` + `bash -n tools/push-config.sh`;
  - Docker `./gradlew testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`155/155` в 26 тест-классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений);
  - верификация `app-pjsip-debug.apk` (`13M`) и `app-pjsip-release.apk` (`12M`): `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `0` legacy SIP/RTP/STUN/codec классов в DEX; `magisk/` и `native/.deps/pjproject` не изменены.

### 5.2. Итоговая полевая приёмка на Xiaomi Poco X3 NFC + FreeSWITCH 1.10.12 (ТЗ §5.2)
- **Статус:** `TODO` (ручные полевые испытания на физическом устройстве заказчика)
- **Зависимости:** `5.1`, `R4.1`
- **Критерии приёмки:**
  - `FIELD-5.1`: 100 последовательных вызовов подряд (GSM → SIP и SIP → GSM, PCMA/PCMU/G.722) без крашей, залипаний и утечек;
  - `FIELD-5.2`: непрерывный 30-минутный разговор без деградации звука и роста задержки;
  - `FIELD-5.3`: 72 часа непрерывной работы с контролем RSS/FD/потоков и соблюдением бюджета файловых логов;
  - `FIELD-5.4`: 10 последовательных перезагрузок (`adb reboot`) без касания экрана с автовосстановлением регистрации, Default Dialer и звука;
  - `FIELD-5.5`: восстановление сети/регистрации ≤ 6 минут и медианная задержка SIP → GSM не хуже эталона Этапа 0 (совместно с закрытием открытых полевых сценариев `FIELD-3.x`, `FIELD-4.x`, R3).

---

## R3 — Ревью проекта на ошибки (2026-12-01)

- **Статус:** `DONE` (ревью завершено; исправления замечаний в scope не входят)
- **Цель:** проверить текущий `pjsip`-вариант и общие компоненты на ошибки логики, жизненного цикла, звука, конфигурации и восстановления; подготовить `docs/CODE_REVIEW_2026-12-01.md`.
- **Вход / выход:** исходники и документация на `636014f` → Markdown-отчёт с приоритетами, точными местами, сценариями воспроизведения и границами фактической проверки.
- **Scope:** ревью без исправления рабочего кода и без аудита кибербезопасности; защищённые зоны и два исходных незакоммиченных файла ТЗ не изменяются.
- **Критерии приёмки:** каждое замечание описывает наблюдаемую ошибку и подтверждается цепочкой вызовов или воспроизведением; выполнен доступный `check`; результаты текущих запусков отделены от исторических; документация и README ссылаются на итоговый отчёт.
- **Результат:** [CODE_REVIEW_2026-12-01.md](CODE_REVIEW_2026-12-01.md) — 8 замечаний (2 × P1, 6 × P2); исправления не выполнялись. Windows `check` PASS (97 файлов с отчётом, 2/2), Linux CTest PASS (3/3), повторный запуск Kotlin PASS (145/145 pjsip, 87/87 legacy); восемь дополнительных JVM-проб и Linux/inotify-проба подтвердили описанные дефекты. Полевые проверки остаются открытыми.

### R3.1. Устранение всех 8 замечаний ревью R3 (`R3-01`..`R3-08`) с постоянными регрессионными автотестами
- **Статус:** `DONE`
- **Зависимости:** `R3`
- **Цель:** устранить все 8 подтверждённых замечаний из [CODE_REVIEW_2026-12-01.md](CODE_REVIEW_2026-12-01.md) (2 × P1, 6 × P2) в `RootShell`, выборе SIM из INI, отказе старта GSM-аудио, сериализации применения INI, учёте ожидающих вызовов при HAL drain, наблюдателе `FileObserver`, смешанных live/deferred правках INI и соблюдении бюджета логов при `updatePolicy`, закрепив каждое исправление постоянным регрессионным автотестом без изменения защищённых зон.
- **Изменения:**
  - **R3-01 [P1] (`RootShell.kt`):** безопасный `teardownShellLocked()` с порядком «отцепить ссылки + поднять `generation` + сбросить очередь → `destroy()`/`destroyForcibly()` процесса и закрыть raw streams → закрыть `BufferedReader`/`OutputStreamWriter` (на daemon-потоке `RootShell-Close`, если старый worker ещё жив, без взаимной блокировки по монитору `BufferedReader`)» + защита `expectedGeneration` от позднего выхода старого worker; добавлен в `MANAGED_FILES` инвариантов.
  - **R3-02 [P1] (`GsmCallManager.kt`, `PjCallOrchestrator.kt`, `pjsip/SipGatewayRuntimeFactory.kt`, `GatewayService.kt`):** добавлен `GsmCallManager.SimNumberLookup` + `configuredSimNumbers` и параметр `simNumberLookup` в `makeCall()`/`findPhoneAccountForCid()`; в INI-режиме (`pjsip`) селектор исходящей SIM использует строго активный INI и обновляется на reload без чтения `SharedPreferences("gateway")`, а `legacy`-флейвор сохраняет прежнее чтение `SharedPreferences`.
  - **R3-03 [P2] (`PjCallOrchestrator.kt`):** при `session.start() == false`, исключении из `start()` или отказе `audioLifecycleExecutor` оркестратор останавливает сессию, вызывает `listener?.onError(...)` и `tearDown(...)` (разрывая оба плеча SIP и GSM с возвратом в `IDLE`), а `tearDown()` не затирает `audioReady` при уже полученном `onAudioStopped()`.
  - **R3-04 [P2] и R3-07 [P2] (`GatewayIniConfig.kt`, `ConfigReloadController.kt`, `GatewayService.kt`):** добавлены `inFlightConfig`/`inFlightFingerprint` и `onApplySucceeded(..., callActive)`/`consumePending`/`onApplyCancelled` в `ConfigReloadController`, сериализованный однопоточный `iniApplyExecutor` в `GatewayService` (исключает параллельные `runtime.start()` и потерю свежих правок `A -> B -> C`); добавлен `GatewayIniConfig.withLiveSettingsFrom()` и немедленное применение live-полей (`liveApplied`) внутри `Action.DeferUntilIdle` при смешанных правках во время активного звонка.
  - **R3-05 [P2] (`PjCallOrchestrator.kt`, `pjsip/SipGatewayRuntimeFactory.kt`):** `hasActiveOrPendingCall` учитывает `pendingIncomingGsm`, `pendingOutgoingSip`, `pendingDialNumber` и подключён в `SipGatewayRuntime.isCallActive`; `tearDown()` явно отклоняет/завершает `pendingIncomingGsm` и очищает pending-поля; завершение/таймаут `pendingIncomingGsm` или `pendingDialNumber` публикует `BridgeState.IDLE` для сброса отложенных reload.
  - **R3-06 [P2] (`GatewayConfigManager.kt`):** `evaluateDiskConfig()` стал строго read-only (не вызывает `chmod` на наблюдаемом каталоге); `ensureConfigDir(applyPermissions = false)` меняет права только при создании/миграции и в `startWatching()` до старта `FileObserver`; события директории `ATTRIB` (`path == null`) и `.tmp`-файлы отфильтровываются (`shouldHandleObserverEvent`).
  - **R3-08 [P2] (`RotatingFileLogWriter.kt`):** `updatePolicy(maxFileSizeBytes, maxFiles)` закрывает поток, удаляет лишние архивы, обрезает активный файл и каждый оставшийся архив `.1..(maxFiles-1)` до `<= maxBytes` по границе строк UTF-8, удаляет неделимые сверхлимитные архивы с уплотнением индексов и синхронизирует `currentFileSize`.
  - **Регрессионные автотесты (+14 pjsip / +4 legacy):** `RootShellTest` (2), `GsmSimSelectionTest` (3), `PjCallOrchestratorTest` (+4: `26/26`), `ConfigReloadControllerTest` (+3: `8/8`), `GatewayConfigManagerTest` (+1: `3/3`), `LogRedactorAndFileWriterTest` (+1: `4/4`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`100` управляемых файлов, `2/2` Windows host CTest);
  - Docker Linux `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` за `1.68 s`);
  - Docker `./gradlew testPjsipDebugUnitTest --rerun testLegacyDebugUnitTest --rerun assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary` — PASS (`159/159` pjsip + `91/91` legacy, 0 failures/errors/skipped, 0 новых предупреждений);
  - `app-pjsip-debug.apk`: `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `0` legacy SIP/RTP классов в DEX; legacy SIP/RTP, `magisk/` и `linux/` не изменены.

## R4 — Ревью шлюза после очистки legacy

Статус `DONE`. Проверены пути конфигурации, доставки, вызовов и диагностики на `3520a3b`. [Отчёт R4](CODE_REVIEW_R4.md) содержит восемь замечаний, места в коде, критерии исправления и результаты проверок.

### R4.1. Устранение всех 8 замечаний ревью R4 (`R4-01`..`R4-08`) с постоянными регрессионными автотестами
- **Статус:** `DONE`
- **Зависимости:** `R4`
- **Цель:** устранить все 8 подтверждённых замечаний из [отчёта R4](CODE_REVIEW_R4.md) (3 × P1, 4 × P2, 1 × P3) в оффлайн-конвертере XML→INI, скрипте доставки `push-config.sh` и правах скриптов в Git, обработке терминального отказа рабочего потока GSM-аудио и отказа подключения медиа PJMEDIA, трассировке SIP-пакетов (`consoleLevel`), восстановлении статуса `ConfigReloadController` на `NoChange` и live-телеметрии `audio.audio_diag`, закрепив каждое исправление постоянным регрессионным автотестом и инвариантом без изменения защищённых зон.
- **Изменения:**
  - **R4-01 [P1] (`tools/ini-from-android-xml.py`, `tools/test_ini_from_android_xml.py`, `GatewayIniParserAndValidatorTest.kt`):** приведён набор ключей конвертера к строго канонической схеме `GatewayIniValidator.ALLOWED_KEYS` (`registration_expires_sec`, `rtp_port_start`, `rtp_port_range`, `rtp_inactivity_timeout_sec`, `stage1_audio_mode = gsm`, `dial_timeout_sec`, `reg_backoff_initial_sec`, `reg_backoff_max_sec`, слоты `0..7`; удалены несуществующие `reg_retry_min_sec`, `reg_retry_max_sec`, `rtp_port_min`, `rtp_port_max`, `allowed_senders`); добавлено ограничение `agent_vol_step` в `[-3, 3]` с предупреждением, отбрасывание MMI/USSD-номеров и обеих форм заглушки (`+49123123123123`, `49123123123123`), а также экранирование спецсимволов в паролях под `GatewayIniParser`.
  - **R4-02 [P1] и R4-07 [P2] (`tools/push-config.sh`, Git-режим `100755`, `tools/check_invariants.py`):** в `tools/push-config.sh` весь блок установки INI и команда reload передаются через stdin в единый root-shell (`run_adb shell "su -c sh" <<'EOF' ... EOF`) без многострочного `su -c "..."`, добавлена гибкая обработка `--serial`/`-s` и `--no-reload` в любом порядке; выставлен режим `100755` в Git-индексе для всех 7 исполняемых скриптов и закреплён инвариантом `check_scripts_and_git_modes` в `tools/check_invariants.py`.
  - **R4-03 [P1] (`GsmAudioEngine.kt`, `PjCallOrchestrator.kt`):** добавлено однократное уведомление `notifyFatalWorkerError(reason)` (`fatalErrorReported`) при сбоях `AudioTrack.play()`, `writeRootPlaybackFrame`, EOF в `captureRootPcmLoop` и неперехваченных исключениях рабочих потоков; в `PjCallOrchestrator.startGsmAudioForBridgedCall()` добавлена защита `startFinished`/`startSucceeded` с разрывом обоих плеч и отчётом `listener?.onError(...)` при терминальном отказе рабочего потока (как во время `BRIDGED`, так и при асинхронном сбое до возврата `start()`), с сохранением поведения синхронного отказа `R3-03` и защитой от поздних callback старых сессий по `callGeneration` и `activeAudioSession`.
  - **R4-04 [P2] (`SipEngine.kt`, `PjSipEngine.kt`, `PjCallOrchestrator.kt`):** добавлен отдельный callback `SipEngine.Listener.onCallMediaConnectFailed(handle, reason)` (отделён от штатного SDP hold `onCallMediaInactive`); при отказе `BidirectionalConfConnectTracker` / исключении подключения в `onCallMediaState` или `StepResult.FAILED` в `onConfConnectCompleted` движок вызывает `onCallMediaConnectFailed`, а оркестратор разрывает оба плеча и освобождает состояние вызова.
  - **R4-05 [P2] (`PjSipEngine.kt`, `PjSipEngineSupportTest.kt`, `GatewayLogSipTraceTest.kt`):** выделены `PJSIP_LOG_LEVEL = 4L` и `PJSIP_CONSOLE_LEVEL = 4L` (ранее `consoleLevel = 3L` отсекал дампы SIP RX/TX уровня `PJ_LOG(4,...)` до `GatewayLogWriter`) и `isSipWireTrace(msg)`; тестами подтверждены доставка уровня 4 и маскированная запись `GatewayLog.sipTrace` в `logcat` и `files/logs/gateway.log` только при `sip_trace = true`.
  - **R4-06 [P2] (`ConfigReloadController.kt`, `GatewayService.kt`):** на раннем `NoChange` в `ConfigReloadController.onConfigContent` сбрасывается устаревшая `lastError`, добавлен метод `deriveStatusLabel(currentLabel, hasRuntime)`; в `GatewayService.handleIniReloadEvent` ветка `Action.NoChange` синхронизирует статус (`CONFIG_ERROR -> OK`, `PENDING_RELOAD -> OK`, `CONFIG_ERROR -> PENDING_RELOAD`, `CONFIG_ERROR -> AUTOCONNECT_OFF`) и рассылает обновление статуса без перезапуска SIP.
  - **R4-08 [P3] (`GsmAudioEngine.kt`, `SipGatewayRuntime.kt`, `SipGatewayRuntimeFactory.kt`, `PjCallOrchestrator.kt`, `GatewayService.kt`):** добавлен live-флаг `audioDiagEnabled` в `GsmAudioSession`/`GsmAudioEngine`, проброшен `initialAudioDiag` при создании сессии и `setAudioDiagEnabled(enabled)` из `GatewayService.applyLiveSettings()`; при `audioDiagEnabled == true` поток `GSM-Diag` добавляет строку `AUDIO-DIAG:` (профиль, частоты, `volStep`, `playbackLeaksIntoCapture`, статистика очередей) поверх неизменной обязательной строки `AUDIO:`.
  - **Регрессионные автотесты (+2 Python, +10 Kotlin/Robolectric):** `tools/test_ini_from_android_xml.py` (`5/5`), `GatewayIniParserAndValidatorTest` (+1: `7/7`), `GsmAudioEngineLifecycleTest` (+2: `7/7`), `PjCallOrchestratorTest` (+3: `29/29`), `PjSipEngineSupportTest` (+1: `7/7`), `GatewayLogSipTraceTest` (новый класс: `1/1`), `ConfigReloadControllerTest` (+2: `10/10`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`104` управляемых файла, `5/5` Python-тестов `test_ini_from_android_xml.py`, `2/2` Windows host CTest);
  - Docker Linux `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` за `1.65 s`), `bash -n build.sh tools/push-config.sh` OK, `git ls-files -s` подтверждает `100755`, функциональный прогон `tools/push-config.sh` со stub-`adb` подтвердил единый root-shell через stdin `su -c sh` и обработку `--serial`/`--no-reload`;
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `57s`, `165/165` в 27 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 предупреждений компилятора);
  - верификация `app-pjsip-debug.apk` (`13M`) и `app-pjsip-release.apk` (`12M`): `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `0` legacy SIP/RTP/STUN/codec классов в DEX; `magisk/` и `native/.deps/pjproject` не изменены.
---

## Полевой хотфикс после `v1.5.0-rc.1` (SM6150 / LineageOS Android 15)

### F1. Мгновенный SIP `BYE` при отбое GSM, неблокирующий `GsmAudioEngine.stop()` и ограниченный `dumpsys -t 1` для HAL drain
- **Статус:** `DONE`
- **Зависимости:** `R4.1`, `v1.5.0-rc.1`
- **Цель:** устранить две задержки завершения вызова, подтверждённые по реальному PCAP (`9b79e134`) и `logcat`/`dumpsys` на Xiaomi Poco X3 NFC (SM6150, LineageOS Android 15):
  1. **~4.0 с задержка SIP `BYE` и ~3.95 с тишины `0xd5` в RTP после отбоя GSM:** `PjCallOrchestrator.tearDown()` вызывал `audio.stop()` до `sipEngine.hangup(sip)`, а `GsmAudioEngine.stop()` синхронно выполнял `stopHalAudioImmediately()` (`call_state=1`), `restoreHalCallParams()` и `AudioRecord.stop()` на потоке `pj-bridge`, где `AudioRecord.stop()` в `audioserver` SM6150 блокировался на ~3.9–4.0 с.
  2. **18-секундный таймаут `Audio HAL TELEPHONY_TX drain timed out after 18000ms (dump=empty)` с 9 перезапусками `RootShell` (`su`):** `dumpsys media.audio_flinger` без `-t` зависал на хвостовом потоке `EARPIECE` сверх 2 с таймаута `RootShell`, возвращая пустой вывод, несмотря на то что `AUDIO_DEVICE_OUT_TELEPHONY_TX` уже ушёл в `Standby: yes`.
- **Изменения:**
  - `PjCallOrchestrator.kt`: в `tearDown()` отправка `sipEngine.hangup(...)` выполняется **до** `audio.stop()`; команда опроса `audioFlingerDumpProvider` заменена на `AUDIO_FLINGER_DUMP_CMD = "dumpsys -t 1 media.audio_flinger 2>/dev/null"` с `AUDIO_FLINGER_DUMP_TIMEOUT_MS = 3_500L` (таймаут `dumpsys` меньше таймаута `RootShell`, `su` больше не перезапускается).
  - `GsmAudioEngine.kt`: `stop()` сделан строго неблокирующим для вызывающего потока (`pj-bridge`) — закрытие `AudioRecord`, ожидание `initFinished`, освобождение рабочих потоков и `AudioTrack` (`pause()` + `flush()` + `stop()` + `release()`) и последующий сброс HAL (`stopHalAudioImmediately()` + `restoreHalCallParams()`, строго **после** закрытия `AudioRecord`/`AudioTrack`) выполняются в фоновом потоке `GSM-Stop`; добавлена подробная разбивка времени в лог `GsmAudioEngine stopped cleanly (total=..., capClose=..., initWait=..., join=..., capRel=..., trkRel=..., hal=...)`.
  - `AudioHalDrainParser.kt`: строгая фильтрация блоков по строке заголовка `Output devices:` с `AUDIO_DEVICE_OUT_TELEPHONY_TX` (без ложных срабатываний на `CFG_EVENT_CREATE_AUDIO_PATCH`), обрезка блока по границе следующего `Output|Input|Direct output|Offload|Mmap|Duplicating thread` и поддержка многострочного формата Android 15 внутри `Hal stream dump:` (`Standby: yes/no`).
  - Регрессионные автотесты (+6 Kotlin/Robolectric): `AudioHalDrainParserTest` (+3: `9/9`), `GsmAudioEngineLifecycleTest` (+1: `8/8`), `PjCallOrchestratorTest` (+2: `31/31`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`104` управляемых файла, `5/5` Python-тестов, `2/2` Windows host CTest);
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 6s`, **175/175** в 27 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений);
  - Docker `SKIP_INSTALL=1 ./build.sh release` — PASS, пересобраны и верифицированы локальные `gateway.apk` и `gateway-magisk.zip`.
### F2. Полная тишина телефона-шлюза во время работы и всех фаз звонка (без утечек звука, писков и вибрации)
- **Статус:** `DONE`
- **Зависимости:** `F1`
- **Цель:** гарантировать, что телефон-шлюз не издаёт никаких звуков и вибрации во внешнюю среду (рингтон, системные/зарядные/блокировочные звуки, локальные писки DTMF, гудки КПВ/«занято» при наборе, писк сброса `TONE_CALL_ENDED`, call-waiting, кратковременные щелчки динамика на `ROUTE_SPEAKER`), не затрагивая цифровой тракт `VOICE_DOWNLINK` и `STREAM_MUSIC -> TELEPHONY_TX` (`incall_music`) и не ломая не-цифровые профили (`silenceLocalAudio = false`).
- **Изменения:**
  - `DeviceSilenceHelper.kt` (новый helper, добавлен в `MANAGED_FILES`): `NON_CALL_SILENT_STREAMS` (`RING`, `NOTIFICATION`, `SYSTEM`, `DTMF`, `ALARM` — никогда не трогает `STREAM_MUSIC`), быстрый in-process `silenceAudioStreams(...)` (с `minVc` + `ADJUST_MUTE` для `STREAM_VOICE_CALL` при `silenceVoiceCall = true`, без предшествующего `ADJUST_UNMUTE`) и пакетная root-команда `buildRootSilenceCommand(...)` (`dtmf_tone 0`, `sound_effects_enabled 0`, `lockscreen_sounds_enabled 0`, `charging_sounds_enabled 0`, `vibrate_when_ringing 0`, `haptic_feedback_enabled 0`, `*_vibration_intensity 0`, `mode_ringer 0` + `cmd audio set-ringer-mode SILENT`, `cmd media_session volume --stream 1/2/4/5/8 --set 0`, без `--stream 3`).
  - `DeviceProfile.kt` (`sm6150()`): в `mixerSetupCmd` исправлен рудимент `Voice Rx Device Mute 0 -> 1` и в `mixerIncallMusicCmd` добавлен повторный `Voice Rx Device Mute 1 4294967295 20`.
  - `GsmCallManager.kt` + `GsmCallService.kt`: убран безусловный `ADJUST_UNMUTE` перед `ADJUST_MUTE` в `enforceVolumes()`; добавлено глушение до/во время всех фаз вызова (`makeCall`, `onCallAdded`, `onCallStateChanged` вкл. `DIALING`/`CONNECTING`/`RINGING`/`DISCONNECTING`/`DISCONNECTED` и вторичный call-waiting, а также `onCallAudioStateChanged` при переключении `EARPIECE -> SPEAKER`); в `restoreStreamsAfterCall()` на цифровых профилях (`silenceLocalAudio = true`) `STREAM_VOICE_CALL` остаётся замьюченным между звонками (больше не поднимается до 67% перед `TONE_CALL_ENDED` и следующим `DIALING`).
  - `GatewayService.kt`: при старте (синхронно in-process + фоново через root в `notif-setup`) и при смене `[audio].profile` применяется `DeviceSilenceHelper`; на `NotificationChannel` явно заданы `setSound(null, null)` и `enableVibration(false)`.
  - Регрессионные автотесты (+7, новый класс `DeviceSilenceHelperTest`): `NON_CALL_SILENT_STREAMS`, `buildRootSilenceCommand`, `silenceAudioStreams`, `DeviceProfile.sm6150`, `GsmCallManager.enforceVolumes`, `GsmCallManager.restoreStreamsAfterCall`.
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest);
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `2m 1s`, **182/182** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений);
  - Docker `SKIP_INSTALL=1 ./build.sh release` — PASS, пересобраны и верифицированы локальные `gateway.apk` и `gateway-magisk.zip`.

### F3. Автоназначение Default Dialer при установке/загрузке Magisk и гарантированный запрос при запуске
- **Статус:** `DONE`
- **Зависимости:** `F2`
- **Цель:** гарантировать автоматическое назначение `com.callagent.gateway` приложением для звонков по умолчанию (`ROLE_DIALER`) сразу при установке/перезагрузке Magisk-модуля и при старте приложения через root, а если роль всё ещё не получена при открытии приложения — обязательно проверять и показывать пользователю видимый запрос (в том числе после фонового `boot_launch=true`, повторного открытия из Recents и при отключённом `PermissionController`).
- **Изменения:**
  - `magisk/service.sh` *(изменено по прямому согласованию пользователя)*: добавлена функция `set_default_dialer()` сразу после `pm grant` (и повторный проход через 45 с после стабилизации ролей): динамически находит отключённые `*permissioncontroller*` пакеты, временно включает их, выставляет `cmd role set-bypassing-role-qualification true`, выполняет до 5 попыток `cmd role add-role-holder --user 0 android.app.role.DIALER` + `cmd telecom set-default-dialer` + `settings put secure dialer_default_application` с проверкой `cmd telecom get-default-dialer`, возвращает `bypassing=false`, снова отключает/убивает `PermissionController` (кроме `exynos9820`) и подтверждает `appops set RECORD_AUDIO allow`.
  - `DefaultDialerHelper.kt`, `GatewayService.kt`, `BootReceiver.kt`, `MainActivity.kt`: добавлена синхронизация `ensureLock` в `DefaultDialerHelper.ensureDefaultDialer()` (исключает гонку параллельных `pm enable`/`pm disable`/`killall` из `BootReceiver`, `GatewayService` и `MainActivity`); шаг 4 (API >= 29) переведён на динамический поиск отключённых `*permissioncontroller*`, `set-bypassing-role-qualification true/false` и до 3 повторов; таймауты `RootShell.execForOutput` для назначения роли подняты с `8_000` до `15_000 ms`.
  - `MainActivity.kt`: добавлена проверка роли Default Dialer в `onResume()` (с флагом `bootLaunchBackgrounding` и сбросом `dialerPromptLaunched` в `onStop()`, чтобы интерактивный возврат после `boot_launch=true` или повторное открытие из Recents всегда проверяли и запрашивали роль); в `onActivityResult(REQ_DEFAULT_DIALER)` и при сбое системных интентов добавлен видимый `AlertDialog` (`showDefaultDialerFallbackDialog()`: «Сделать по умолчанию», «Настройки», «Позже»), чтобы тихий `RESULT_CANCELED` при отключённом `PermissionController` не оставался незамеченным; в `onDestroy()` диалог безопасно закрывается.
  - Регрессионные автотесты (+5): `DefaultDialerHelperTest` (+2: `8/8`, контракт шага 4 и сериализация конкурентных вызовов `ensureLock`), `ServiceMainActivityTest` (+3: `8/8`, интерактивный `onResume` после `boot_launch`, видимый fallback `AlertDialog` при `RESULT_CANCELED`, повторная проверка после `onStop` -> `onResume`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest);
  - Docker `sh -n magisk/service.sh` — PASS;
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 1s`, **187/187** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений);
  - Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`47s`), пересобраны и верифицированы локальные `gateway.apk` и `gateway-magisk.zip` (внутри `service.sh` с `set_default_dialer`).

### F4. Zero-touch автостарт шлюза после установки/перезагрузки Magisk и автоинициализация `files/` для автодеплоя
- **Статус:** `DONE`
- **Зависимости:** `F3`
- **Цель:** устранить блокировку автоматического деплоя (`ERROR: /data/user/0/com.callagent.gateway/files does not exist (launch app once first)`) на свежеустановленном Magisk-модуле: приложение должно автоматически запускаться в фоне при загрузке (включая первую загрузку после установки, когда Android держит пакет в `FLAG_STOPPED` и не доставляет `BOOT_COMPLETED` в `BootReceiver`), нативно создавать `files/`, `files/config/`, `files/logs/` и поднимать `GatewayService` без ручного касания экрана.
- **Изменения:**
  - `magisk/service.sh`: добавлена функция `autostart_gateway()` сразу после `set_default_dialer` и в отложенном проходе `sleep 45`: уважает `[sip] autoconnect = false` в уже существующем `gateway.ini` (чистый POSIX `sh`-парсер без `awk`), пропускает повторный старт при уже работающем `GatewayService` и существующем `files/`, запускает `am start --user 0 -n "$PKG/.MainActivity" --ez boot_launch true` (до 5 попыток, снимая `FLAG_STOPPED` и запуская сервис из TOP-состояния с `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE`), имеет fallback на `am start-foreground-service` и аварийное pre-create `files/config/` с `UID:GID` от `/data/user/0/$PKG`, `chmod 0700` и `restorecon -R`.
  - `tools/push-config.sh`: при отсутствии `${FILES_DIR}` (если `/data/user/0/${PKG}` существует, т.е. пакет установлен) запускает `am start --user 0 -n "${PKG}/.MainActivity" --ez boot_launch true` с ожиданием до 5 с и fallback-созданием `${FILES_DIR}`; при reload запускает `MainActivity --ez boot_launch true`, если `GatewayService` ещё не запущен.
  - `MainActivity.kt` + `GatewayService.kt`: `onNewIntent(boot_launch=true)` также вызывает `GatewayService.startFromConfig(this, bootLaunch = true)` до `moveTaskToBack(true)`; в `GatewayService.onStartCommand()` ветки `ACTION_APPLY_CONFIG` и `ACTION_RELOAD_CONFIG` вызывают `startForeground(activeNotificationId(), buildNotification(notifState))` до `handleIniReloadEvent(...)` (защита от `ForegroundServiceDidNotStartInTimeException` при холодном reload).
  - Регрессионный тест (+1): `ServiceMainActivityTest.onNewIntentWithBootLaunchStartsGatewayServiceAndStaysBackground` (`9/9`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest);
  - Docker `sh -n magisk/service.sh && bash -n tools/push-config.sh` + функциональный тест POSIX-парсера `autoconnect` под `/bin/sh` и stub-`adb` тест `tools/push-config.sh` — PASS;
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `55s`, **188/188** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений);
  - Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`44s`), пересобраны и верифицированы локальные `gateway.apk` и `gateway-magisk.zip` (внутри `service.sh` с `set_default_dialer` и `autostart_gateway`).
### F5. Жёсткий `SIGKILL`-лимит для `dumpsys media.audio_flinger`, защита `RootShell` и диагностика HAL drain
- **Статус:** `DONE`
- **Зависимости:** `F1`, `F4`
- **Цель:** устранить шторм таймаутов `RootShell` (`execForOutput timed out after 3500ms: dumpsys -t 1 media.audio_flinger`, 6 респавнов `su` `gen 6..11`) и 18-секундный `Audio HAL TELEPHONY_TX drain timed out after 18000ms (dump=empty)` на Poco X3 NFC (SM6150, LineageOS Android 15), когда `dumpsys -t 1` зависает сверх `-t 1` при `stopDumpThread(true)` (`activeThread_.join()`), C++ `exit()`-теардауне или `checkService()`.
- **Изменения:**
  - `PjCallOrchestrator.kt`:
    - `AUDIO_FLINGER_DUMP_CMD` обёрнут в ядерный `SIGKILL`-лимит `timeout -s KILL 2 dumpsys -t 1 media.audio_flinger </dev/null 2>&1` (с чистым POSIX `sh`-fallback на `kill -9` при отсутствии `timeout`) и завершающим `; echo`, чтобы `RootShell` гарантированно получал весь сброшенный через небуферизованный `WriteFully(STDOUT_FILENO, ...)` вывод и маркер `___ROOT_SHELL_DONE___` с начала новой строки даже при обрыве посреди строки, а `dumpsys` не мог читать stdin-поток команд `su`;
    - `AUDIO_FLINGER_DUMP_TIMEOUT_MS` поднят с `3_500L` до `5_000L` (строго выше 2-секундного `SIGKILL`-предела с запасом 3 с на очередь `RootShell`, исключая сбросы и респавны `su`);
    - в `onAudioSessionStopped()` добавлен щадящий интервал `HAL_DRAIN_FAILED_POLL_INTERVAL_MS = 500L` (вместо 100 мс) при неуспешных/пустых пробах (`!AudioHalDrainParser.hasUsableOutput(dump)`) с ограничением по оставшемуся до `deadlineNs` времени.
  - `AudioHalDrainParser.kt`: добавлены `hasUsableOutput(...)`, защита от ложного `ready` при ошибках/таймаутах без строк `Output devices:` или при `DUMP TIMEOUT` до секции `TELEPHONY_TX` (при сохранении `ready = true`, если все блоки `AUDIO_DEVICE_OUT_TELEPHONY_TX` уже выгружены в `Standby: yes` до хвостового таймаута `EARPIECE`), и информативный вывод `dump=no-output-threads [...]` / `blocks=0 (dump timeout before TELEPHONY_TX)` в `describeTelephonyTxState(...)`.
  - Регрессионные автотесты (+3 Kotlin/Robolectric): `AudioHalDrainParserTest` (+2: `11/11`), `PjCallOrchestratorTest` (+1: `32/32`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest);
  - Docker `/bin/sh` функциональный тест `AUDIO_FLINGER_DUMP_CMD` (основная ветка `timeout -s KILL 2` и fallback `kill -9` на заглушке `dumpsys`, игнорирующей `SIGTERM` и обрывающий вывод без `\n`) — PASS (`PRIMARY_ELAPSED=2s`, `FALLBACK_HANG_ELAPSED=2s`, `FALLBACK_FAST_ELAPSED=0s`, сохранены `AUDIO_DEVICE_OUT_TELEPHONY_TX`/`Standby: yes` и `^___ROOT_SHELL_DONE___`);
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `2m 3s`, **191/191** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 предупреждений компилятора);
  - Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`43s`), пересобраны и верифицированы локальные `gateway.apk` и `gateway-magisk.zip`.
### R5. Устранение 10 замечаний внешнего ревью кода (`BUG-01`..`BUG-08`, `BUG-10`, `BUG-11`)
- **Статус:** `DONE`
- **Зависимости:** `F5`
- **Цель:** закрыть подтверждённые замечания внешнего ревью (`gsm2sip-bug-fix-plan.md`: 3 × P2, 7 × P3) в `RootShell`, DNS/фильтре `PjSipEngine`, сопоставлении Caller ID со SIM, оркестрации входящих/ожидающих звонков, lock-free горячем пути аудио в JNI, `BootReceiver` и `magisk/service.sh`, сохранив политику тишины SMS (`F2`) и совместимость с локальными SMS-коммитами заказчика (`BUG-09` осознанно пропущен).
- **Изменения:**
  - **`R5-A` (`BUG-01`, `BUG-11`, `BUG-02`, `BUG-05`):**
    - `RootShell.kt`: двухфазный `awaitCommand()` с раздельным ожиданием в очереди (`queueWaitTimeoutMs = 60_000L`) и таймаутом выполнения от `command.startedAtNs` (таймаут очереди снимает команду без сброса живого `su`); пер-процессные `intentionallyClosed` и `procRefusal` — `RootShell-Err` выставляет `denied = true` только при реальном выходе `su` с отказом, а вывод команд на живом `su` (`Operation not allowed` / `Permission denied`) больше не «отключает» root-оболочку.
    - `PjSipEngine.kt` + `native/src/sip_filter_policy.hpp`: выделенный демон-поток `sip-dns` для резолва SIP-сервера без блокировки `sip-control`, пропуск DNS для IPv4/IPv6-литералов, запрет вставки raw hostname в `SipFilterPolicy` с отложенным ретраем (`15s`), обновление разрешённых IP при `retryRegistrationNow()`, `handleIpChange()`, `scheduleRegistrationRetryLocked()` и каждой успешной `GatewayAccount.onRegState(ok)`, а также очистка IPv6 `%scope` в `SipFilterPolicy::normalizeIp()`.
  - **`R5-B` (`BUG-03`, `BUG-10`, `BUG-04`):**
    - `GsmCallManager.kt`: country-aware `samePhoneNumber(first, second, countryIso)` (поддержка RU/KZ `8XXXXXXXXXX` ↔ `+7...`, US/CA 10-digit ↔ `+1...`, `00`-префикса, `PhoneNumberUtils.formatNumberToE164`, точного совпадения коротких номеров и строгого запрета межстрановых коллизий по последним 10 цифрам); перенос `@SuppressLint("MissingPermission")` и `[headless]` KDoc с `SimNumberLookup` на `makeCall()`.
    - `PjCallOrchestrator.kt`: метод `cancelPendingDiallerForIncoming()` отменяет отложенный `pendingDialNumber` при входящем SIP (`onIncomingCall()`) и GSM (`onIncomingGsmCall()`) вызове.
  - **`R5-C` (`BUG-08`):**
    - `native/src/gsm2sip_jni.cpp` + `native/tests/test_pjsip_integration.cpp`: lock-free публикация указателей очередей (`g_queues8k`/`g_queues16k` через `std::atomic_load_explicit`/`std::atomic_store_explicit`), снятие `g_portsMutex` с `nativePushUplinkFrame`/`nativePopDownlinkFrame`/`nativeGetQueueStats`, проверка чётного `byteCount` и alignment-safe стек-буфер при невыровненном `DirectByteBuffer`; пересобран `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` (`7.1M`, `-Wall -Wextra -Werror`, 0 предупреждений).
  - **`R5-D` (`BUG-07`, `BUG-06`):**
    - `BootReceiver.kt`: `goAsync()` с `pendingResult?.finish()` в `finally`, перенос `GatewayLog.init`, `ensureMigratedOnce()`, чтения/валидации INI, однократной выдачи разрешений/Default Dialer (без 90 с цикла в ресивере) и root `am start` / fallback `GatewayService.startFromConfig` на фоновый поток `boot-receiver`.
    - `magisk/service.sh`: блок `PermissionController` + `appops set RECORD_AUDIO allow` перенесён внутрь `( wait_for_pm ... ) &` сразу после `set_default_dialer` и до `autostart_gateway`; POSIX INI-парсер `autostart_gateway()` очищает хвостовые inline-комментарии `#`/`;` в заголовках `[section]` и значениях `autoconnect`.
  - **Осознанный пропуск `BUG-09`:** сохранено отключение системных SMS-уведомлений в `magisk/service.sh` (требование полной тишины шлюза `F2`) и не тронуты `SmsReceiver`/`SmsSender`/`SmsOutbox` ради чистого слияния локальных SQLite SMS-коммитов заказчика.
  - **Регрессионные автотесты (+15 Kotlin/Robolectric, расширены C++ host/integration):** `RootShellTest` (`2 -> 6`), `PjSipEngineSupportTest` (`7 -> 9`), `GsmSimSelectionTest` (`3 -> 7`), `PjCallOrchestratorTest` (`32 -> 33`), новый `BootReceiverTest` (`4`), `test_sip_filter_policy.cpp` (IPv6 `%scope`), `test_pjsip_integration.cpp` (lock-free concurrent push/pop + `resetSession`).
- **Критерии приёмки (выполнено):**
  - `.\tools\Dev.ps1 check` — PASS (`107` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest);
  - Docker `sh -n magisk/service.sh` + проверка порядка секций (`48 < 179 < 213 < 339`) + `SERVICE_SH_INI_TESTS_OK` — PASS;
  - Docker Linux PJSIP 2.18 `ctest` — PASS (`3/3` за `1.76 s`, `-Wall -Wextra -Werror`);
  - Docker `./native/build-pjsip.sh --target=android` — PASS (`libpjsua2.so` `7.1M`, `libc++_shared.so` `1.8M`, 0 предупреждений, `nm -D` OK);
  - Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL`, **206/206** в 29 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений);
  - Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`50s`), пересобраны и верифицированы локальные `gateway.apk` и `gateway-magisk.zip`.
