# Инженерный журнал — gsm2sip

Хронологический журнал исследований, причин сложных багов, принятых и отклонённых решений, а также фактически выполненных проверок. Новые записи добавлять строго **в конец** файла.

<!-- Шаблон записи:
## YYYY-MM-DD — Этап X.Y: краткое название

### Контекст и факты
- ...

### Что сделано и принятые решения
- ...

### Фактически запущенные проверки
- `<команда>` — `<точный результат>`
-->

## 2026-11-30 — Инициализация проекта

### Контекст
- Создана базовая структура проектной документации (`AGENTS.md`, `docs/`, `.editorconfig`, `.gitattributes`) через Zed task `Template: Init AGENTS.md + docs/`.

### Следующие шаги
- Определить требования, декомпозицию этапов в `docs/PLAN.md` и стек проверок в `docs/TESTING.md`.

## 2026-11-30 — Этап 1.1: Базовая кодовая база, инженерный каркас и Docker-среда

### Контекст и факты
- Клонирован публичный репозиторий `pulpoff/gsm2sip` @ `535c4a668f627844ac61a600973b871461179039` в локальную ветку `pjsip-migration` (два локальных SMS-коммита заказчика не входят в публичный `535c4a6` и применяются отдельно).
- Подтверждено по `git ls-remote`: аннотированный тег `2.18` в `pjsip/pjproject` указывает на коммит `bd4a7189d83d94237b6f42f3b8274664dbe6ff94` (полное совпадение с планом).
- Локально на Windows доступны `git`, `g++ 16.1.0` (MinGW-W64 posix), `cmake 4.4.1`, `ninja`, `python 3.15.2`, `docker` CLI (daemon Docker Desktop на момент проверки не запущен); JDK/Android SDK/NDK/SWIG на хосте отсутствуют.

### Что сделано и принятые решения
- Заполнена карта проекта в `AGENTS.md`, декомпозированы все этапы миграции в `docs/PLAN.md`, описана архитектура и инварианты в `docs/ARCHITECTURE.md`, стратегия тестирования и полевые кейсы в `docs/TESTING.md`.
- Принято решение разделять `pjsip` и `legacy` стеки на уровне Gradle product flavors (`app/src/pjsip/` и `app/src/legacy/`): в одном APK физически существует только один SIP-стек, при этом legacy-код остаётся нетронутым до Этапа 5.
- Настроены `tools/check_invariants.py`, `tools/Dev.ps1` (чистый ASCII для PowerShell 5.1), `.githooks/pre-commit` (`core.hooksPath = .githooks`) и `native/Dockerfile`.
- Скорректирован `.gitattributes` (убрано принудительное CRLF для `.bat`, чтобы не создавать ложный diff на upstream `gradlew.bat`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (13 files checked in 22 ms)`, native C++ host tests skipped until 1.2).

## 2026-11-30 — Этап 1.2: Нативный C++-слой и сборка PJSIP 2.18

### Контекст и факты
- Из локально клонированного PJPROJECT 2.18 (`bd4a7189`) сверены реальные контракты upstream:
  - `pjlib/src/pj/os_core_unix.c` уже экспортирует `JNI_OnLoad` — дублировать его нельзя;
  - `pjsip-apps/src/swig/pjsua2jni.map` экспортирует только `JNI_On*;` и `Java_org_pjsip_*;`, поэтому JNI-класс `org.pjsip.gsm2sip.Gsm2SipJni` экспортируется из единой `libpjsua2.so` без патчей upstream;
  - в `pjmedia/signatures.h` используется `PJMEDIA_SIG_CLASS_APP('g', 's', 'm')` (а не `PJMEDIA_PORT_SIG`), а `PJSUA2_RAISE_ERROR` завязан на неквалифицированные `Error`/`string`/`THIS_FILE`, поэтому в `gsm_audio_port.cpp` используется прямой `throw pj::Error(...)`;
  - `Endpoint::codecEnum2()` возвращает `std::vector<CodecInfo>` по значению (`CodecInfoVector2`).

### Что сделано и принятые решения
- Реализованы `native/config_site.h`, `native/src/frame_queue.hpp`, `native/src/sip_filter_policy.hpp`, `native/src/sip_filter.hpp/.cpp`, `native/src/gsm_audio_port.hpp/.cpp`, `native/src/gsm2sip_jni.cpp`.
- Реализованы `native/build-pjsip.sh` (изолированные рабочие копии `pjproject-linux` и `pjproject-android`, верификация SHA `bd4a7189...`, единая `libpjsua2.so` с проверкой экспорта через `nm -D`) и `native/CMakeLists.txt` (C++17, `-Wall -Wextra -Werror -Wpedantic`, `CMAKE_EXPORT_COMPILE_COMMANDS=ON`).
- Написаны автотесты `native/tests/test_frame_queue.cpp` (7 наборов, включая многопоточные lossless и drift-drop стрессы), `native/tests/test_sip_filter_policy.cpp` (4 набора) и `native/tests/test_pjsip_integration.cpp` (для Linux-сборки с PJPROJECT 2.18).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS:
  - `INVARIANTS OK (26 files checked in 18 ms)`
  - CMake/Ninja сборка `test_frame_queue` и `test_sip_filter_policy` без предупреждений
  - `ctest --output-on-failure`: `100% tests passed out of 2` (`frame_queue` 0.07 s, `sip_filter_policy` 0.01 s).

## 2026-11-30 — Этап 1.3: Kotlin `SipEngine`, доменные правила, `PjSipEngine` и Gradle flavor `pjsip`

### Контекст и факты
- Сверены реальные SWIG-контракты PJPROJECT 2.18 (`pjsua2.i`, `symbols.i`, `MyApp.java`, `account.hpp`, `call.hpp`, `media.hpp`, `endpoint.hpp`):
  - `pjsua2.i` перехватывает и проглатывает `UnsatisfiedLinkError` при загрузке `libpjsua2.so` — поэтому `Gsm2SipJni.ensureLoaded()` явно загружает `c++_shared` и `pjsua2` и вызывает `nativeSelfTest()`;
  - флаги `PJMEDIA_STREAM_DTMF_IS_UPDATE = (1 << 0)` и `PJMEDIA_STREAM_DTMF_IS_END = (1 << 1)` определены в `pjmedia/stream.h` и не реэкспортируются в `symbols.i`, поэтому заданы явными константами в `PjSipEngine`;
  - проверены точные типы полей `MediaConfig`/`UaConfig`/`LogConfig` (`unsigned` → Java `long`, `sndAutoCloseTime` → `int`, `pj_uint8_t` → `short`).

### Что сделано и принятые решения
- Создан чистый доменный слой `app/src/main/java/com/callagent/gateway/sip/engine/` без зависимостей от `android.*` и `org.pjsip.*`: `SipModels`, `SipEngine`, `SipGatewayRuntime`, `SipConfigValidator`, `SipHeaderParser`, `RegistrationBackoffPolicy`, `DtmfTimestampTracker`, `CallMediaReadinessTracker`.
- Реализован PJSIP-адаптер в `app/src/pjsip/`: `Gsm2SipJni`, `PjSipNativeBridge`, `PjSipEngine` (выделенный поток `sip-control`, фильтр до транспортов, UDP+TCP:5062, null-dev, `sndAutoCloseTime=-1`, `textCount=0`, PCMA/PCMU/G722, 603 на REFER и Replaces, debounced `handleIpChange`, явный `delete()` вне колбэков, Stage 1 тон/эхо/тишина), `PjCallOrchestrator`, `SipGatewayRuntimeFactory`.
- Реализован legacy-адаптер `app/src/legacy/.../SipGatewayRuntimeFactory.kt` и минимальная привязка `GatewayService.kt` к `SipGatewayRuntime` (файлы legacy SIP/RTP и `CallOrchestrator.kt` не изменялись).
- Настроен `app/build.gradle.kts` с product flavors `pjsip` (`arm64-v8a`) и `legacy`, а также `packaging.jniLibs.useLegacyPackaging = false` (`extractNativeLibs=false`).
- Написаны 5 JVM unit-тест классов в `app/src/test/java/com/callagent/gateway/sip/engine/`.
- Сужен `.gitignore` и `tools/check_invariants.py` с `org/pjsip/` до `org/pjsip/pjsua2/`, чтобы `Gsm2SipJni.kt` отслеживался в Git и проверялся инвариантами.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (45 files checked in 24 ms)`, `ctest`: `100% tests passed out of 2`).
- Docker daemon на локальной Windows-машине остановлен (`docker info` rc=1); прогон `build-pjsip.sh` и `./gradlew` перенесён на запуск в Docker / Linux сборочном сервере.

## 2026-11-30 — Ревью R1: устранение дефектов перед полевой приёмкой и полный Docker/Linux/Android прогон

### Контекст и факты
- Проведено двухэтапное код-ревью (первый проход + углублённый аудит с проверкой реальных исходников PJPROJECT 2.18) всех изменений Этапа 1.
- На локальной Windows-машине запущен Docker (`gsm2sip-pjsip-builder:latest`), что позволило впервые прогнать всю цепочку Linux-тестов, Android NDK кросс-сборки, Gradle unit-тестов и верификации APK.
- Во время добавления живого интеграционного теста `onUnload` в `test_pjsip_integration.cpp` подтверждён критичный контракт `pjsip/src/pjsip/sip_endpoint.c:305-315` (`unload_module`): callback `mod->unload()` **не имеет права** сбрасывать `mod->id = -1`, иначе срабатывает `pj_assert(mod->id >= 0)` в PJSIP — PJSIP сам очищает `endpt->modules[mod->id]` и выставляет `mod->id = -1` после возврата `unload()`.

### Что сделано и принятые решения
- **Жизненный цикл PJSIP и сеть (`PjSipEngine.kt`, `GatewayService.kt`, `SipGatewayRuntime.kt`):**
  - В `PjSipEngine`: передача владения `LogWriter` в `Endpoint` (`writer.swigReleaseOwnership()`, без двойного `delete()`), безопасные хелперы `executeOnControl`/`submitOnControl`/`scheduleOnControl` с защитой от `RejectedExecutionException` в SWIG-колбэках, повторное разрешение DNS для фильтра `allowedIps_` при ретраях и после первого `200 OK`, `@Volatile toneGenerator` и корректный `stopTransmit` при hold/inactive.
  - В `GatewayService`: добавлен флаг `SipGatewayRuntime.managesOwnRegistrationBackoff` и `fatalConfigError` — `onCapabilitiesChanged` больше не разрушает `PjSipEngine` во время backoff (`15 с..5 мин`) и не запускает бесконечный цикл рестартов при запрещённых TLS/SRTP; `stopGateway()` вынесен на фоновый поток с синхронизацией `stopRuntimeSync` против ANR на Main Thread.
- **Сборка и строгая изоляция одного стека (`app/build.gradle.kts`, `native/build-pjsip.sh`, `native/config_site.h`, `build.sh`):**
  - Исключение legacy SIP/RTP/CallOrchestrator/G722Codec из `compilePjsip*`; перенос `PcmaCodecTest` в `app/src/testLegacy/`; `PJMEDIA_HAS_SPEEX_AEC 0`; `--disable-libsrtp`, `--disable-android-mediacodec`, `ANDROID_NDK_HOME` fallback, `PJPROJECT_DIR`, `PJSIP_JOBS`, `--no-hardlinks`, строгая проверка экспортов `nm`.
- **C++ SIP-фильтр (`native/src/sip_filter.cpp`, `native/tests/test_pjsip_integration.cpp`):**
  - Реализован `onUnload` (сброс `g_installed` без трогания `mod->id`), удаление пустого `Allow:` (`pj_list_erase`), добавлены живые UDP-тесты `403`, тихого drop `ACK`, `405` с `Allow` без `MESSAGE` и `onUnload`.
- **Оркестрация, GSM и парсинг SIP (`PjCallOrchestrator.kt`, `GsmCallManager.kt`, `SipHeaderParser.kt`, `SmsReceiver.kt`):**
  - Однопоточный `pj-bridge` и сопоставление `SipCallHandle(callId, generation)`; восстановлена обработка раннего отбоя GSM в `GSM_DIALING` до привязки `activeGsmCall`; защита от MMI/USSD (`*`/`#`) в `SipHeaderParser`, `PjCallOrchestrator` и `GsmCallManager.makeCall`; dual-SIM определение `own_number_slot_<slot>` + E.164; таймаут `SIP_ANSWER_TIMEOUT_MS` для dialler-вызовов; bounded `stop()`; изоляция call-waiting второго GSM-вызова в `GsmCallManager` без разрушения `activeCall` и аудио-маршрута; строгая очистка `P-Asserted-Identity` (ASCII-цифры и ведущий `+`, без `#`) и `lastIndexOf('<')` в `extractSipUser`; отключение SMS→SIP в `pjsip` flavor (`supportsSipMessages = false`) и маскировка номеров в logcat.
- **Гигиена и инварианты:** устранены CRLF в `setup.sh`, `app/build.gradle.kts`, `GsmCallManager.kt`, `SmsReceiver.kt`, `PcmaCodecTest.kt`; расширен `tools/check_invariants.py` (54 файла).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (54 files checked in 46 ms)`, host CTest `2/2`: `frame_queue`, `sip_filter_policy`).
- Docker `cmake --build native/build-linux -j && ctest --test-dir native/build-linux --output-on-failure -V` — PASS (`3/3` в `1.62 s`: `frame_queue`, `sip_filter_policy`, `pjsip_integration` с живыми UDP-тестами фильтра и `onUnload`).
- Docker `env -u ANDROID_NDK_ROOT ./native/build-pjsip.sh --target=android` — PASS (`libpjsua2.so` 7.1M, `libc++_shared.so` 1.8M, `nm -D` экспорты `JNI_OnLoad` и `Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeSelfTest` OK).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL`: `testPjsipDebugUnitTest` `35/35`, `testLegacyDebugUnitTest` `34/34`, оба debug APK собраны).
- Docker `aapt2` / `zipalign -c -v 4` / `dexdump` на `app-pjsip-debug.apk` — PASS (`extractNativeLibs=false`, `Verification succesful`, `DEX_SINGLE_STACK_CLEAN`).

## 2026-11-30 — Этап 2: Выделение `GsmAudioEngine`, `PlaybackPacer` и подключение GSM↔SIP аудио (`2.1` + `2.2`)

### Контекст и факты
- Пользователь провёл полевую проверку Этапа 1 (`v1.5.0-pjsip.1`) на реальном телефоне и подтвердил: базовый SIP-обмен работает корректно, в RTP идёт заглушка (тон 440 Гц), требуется переход к Этапу 2 (реальный GSM-звук).
- В `app/src/main/` без изменений в legacy `RtpSession.kt` напрямую переиспользованы `DeviceProfile` (`sm6150()`), `RootShell`, `GsmCallManager`, `CaptureSource`, `AudioRecordSource`, `RootPcm`, `RootPcmCapture`, `DtmfRelay`.
- Сверены реальные SWIG-классы PJSUA2 (`StreamStat.java`, `RtcpStat.java`, `RtcpStreamStat.java`, `MathStat.java`, `JbufState.java`) перед добавлением `getCallStreamStatSummary()`.

### Что сделано и принятые решения
- **Этап 2.1 (`88f7b96`):**
  - Выделены `GsmAudioDsp.kt` (чистый DSP, soft limiter с коленом 24576, 5 мс fade-in, mono->stereo, 4-tap Catmull-Rom 8→16 кГц и 3-tap `[1,2,1]/4` 16→8 кГц, `EchoNoiseGate`), `PlaybackPacer.kt` (64-битное разворачивание unsigned 32-bit `playbackHeadPosition`, целевой запас 40 мс строго ниже буфера `AudioTrack`, автоматический fallback на 20 мс wall-clock после 100 мс застоя счётчика и возврат при возобновлении, `writeCompleteFrame` с завершением partial writes без busy-spin), `AudioFramePipe.kt` (`PjSipAudioFramePipe` поверх `DirectByteBuffer`), `AudioHalDrainParser.kt` и `GsmAudioEngine.kt` (с сериализацией конкурентного `stop()` во время `initAudio()` через `initFinished` latch + `startThread.interrupt()`, и приоритетом `THREAD_PRIORITY_URGENT_AUDIO` для `GSM-Play`/`GSM-Capt`).
  - Написан 21 детерминированный unit-тест (`GsmAudioDspTest=10`, `PlaybackPacerTest=6`, `AudioHalDrainParserTest=5`).
- **Этап 2.2:**
  - `Stage1AudioMode.GSM_BRIDGE` стал режимом по умолчанию в `SipConfig` и `SipGatewayRuntimeFactory` (диагностические `tone`/`loopback`/`silence` сохранены через `stage1_audio_mode`).
  - В `PjSipEngine`: `GatewayCall` фиксирует `boundPortRate` (8000 или 16000) при первом активном медиа и не меняет порт при hold/resume/re-INVITE/смене кодека (конференц-мост PJMEDIA ресемплирует автоматически); `ToneGenerator` создаётся только в режиме `TONE`; добавлен `getCallStreamStatSummary(handle)` с таймаутом 250 мс и явным `stat.delete()`.
  - В `PjCallOrchestrator`: добавлен асинхронный запуск `GsmAudioSession` на `pj-audio-life` (с `ensureRecordAudioAppOps`), независимый от `callGeneration` поллер освобождения `AUDIO_DEVICE_OUT_TELEPHONY_TX` на `pj-hal-drain` (устраняет баг legacy `CallOrchestrator`, где смена поколения сбрасывала ожидание HAL drain), задержка и входящих GSM, и исходящих SIP→GSM (с `180 Ringing`) до готовности HAL, передача `setAgentMuted` и 10-секундной телеметрии в `BridgeListener.onRtpStats`.
  - Добавлены 4 Robolectric-теста в `PjCallOrchestratorTest` (итого 8 тестов в классе).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (62 files checked in 39 ms)`, host CTest `2/2`).
- Docker `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` в `1.71 s`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL`, 0 предупреждений в новом/изменённом коде Stage 2):
  - `testPjsipDebugUnitTest`: **60/60** (`PjCallOrchestratorTest=8`, `AudioHalDrainParserTest=5`, `GsmAudioDspTest=10`, `PlaybackPacerTest=6`, `DtmfTest=13`, `CallMediaReadinessTrackerTest=2`, `DtmfTimestampTrackerTest=3`, `RegistrationBackoffPolicyTest=2`, `SipConfigValidatorTest=5`, `SipHeaderParserTest=6`);
  - `testLegacyDebugUnitTest`: **34/34**.
- Docker `aapt2` / `zipalign -c -v 4` / `unzip` / `dexdump` на `app-pjsip-debug.apk` — PASS (`extractNativeLibs=false`, `Verification succesful`, `libc++_shared.so` + `libpjsua2.so` STORED `compress_type=0`, `DEX: SINGLE_STACK_CLEAN + GsmAudioEngine present`).
---

## 2026-12-01 — Этап 2.3: разбор реального дампа звонка и полевой хотфикс (Default Dialer self-heal, `localIp` в PJSIP, `srtp_enabled`)

### Контекст и расследование
- Проанализированы реальный `pcap`-дамп вызова (`FreeSWITCH 172.16.10.113:5160 -> 192.168.105.92:5062`, `X-GSM-Forward: +79048526868`) и лог `pjsip.log` с телефона:
  - SIP-сигналинг по проводу полностью корректен (`INVITE` → `100 Trying` → `180 Ringing` с `Allow` без `MESSAGE` → `408 Request Timeout` через ровно 45.0 с → `ACK` через 0.1 мс).
  - Причина непрохождения звонка (подтверждена пользователем): приложение не было назначено звонилкой по умолчанию (Default Dialer), поэтому Android Telecom не привязывал `GsmCallService` и `onGsmCallActive` никогда не приходил. После назначения Default Dialer звонки заработали. На Qualcomm-устройствах с Magisk-модулем `PermissionController` скрыт overlay-файлом `.replace`, из-за чего интерактивный `RoleManager`-диалог недоступен, а `GatewayService.checkDefaultDialer()` ранее лишь писал `WARNING` без попытки самовосстановления через root (в отличие от `checkSmsPermission()` и `forceAllowRecordAudio()`).
  - В `pjsip.log` также обнаружен второй реальный баг: при старте `PjSipEngine` не передавал `localIp` (`GatewayService.getLocalIp()`) в PJSIP `TransportConfig` и медиа-конфиг, из-за чего `pj_gethostip()` публиковал сотовый IP (`13.13.158.91:5062`) вместо Wi-Fi LAN IP (`192.168.105.92:5062`) до случайного срабатывания `handleIpChange`.
  - Третий баг: в `MainActivity` чекбокс `cbCfgSrtp` отключается при снятом `cbCfgTls`, но сохраняет старое `srtp_enabled=true` в `SharedPreferences`; `pjsip` `SipGatewayRuntimeFactory` читал его без учёта `sip_tls`, что могло блокировать запуск при выключенном TLS.

### Принятые решения и изменения
- **`DefaultDialerHelper.kt` + `GatewayService.kt` + `MainActivity.kt`:**
  - Вынесен чистый тестируемый `DefaultDialerHelper.ensureDefaultDialer(...)`: если приложение уже Default Dialer — zero root calls; иначе последовательно пробует `cmd telecom set-default-dialer`, `cmd role add-role-holder --user 0 android.app.role.DIALER` (API >= 29) и `telecom set-default-dialer` + `settings put secure dialer_default_application`, останавливаясь сразу после подтверждения роли.
  - В `MainActivity.requestDefaultDialerRole()` добавлен `try/catch` вокруг `startActivityForResult`, чтобы скрытый Magisk-ом `PermissionController` не ронял `MainActivity.onCreate()`.
- **Привязка `localIp` в PJSIP (`SipModels.kt`, `SipConfigValidator.kt`, `SipEngine.kt`, `SipGatewayRuntime.kt`, `PjSipEngine.kt`, `SipGatewayRuntimeFactory.kt`, `GatewayService.kt`):**
  - Добавлено поле `SipConfig.localIp` и чистый нормализатор `SipConfigValidator.normalizeLocalIp` (отбрасывает пустые, `0.0.0.0`, `::` и невалидные строки).
  - В `PjSipEngine`: `localIp` задаётся в `udpCfg.publicAddress`, `tcpCfg.publicAddress` и `accCfg.mediaConfig.transportConfig.publicAddress` (сокеты по-прежнему биндятся на `0.0.0.0`, но в `Via`/`Contact`/SDP `c=` сразу публикуется правильный LAN IP).
  - В `handleIpChange(newLocalIp)` обновляется `activeConfig.localIp` и вызывается `account.modify(...)` для обновления `rtp_cfg.public_addr` перед `ep.handleIpChange(param)`.
- **Устаревший `srtp_enabled` (`SipGatewayRuntimeFactory.kt` pjsip):** `srtpEnabled = tlsEnabled && prefs.getBoolean("srtp_enabled", false)` (соответствует `MainActivity` и legacy `SipClient`; прямой `SipConfig(srtpEnabled = true)` в `SipConfigValidator` по-прежнему жёстко отклоняется).
- **Тесты и инварианты:** добавлены `DefaultDialerHelperTest` (5 тестов), тест `normalizesLocalIpAndDropsUnspecifiedOrInvalidValues` в `SipConfigValidatorTest` (+1), обновлены `PjCallOrchestratorTest` и `tools/check_invariants.py`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (64 files checked)`, host CTest `2/2`).
- Docker `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` в `1.71 s`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL`, 0 предупреждений в новом/изменённом коде):
  - `testPjsipDebugUnitTest`: **66/66**;
  - `testLegacyDebugUnitTest`: **40/40**.
---

## 2026-12-01 — Этап 2.4: отключение 1-буквенных компактных SIP-заголовков (`use_compact_form = PJ_FALSE`)

### Контекст и причина
- Пользователь указал, что в исходящих SIP-пакетах приложения заголовки приходят в 1-буквенном сокращении RFC 3261 (`v:`, `i:`, `f:`, `t:`, `m:`, `l:`), и привёл эталонный вид SIP-пакета с полными именами заголовков (`Via:`, `From:`, `To:`, `Call-ID:`, `Contact:`, `Content-Type:`, `Content-Length:`).
- По умолчанию в PJPROJECT 2.18 `PJSIP_ENCODE_SHORT_HNAME = 0` (`use_compact_form = PJ_FALSE`), но на Этапе 1.2 в `native/src/sip_filter.cpp` было явно выставлено `pjsip_cfg()->endpt.use_compact_form = PJ_TRUE`.

### Что сделано
- В `native/src/sip_filter.cpp` (`installSipFilter`) и `native/src/sip_filter.hpp` явно выставлен `pjsip_cfg()->endpt.use_compact_form = PJ_FALSE` (с минимальным набором MVP-кодеков и `textCount = 0` исходящий `INVITE` с полными заголовками остаётся ~1170 байт < 1300 байт UDP, а более крупные запросы автоматически уходят по TCP).
- В `native/tests/test_pjsip_integration.cpp` добавлены проверки `use_compact_form == PJ_FALSE` и wire-level проверки живых UDP-ответов `403`/`405` (`Via:`, `From:`, `To:`, `Call-ID:`, `Content-Length:` присутствуют; 1-буквенные `v:`, `f:`, `t:`, `i:`, `l:` отсутствуют).
- Обновлён KDoc в `PjSipEngine.kt`; пересобраны `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` и `app-pjsip-debug.apk`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (64 files checked)`, host CTest `2/2`).
- Docker `cmake --build native/build-linux -j && ctest --test-dir native/build-linux --output-on-failure -V` — PASS (`3/3` в `1.63 s`: `frame_queue`, `sip_filter_policy`, `pjsip_integration`).
- Docker `./native/build-pjsip.sh --target=android` — PASS (`libpjsua2.so` 7.1M, `libc++_shared.so` 1.8M, экспорты `nm -D` OK).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL`).
---

## 2026-12-01 — Этап 3.1: полные сценарии вызовов, RFC-матрица, DTMF RFC 4733, hold/re-INVITE/UPDATE, RTP-таймаут и восстановление Wi-Fi

### Контекст и сверка с исходниками PJSIP 2.18
Перед реализацией проверены фактические контракты PJPROJECT 2.18 (`native/.deps/pjproject`):
- `pjsip/src/pjsua-lib/pjsua_call.c:737`: `pjsua_call_setting_default()` устанавливает `opt->txt_cnt = 1`. Без явного перехвата `onCallRxOffer` / `onCallRxReinvite` / `onCallTxOffer` входящий `re-INVITE` или `UPDATE` мог вернуть в SDP линию `m=text`.
- `pjsip/src/pjsua-lib/pjsua_media.c:4497-4516`: удалённое удержание (`a=sendonly` / `a=inactive`) даёт `PJSUA_CALL_MEDIA_REMOTE_HOLD`; сохранение подключения `GsmAudioPort` в этом состоянии пропускает MOH в GSM-плечо, а признак `onHold = true` ставит RTP-таймаут на паузу.
- `pjmedia/src/pjmedia/stream.c:1538-1566`: детектор DTMF в PJSIP сравнивает `event == last_dtmf && duration >= last_dtmf_dur` без учёта RTP timestamp, поэтому подряд идущие одинаковые цифры могут приходить с `IS_UPDATE`; наш `DtmfTimestampTracker` опирается строго на `timestampMs` и корректно различает повторы.
- `pjmedia/src/pjmedia/rtcp.c:360`: `sess->stat.rx.pkt++` инкрементируется на каждом входящем RTP-пакете, что делает `stat.rtcp.rxStat.pkt` точным источником для 30-секундного контроля активности RTP.

### Что сделано
- **Чистый домен (`app/src/main/java/com/callagent/gateway/sip/engine/`):**
  - Созданы `GsmDisconnectSipMapper.kt` (паритет с legacy `CallOrchestrator.sipStatusFor`: `486`/`603`/`404`/`484`/`403`/`480`/`503`/`487`) и `RtpInactivityMonitor.kt` (hold-aware 30 с автомат контроля RTP).
  - Добавлен `SipStreamStats` в `SipModels.kt`, метод `SipEngine.getCallStreamStats(handle)` и параметр `onHold: Boolean = false` в `SipEngine.Listener.onCallMediaActive` + `CallMediaReadinessTracker`.
- **PJSIP адаптер (`app/src/pjsip/`):**
  - В `PjSipEngine.kt` явно настроены RFC 4028 Session Timers (`PJSUA_SIP_TIMER_OPTIONAL`, `Min-SE: 90`, `Session-Expires: 1800`) и `PJSUA_CALL_HOLD_TYPE_RFC3264`; переопределены `onCallRxOffer`, `onCallRxReinvite`, `onCallTxOffer` (`audioCount=1, videoCount=0, textCount=0`); реализовано различение `ACTIVE` vs `REMOTE_HOLD` и `getCallStreamStats()` с явным `stat.delete()`.
  - В `PjCallOrchestrator.kt` подключены `GsmDisconnectSipMapper`, немедленный разрыв по `Call.STATE_DISCONNECTING`, 250 мс GSM state watchdog, 30 с таймаут ожидания `180`/`183` с повторами и 70 с таймаут ответа на GSM → SIP (включая `183` early media → `200 OK` → `BRIDGED`), hold-aware 30 с RTP inactivity watchdog и защита `onDtmfReceived`.
- **Восстановление сети (`GatewayService.kt`):** добавлен флаг `networkWasLost`, чтобы после обрыва Wi-Fi и возврата с тем же IP немедленно вызывался `handleNetworkIpChanged(newIp)` (пересоздание транспортов и перерегистрация).
- **Документация и тесты:** создана `docs/RFC_MATRIX.md`, добавлены `GsmDisconnectSipMapperTest` (6), `RtpInactivityMonitorTest` (7), расширены `DtmfTimestampTrackerTest` (6), `CallMediaReadinessTrackerTest` (3) и `PjCallOrchestratorTest` (14, +6 Robolectric-тестов Stage 3).

### Пойманные и исправленные дефекты при верификации
- `RtpInactivityMonitorTest.holdPausesTimeoutIndefinitelyAndResumeGrantsFreshWindow` выявил реальный баг: сброс `lastRxPackets = -1L` при `setHold(false)` в сочетании с `if (rxPackets > 0L) lastActivityMs = nowMs` приводил к тому, что старый кумулятивный счётчик пакетов до удержания ошибочно продлевал окно после возобновления. Исправлено: `lastRxPackets` сохраняется через hold/resume, обновляется во время hold (чтобы MOH-пакеты не маскировали обрыв после resume), а первая базовая выборка не сдвигает `lastActivityMs`; добавлен 7-й регрессионный тест `mohPacketsDuringHoldDoNotResetPostResumeTimeout`.
- В `PjCallOrchestratorTest.gsmDisconnectReasonMapsToSpecificSipStatusesAndDisconnectingTearsDownImmediately` устранена гонка тестового `AtomicReference` на асинхронном `pj-bridge` (переход на `ConcurrentLinkedQueue`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (69 files checked)`, host CTest `2/2`).
- Docker `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` в `1.64 s`: `frame_queue`, `sip_filter_policy`, `pjsip_integration`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL`, 0 предупреждений в новом/изменённом коде Stage 3):
  - `testPjsipDebugUnitTest`: **89/89**;
  - `testLegacyDebugUnitTest`: **57/57**.
---

## 2026-12-01 — Задача 3.2: полевой хотфикс звука SM6150 (deep-buffer `PlaybackPacer`, гонка `batchMixerSetup` и диагностика HAL)

### Расследование по PCAP и `logcat`
- Проанализированы 3 реальных захвата PCAP с FreeSWITCH (`6f1b08ad` исходящий `SIP -> GSM`, `fccf730d` и `8c2ecf3a` входящие `GSM -> SIP`) и 4 лога телефона (`full.log`, `gsmae.log`, `gwservice.log`, `pjcallorch.log`).
- Подтверждено: `BYE sip:mod_sofia@172.16.10.113:5160 SIP/2.0` — штатная маршрутизация внутри диалога по RFC 3261 §12.2.1.1 (на `Contact` из `INVITE` FreeSWITCH); SIP/RTP обмен чистый (`PCMA/8000`, `0%` потерь, `RX=407 / TX=406 pkt`), исходящий `6f1b08ad` передавал полноценный цифровой голос `VOICE_DOWNLINK` (`maxRMS=5183`).
- В `full.log` на входящем `GSM -> SIP` выявлены 2 точные причины отказа обоих направлений звука:
  1. **Deep-buffer `AudioTrack` (`minFrames=648, grantedFrames=800, lowLat=false`) vs `PlaybackPacer` (`targetReserve=320f` / 40 мс):** `320 < minFrames (648) <= startThresholdInFrames (800)`, из-за чего AudioFlinger не запускал воспроизведение (`AudioTrack playbackHeadPosition stalled at 0 (written=320); switched to 20 ms wall-clock pacing`), а после перехода обратно в `HEAD_TRACKED` буфер снова сливался ниже `minFrames`.
  2. **Гонка `VolEnforce` (`GsmCallManager.batchMixerSetup`) vs `GsmAudioEngine.initAudio()`:** на быстром входящем ответе (`200 OK` за `36 ms`) `AudioRecord(VOICE_DOWNLINK)` стартовал в `01:24:01.454` при `Voc Rec Config: 1` (uplink вместо downlink, что на SM6150 даёт `rawCapRMS = 2..6`), `AudioTrack.play()` стартовал в `01:24:01.601` при `Incall_Music Audio Mixer MultiMedia1/2/5 = Off`, а `VolEnforce` выполнился только в `01:24:01.825` (позже обоих потоков и поверх `mixerCaptureCmd`).
- Дополнительно отмечены: таймаут `Audio HAL TELEPHONY_TX drain timed out after 18000ms` и отсутствие строки `AUDIO:` на 8-секундном звонке (первый тик в `diagnosticsLoop` был через `3 + 10 = 13 s`).

### Принятые решения и изменения
- `GsmCallManager.kt`: добавлен `mixerSetupLatch` + `awaitMixerSetup(timeoutMs)` (сброс в `restoreAudio()`), без изменения поведения legacy-стека.
- `GsmAudioEngine.kt`: ожидание `awaitMixerSetup(2500 ms)` и повторный `setHalCallState(2)` до открытия `AudioRecord`/`AudioTrack`; понижение `startThresholdInFrames` до `minFrames` на API 31+ и расчёт цели буфера через `PlaybackPacer.recommendedTargetFrames`; сохранение до `target/chunk` свежих downlink-кадров при `drainStaleDownlinkFrames`; логирование `mode`, `startThr`, `STREAM_MUSIC` (и подъём `STREAM_MUSIC`, если он в нуле/mute при `silenceLocalAudio && playbackToTelephonyTx`); логирование восстановления `HEAD_TRACKED` после `CLOCK_FALLBACK`; первая сводка `AUDIO:` на `t = 5 s`.
- `PlaybackPacer.kt`: добавлены `allowFullBufferTarget` и `recommendedTargetFrames(...)` для deep-buffer vs low-latency треков.
- `AudioHalDrainParser.kt` + `PjCallOrchestrator.kt`: добавлен `describeTelephonyTxState(...)` для 1-строчного среза блока `AUDIO_DEVICE_OUT_TELEPHONY_TX` при таймауте drain.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (69 files checked)`, host CTest `2/2`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL` за `1m 10s`, 0 предупреждений в новом/изменённом коде):
  - `testPjsipDebugUnitTest`: **92/92** (`PlaybackPacerTest=8`, `AudioHalDrainParserTest=6`, `PjCallOrchestratorTest=14`);
  - `testLegacyDebugUnitTest`: **57/57**;
  - собран `app/build/outputs/apk/pjsip/debug/app-pjsip-debug.apk` (`13.3 MB`).


## 2026-12-01 — R2: Устранение всех 10 замечаний ревью кода (P1/P2/P3)

### Контекст
После внешнего ревью ветки `pjsip-migration` (`ffd6ce5`) были проверены все 10 замечаний (3 × P1, 5 × P2, 2 × P3) по исходному коду проекта и заголовочным файлам PJSIP 2.18 (`pjsua.h`, `pjsua2/endpoint.hpp`, `pjmedia/conference.c`, `pj/errno.h`). Все 10 замечаний подтверждены как реальные риски гонок, утечек или неточных ответов.

### Принятые решения и изменения
- **P1 #1 (осиротевший исходящий GSM-вызов после SIP CANCEL):** в `PjCallOrchestrator.kt` добавлен учёт `activePendingDial`, FIFO-буфер отменённых наборов `canceledPendingDials` и `orphanedGsmCalls` (`IdentityHashMap`). Поздний `Call` от отменённого набора немедленно сбрасывается через `gsmHanger(call)` и не может привязаться к следующему SIP-диалогу.
- **P1 #2 (преждевременный `onAudioStopped()` при повторном `stop()`):** в `GsmAudioEngine.kt` введён конечный автомат `LifecycleState` (`NEW/STARTING/RUNNING/STOPPING/STOPPED`) под `lifecycleLock` — один владелец остановки, коллбэк `onAudioStopped()` вызывается ровно один раз и строго после завершения очистки `GSM-Stop` и HAL.
- **P1 #3 (утечка исходящего SIP-диалога после таймаута `makeCall()`):** введён атомарный `CancelableCallAttempt` (`PjSipEngineSupport.kt`) и флаг `GatewayCall.abandoned` (`PjSipEngine.kt`) — при таймауте задача отменяется до `INVITE` либо немедленно сбрасывает созданный диалог с очисткой `activeCalls`.
- **P2 #4 (наследование медиасостояния и таймера на повторе после `183` + `503`):** добавлен `CallMediaReadinessTracker.resetSipLeg()`, вызываемый при повторе и в `placeInboundSipLeg()`; `scheduleSipAnswerTimeout(gen, handle)` привязан к `activeSipCall == handle` и защищён `!mediaReadiness.snapshot().callConfirmed`.
- **P2 #5 (гонка микшера SM6150 и 8 с readback `Mixer BEFORE`):** в `GsmCallManager.kt` добавлен однопоточный `MixerCommandSerializer` (`GsmMixer`) с поколением вызова; критичный `applyCriticalMixerSetup()` выполняется без `Mixer BEFORE`, `latch` открывается сразу после критичной записи, диагностический `Mixer AFTER` вынесен в отдельный поток; `mixerCaptureCmd` и `mixerIncallMusicCmd` сериализуются через ту же очередь; `GsmAudioEngine` явно обрабатывает `TIMED_OUT`/`FAILED`.
- **P2 #6 (объявление медиа готовым при ошибке `pjsua_conf_connect`):** в `native/src/gsm2sip_jni.cpp` добавлен откат `pjsua_conf_disconnect` при ошибке второго направления; в `PjSipEngine.kt` переопределён `Endpoint.onAudioMediaOpCompleted` (`GatewayEndpoint`) и введён `BidirectionalConfConnectTracker` (`PJ_SUCCESS`/`PJ_EEXISTS`), публикующий `onCallMediaActive` только после подтверждения обоих направлений и откатывающий полуоткрытое соединение при сбое.
- **P2 #7 (потеря восстановления Wi-Fi во время активного звонка):** выделен чистый доменный `NetworkRecoveryTracker.kt` (без `android.*`) и подключён в `GatewayService.kt` к `onLost`, `onAvailable`, `onCapabilitiesChanged` и `onLinkPropertiesChanged` с отложенным `flushDeferredNetworkRecovery()` при переходе моста в `IDLE`.
- **P2 #8 (ранний `STATE_DISCONNECTING` отправляет `480` до `DisconnectCause`):** в `PjCallOrchestrator.kt` причина читается сначала из `call.details?.disconnectCause`, а при `STATE_DISCONNECTING` в `GSM_DIALING` без причины действует ограниченное ожидание `gsmDisconnectCauseGraceMs = 500 ms` (с немедленным отбоем уже соединённых вызовов и без двойного опроса причины).
- **P3 #9 (MMI-номер превращался в `484` вместо `403`):** `SipHeaderParser.parseIncomingInvite` выставляет `isMmiCode = true`, пробрасываемый через `SipIncomingInvite` и `PjSipEngine` в `PjCallOrchestrator`, где проверка `403 Forbidden` выполняется раньше `484 Address Incomplete`.
- **P3 #10 (MOH-пакеты на remote hold продлевали пост-resume RTP-таймаут):** `RtpInactivityMonitor.setHold(..., currentRxPackets)` фиксирует базовый счётчик при выходе из hold; `PjCallOrchestrator` продолжает обновлять `rxPackets` во время remote hold при активном медиапотоке и передаёт актуальный baseline при resume.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (76 files checked)`, Windows host CTest `2/2`).
- Docker `./native/build-pjsip.sh --target=linux-test` — PASS (`3/3` в `1.64 s`, включая `TestEndpoint::onAudioMediaOpCompleted` и `pjsua_conf_connect(port8k, 9999) == PJ_EINVAL`).
- Docker `./native/build-pjsip.sh --target=android` — PASS (пересобран `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon` — PASS (`BUILD SUCCESSFUL`, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **119/119** (`PjCallOrchestratorTest=21`, `PjSipEngineSupportTest=6`, `GsmAudioEngineLifecycleTest=2`, `MixerCommandSerializerTest=4`, `NetworkRecoveryTrackerTest=5`, `RtpInactivityMonitorTest=8`, `SipHeaderParserTest=7`, `CallMediaReadinessTrackerTest=4`, и др.);
  - `testLegacyDebugUnitTest`: **69/69**;
  - собраны `app-pjsip-debug.apk` и `app-legacy-debug.apk`.

## 2026-12-01 — 3.3: Устранение ~0.9 с тишины в начале разговора на SM6150 (`7fe362e5.pcap`)

### Диагностика
По дампу исходящего вызова SIP → GSM (`7fe362e5-67b5-1240-42a1-c6c5217529b5.pcap`, `PCMA/8000`, `172.16.10.113:5160 ↔ 192.168.105.92:5062`) и логам `gsmae.log` установлена точная причина потери первой ~1 с разговора в записи:
- После `200 OK` (`11.3215 s`) и `ACK` (`11.322 s`) телефон отправил 43 подряд RTP-пакета (`pkt#00..42`, `+14.9 ms .. +854.4 ms` = **`~874 ms`**) с абсолютно чистыми цифровыми нулями (`0x0000` -> A-law `0xd5`, `uniq=1`, `rms=8`) — очередь uplink в `GsmAudioPort` пустовала, пока запускался `GsmAudioEngine`.
- Первый живой кадр `VOICE_DOWNLINK` (`uniq=2`, шумовая полка ±1 LSB) появился только на `pkt#43` (`+874.1 ms`), после чего пошла речь (`pkt#60`, `+1215.5 ms`).
- В эти `~874 ms` входили 4 последовательных задержки на критическом пути захвата:
  1. Синхронный `su`-вызов `ensureRecordAudioAppOps()` (`~100–250 ms`) уже после `200 OK`/`ACK`.
  2. Отложенный на `routeChangeDelayMs = 500 ms` запуск `applyCriticalMixerSetup()` (`Voc Rec Config 2`, `VOC_REC_DL = 1`) в `GsmCallManager.configureAudioBridge()`.
  3. Полный `Thread.sleep(500 ms)` (`audioRouteSettleDelayMs`) в `GsmAudioEngine.initAudio()` с нуля от момента входа в `initAudio()`, а не от времени `configureAudioBridge()`.
  4. Ожидание завершения `initPlaybackTrack()` (`enableIncallMusic()` + `AudioTrack.Builder` + `routePlaybackToTelephonyTx()`, `~150 ms`) до запуска потока `GSM-Capt`.

### Принятые решения и изменения
- **`DeviceProfile.kt`:** добавлен флаг `immediateMixerSetup: Boolean = false`, включён (`true`) в профиле `sm6150()`.
- **`GsmCallManager.kt`:**
  - фиксируется `audioBridgeConfiguredAtNs` при входе в `configureAudioBridge()` (сбрасывается в `restoreAudio()`) и добавлен `remainingRouteSettleDelayMs(settleDelayMs)` / `computeRemainingRouteSettleDelayMs(...)`;
  - в `MixerCommandSerializer` добавлен `scheduleDelayedCallCommand(expectedGen, delayMs, action)` (с защитой по поколению и отменой в `scheduleSetup`/`scheduleRestore`, не блокирующий `awaitSetup`);
  - при `immediateMixerSetup == true` критичная настройка микшера (`applyCriticalMixerSetup`) запускается немедленно (`delayMs = 0`), а повторное `enforceVolumes(am)` после переключения маршрута Telecom планируется отдельно через `routeChangeDelayMs` (`500 ms`).
- **`GsmAudioEngine.kt`:**
  - добавлена быстрая in-process проверка `isRecordAudioAllowedInProcess(context)` (`checkSelfPermission(RECORD_AUDIO)` + `AppOpsManager.unsafeCheckOpNoThrow/checkOpNoThrow == MODE_ALLOWED`) в `ensureRecordAudioAppOps(context, forceRootProbe = false)` — 0 мс и без `su`-форка, когда права уже выданы (в `reAssertAppOps()` на ретраях и 3-секундном проходе сохраняется `forceRootProbe = true`);
  - на профилях с `primeCaptureBeforePlayback = true` (SM6150) поток `GSM-Capt` запускается **немедленно** после `AudioRecord.startRecording()` — до ожидания остатка `audioRouteSettleDelayMs` и создания `AudioTrack` (`initPlaybackTrack`), при этом сам `AudioTrack` по-прежнему защищён полными 500 мс от момента `configureAudioBridge()`;
  - выделен общий `releaseWorkersAndResources()`, используемый и в `cleanupPartialInit()`, и в `GSM-Stop`, чтобы ранний `GSM-Capt` гарантированно завершался и освобождал `CaptureSource` до `onAudioStopped()`;
  - добавлен 1-строчный `INFO`-лог стартовых таймингов (`GsmAudioEngine init timing: ok=... mixerWait=...ms captureReady=...ms settleWait=...ms total=...ms earlyCapt=...`).
- **`PjCallOrchestrator.kt`:** добавлен асинхронный прогрев `preWarmAudioAppOps(gen)` на `audioLifecycleExecutor` при входе в `GSM_DIALING` / `GSM_RINGING` (с флагом `appOpsWarmedForGen`, исключающим повторный вызов в `startGsmAudioForBridgedCall`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (76 files checked)`, Windows host CTest `2/2`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 28s`, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **125/125** (`MixerCommandSerializerTest=6`, `GsmAudioEngineLifecycleTest=5`, `PjCallOrchestratorTest=22`, и все остальные);
  - `testLegacyDebugUnitTest`: **71/71**;
  - собраны свежие `app-pjsip-debug.apk` и `app-legacy-debug.apk`.
## 2026-12-01 — 4.1: INI-конфигурация, атомарный reload, файловые логи и headless служебная Activity

### Цель и архитектурные решения
Выполнен Этап 4 миграции (ТЗ §4.1–4.4) для `pjsip`-флейвора при полном сохранении обратной совместимости `legacy`-флейвора (legacy SIP/RTP и исходный GUI `MainActivity` в `app/src/legacy/`):
- **Чистые доменные пакеты `config/` и `logging/` (без `android.*` и `org.pjsip.*`, проверяется `check_invariants.py`):**
  - `GatewayIniParser`, `GatewayIniConfig` (8 секций: `[sip]`, `[security]`, `[media]`, `[gsm]`, `[audio]`, `[sms]`, `[logging]`, `[recovery]`), `GatewayIniValidator` (запрет неизвестных секций/ключей, дубликатов, удалённых `codec`/`call_monitor`, заглушек `callagent.pro`/`+49123123123123`, MMI `*`/`#` и `sip_tls=true`/`srtp_enabled=true` без тихого fallback);
  - `SharedPrefsMigrator` — однократная миграция из `SharedPreferences("gateway")` без переноса `codec`/`call_monitor`/заглушек и без затрагивания `SmsStore`/`SmsOutbox`/`CallLogStore`;
  - `ConfigReloadController` — детерминированный конечный автомат для всех 5 сценариев ТЗ §4.2 (startup wait при ошибке, сохранение рабочего конфига при ошибке в работе, коалесцирование и отложенное применение во время активного звонка с мгновенным live-применением неразрушающих параметров, откат при локальном сбое применения, отсутствие отката при недоступности SIP-сервера);
  - `LogLevel`, `LogRedactor` (редактура паролей, Digest `Authorization`/`Proxy-Authorization`, SRTP `a=crypto inline:...`, полей текста SMS и тела SIP `MESSAGE`) и `RotatingFileLogWriter` (формат `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`, права `0600`, жёсткая ротация `maxFileSizeBytes * maxFiles`, live `updatePolicy`).
- **Интеграция в Android-слой и операторские инструменты:**
  - `GatewayConfigManager` (`files/config/gateway.ini` `0600`, `FileObserver` каталога с debounce `300 ms` и SHA-256 дедупликацией) + `GatewayLog` (единый вывод в `logcat` и ротируемые файлы `files/logs/gateway.log[.1..N]`, `currentCallId`, маскированный `sip_trace`);
  - `GatewayService` и `BootReceiver` переведены на INI-жизненный цикл в `pjsip`-флейворе (`SipGatewayRuntimeFactory.usesIniConfig = true`), включая `ACTION_RELOAD_CONFIG`, режим ожидания валидного конфига на старте, отложенное применение на `IDLE` и автоматический откат при локальной ошибке `runtime.start()`;
  - `PjSipEngine` применяет настраиваемые границы backoff регистрации и направляет логи/трассировку PJSIP в `GatewayLog`; `PjCallOrchestrator` обновляет `GatewayLog.currentCallId`, использует `[audio].dump_audio` и провайдеры актуальных параметров; `GsmCallManager` и `DeviceProfile.forName()` поддерживают `[audio].profile`;
  - исходный GUI `MainActivity` перенесён в `app/src/legacy/java/com/callagent/gateway/MainActivity.kt`; для `pjsip` создана минимальная headless/read-only `MainActivity` на базе `android.app.Activity` (без AppCompat и без интерактивных контролов — только для `BOOT_COMPLETED` -> root `am start` -> `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` и `ACTION_DIAL` Default Dialer);
  - добавлены шаблон `docs/gateway.ini.example` (валидируется `check_invariants.py`) и скрипт атомарной доставки `tools/push-config.sh` (сохранение UID:GID, `0600`, `restorecon`, атомарный `mv`, опциональный `RELOAD_CONFIG`).

### Диагностика в ходе реализации
- Первая версия `app/src/pjsip/.../MainActivity.kt` наследовала `AppCompatActivity`, что в Robolectric без `isIncludeAndroidResources = true` вызывало `Resources$NotFoundException` / `IllegalStateException` при создании темы AppCompat. Перевод на чистую `android.app.Activity` (при `minSdk = 26` стандартные `checkSelfPermission`/`requestPermissions` доступны напрямую) устранил лишнюю зависимость от темы и оверхед AppCompat для headless служебной Activity, и оба теста `ServiceMainActivityTest` (включая проверку рендера `STATUS_ACTION`) прошли чисто.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (96 files checked)`, Windows host CTest `2/2`).
- Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 29s`, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **145/145** (`GatewayIniParserAndValidatorTest=6`, `SharedPrefsMigratorTest=2`, `ConfigReloadControllerTest=5`, `LogRedactorAndFileWriterTest=3`, `GatewayConfigManagerTest=2`, `ServiceMainActivityTest=2`, плюс все 125 тестов Этапов 1–3);
  - `testLegacyDebugUnitTest`: **87/87**;
  - собраны `app-pjsip-debug.apk` и `app-legacy-debug.apk`.
- Верификация `app-pjsip-debug.apk` в Docker: `android:extractNativeLibs=false`, `zipalign -c -v 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтвердил наличие Stage 4 классов и `0` legacy SIP/RTP классов.

## 2026-12-01 — R3: ревью проекта на ошибки без исправления рабочего кода

- Подготовлен [CODE_REVIEW_2026-12-01.md](CODE_REVIEW_2026-12-01.md) для исходников `636014f`: 8 замечаний (2 × P1, 6 × P2). Аудит кибербезопасности не выполнялся.
- P1: очистка root-shell блокируется в `BufferedReader.close()` до `process.destroy()`; выбор исходящей SIM читает старые preferences вместо INI.
- P2: звонок остаётся `BRIDGED` при отказе аудио; несериализованные применения INI теряют более свежую правку; pending GSM при HAL drain считается `IDLE` и не очищается при остановке; chmod наблюдаемого каталога создаёт собственное reload-событие; смешанные INI-правки откладывают также live-поля; уменьшение лимита логов сохраняет слишком большие архивы.
- Фактически запущено: Windows `.\tools\Dev.ps1 check` — PASS (96 файлов до отчёта, 97 после, 2/2 host CTest); Docker `cmake --build native/build-linux && ctest --test-dir native/build-linux --output-on-failure` — PASS (3/3, 1.62 s); Docker `./gradlew testPjsipDebugUnitTest --rerun testLegacyDebugUnitTest --rerun --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL in 45s`, 145/145 pjsip, 87/87 legacy, 0 failures/errors/skipped). Первый Gradle-запуск был `UP-TO-DATE`, поэтому тестовые задачи принудительно повторены.
- Дополнительные диагностические пробы из игнорируемого `build/review/`: 8/8 JVM/Robolectric (`BUILD SUCCESSFUL in 35s`) и 3/3 повтора Linux/inotify. Их assertions подтверждают наличие дефектов; исправлений и регрессионных тестов исправленного поведения в этой задаче нет.
- Обновлены PLAN, STATUS, TESTING и README. Рабочие Kotlin/C++/скрипты, защищённые зоны и два исходных незакоммиченных файла ТЗ не изменялись. Устройство и FreeSWITCH не использовались; APK/PJSIP Android заново не собирались; полевые проверки R3 остаются открытыми.

## 2026-12-01 — R3.1: устранение всех 8 замечаний ревью R3 (R3-01..R3-08)

### Контекст
Все 8 замечаний из [CODE_REVIEW_2026-12-01.md](CODE_REVIEW_2026-12-01.md) (2 × P1, 6 × P2) были верифицированы по исходному коду и исправлены вместе с постоянными регрессионными тестами в штатном наборе, без изменения защищённых зон (legacy SIP/RTP, `magisk/`, `linux/`, `native/.deps/pjproject`) и двух незакоммиченных файлов ТЗ.

### Принятые решения и изменения
- **R3-01 [P1] (`RootShell.kt`, `tools/check_invariants.py`):** вынесен общий `teardownShellLocked()` для `resetShell()` и `destroy()`: сначала отцепляются поля, инкрементируется `generation`, дренируется очередь и принудительно завершается процесс (`destroy()`/`destroyForcibly()`) с закрытием raw streams (`inputStream`/`outputStream`/`errorStream`), и только затем закрываются `BufferedReader`/`OutputStreamWriter` (при живом старом worker — асинхронно на daemon-потоке `RootShell-Close`, чтобы не блокироваться на мониторе `BufferedReader.lock`). Добавлен `expectedGeneration` для защиты свежего shell от позднего выхода старого worker и внутренний test seam `processFactory`/`resetForTesting()`. `RootShell.kt` нормализован в LF и включён в `MANAGED_FILES`.
- **R3-02 [P1] (`GsmCallManager.kt`, `PjCallOrchestrator.kt`, `pjsip/SipGatewayRuntimeFactory.kt`, `GatewayService.kt`):** добавлен `GsmCallManager.SimNumberLookup`, `@Volatile configuredSimNumbers` и параметр `simNumberLookup` в `makeCall()`/`findPhoneAccountForCid()`. В INI-режиме (`pjsip`) выбор исходящей SIM читает строго активную INI-конфигурацию (без fallback в `SharedPreferences("gateway")`) и обновляется при reload; `legacy`-флейвор передаёт `null` и сохраняет прежнее поведение.
- **R3-03 [P2] (`PjCallOrchestrator.kt`):** при `GsmAudioSession.start() == false`, исключении из `start()` или отказе `audioLifecycleExecutor` оркестратор гарантированно останавливает сессию, уведомляет `listener?.onError(...)` и вызывает `tearDown(...)` (разрыв обоих плеч SIP и GSM + возврат в `IDLE`). `tearDown()` не затирает `audioReady = false`, если `onAudioStopped()` уже был получен при неудавшемся старте.
- **R3-04 [P2] и R3-07 [P2] (`GatewayIniConfig.kt`, `ConfigReloadController.kt`, `GatewayService.kt`):**
  - в `ConfigReloadController` добавлено отслеживание `inFlightConfig`/`inFlightFingerprint` и методы `onApplySucceeded(..., callActive)`, `consumePending(callActive)`, `onApplyCancelled()`; дублирующиеся reload во время активного apply возвращают `NoChange`, а более свежие правки ставятся в очередь и применяются сразу после завершения текущего apply;
  - в `GatewayService` добавлен однопоточный `iniApplyExecutor` (`gateway-ini-apply`), сериализующий все `ApplyInitial`/`ApplyRestart` и последующие действия без параллельного запуска runtime;
  - в `GatewayIniConfig` добавлен `withLiveSettingsFrom(source)`, а `Action.DeferUntilIdle` теперь несёт `liveApplied` и `liveChangedKeys`: при смешанной правке во время активного звонка неразрушающие live-поля (`logging.*`, `audio.agent_vol_step`, `audio.audio_diag`, `sms.translit_ascii`, `recovery.screen_off_wifi_rescue`) применяются немедленно, пока restart-параметры ожидают `IDLE`.
- **R3-05 [P2] (`PjCallOrchestrator.kt`, `pjsip/SipGatewayRuntimeFactory.kt`):** `hasActiveOrPendingCall` учитывает `pendingIncomingGsm`, `pendingOutgoingSip` и `pendingDialNumber` и подключён в `SipGatewayRuntime.isCallActive`. `tearDown()` явно отклоняет/завершает `pendingIncomingGsm` и очищает pending-поля; завершение/таймаут `pendingIncomingGsm` или `pendingDialNumber` публикует `BridgeState.IDLE`, чтобы отложенные reload применялись без задержки.
- **R3-06 [P2] (`GatewayConfigManager.kt`):** `evaluateDiskConfig()` сделан строго read-only и больше не вызывает `chmod` на наблюдаемом каталоге; права выставляются только при создании каталога/миграции и в `startWatching()` до запуска `FileObserver`. Из `FileObserver` вынесен `shouldHandleObserverEvent(event, path)`, игнорирующий директорию `ATTRIB` (`path == null`) и `.tmp`-файлы.
- **R3-08 [P2] (`RotatingFileLogWriter.kt`):** `updatePolicy(maxFileSizeBytes, maxFiles)` закрывает поток, удаляет лишние архивы, обрезает активный файл и каждый оставшийся архив `.1..(maxFiles-1)` до `<= maxBytes` по границе строк UTF-8, удаляет неделимые сверхлимитные архивы с уплотнением индексов и синхронизирует `currentFileSize`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (100 files checked)`, Windows host CTest `2/2`).
- Docker `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` за `1.68 s`).
- Docker `./gradlew testPjsipDebugUnitTest --rerun testLegacyDebugUnitTest --rerun assemblePjsipDebug assembleLegacyDebug --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `55s`, 0 failures/errors/skipped, 0 новых предупреждений):
  - `testPjsipDebugUnitTest`: **159/159** (`RootShellTest=2`, `GsmSimSelectionTest=3`, `PjCallOrchestratorTest=26`, `ConfigReloadControllerTest=8`, `GatewayConfigManagerTest=3`, `LogRedactorAndFileWriterTest=4`, и все прежние наборы);
  - `testLegacyDebugUnitTest`: **91/91** (`ConfigReloadControllerTest=8`, `LogRedactorAndFileWriterTest=4`, и все прежние наборы).
- Верификация `app/build/outputs/apk/pjsip/debug/app-pjsip-debug.apk` (`13M`) в Docker: `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтвердил `0` legacy SIP/RTP классов.
- Устройство Poco X3 NFC и FreeSWITCH в этой задаче не использовались; полевые проверки R3 и Этапов 3–4 остаются открытыми.

## 2026-12-01 — 5.1: перенос полезного из `linux/`, удаление `linux/` и legacy SIP/RTP/GUI-кода

### Контекст
Выполнен кодовый объём Этапа 5 (ТЗ §4.5): полная очистка репозитория до единственного SIP/RTP-стека **PJSIP 2.18** с сохранением `magisk/`, GSM, SMS, `RootPcm`, `RootPcmCapture`, `CaptureSource`, `DeviceProfile`, `RootShell` и `CallLogStore`. Полевые приёмочные испытания на физическом Poco X3 NFC (100 звонков, 30 мин, 72 ч, 10 перезагрузок, восстановление ≤ 6 мин) выделены в отдельный пункт `5.2` (`TODO`).

### Перенесено из `linux/` до удаления
- `tools/ini-from-android-xml.py` + `tools/test_ini_from_android_xml.py` (3 Python unit-теста): оффлайн-конвертер `shared_prefs/gateway.xml` → канонический 8-секционный `gateway.ini` (права `0600` на POSIX, без вывода паролей в stdout, отбрасывание `codec`/`call_monitor`/заглушек `callagent.pro` и `+49123123123123`, поддержка `own_number_slot_0..3`, защита `--force`).
- `app/src/test/java/com/callagent/gateway/sms/TransliterateTest.kt` (3 JVM-теста по мотивам `linux/tests/test_main.c:test_sms_ascii`).
- `DtmfTest.endWithoutBeginPlaysAsPulse` (перенесено из `linux/tests/test_main.c:444-448`).

### Удалено и упрощено
- Удалены: каталог `linux/`, flavor `legacy` (`app/src/legacy/`, `app/src/testLegacy/`) и 11 заменённых legacy-файлов (`SipAuth.kt`, `SipCall.kt`, `SipClient.kt`, `SipMessage.kt`, `SipTransport.kt`, `bridge/CallOrchestrator.kt`, `RtpSession.kt`, `RtpPacket.kt`, `Srtp.kt`, `G722Codec.kt`, `StunClient.kt`).
- `Dtmf.kt` и `DtmfTest.kt`: оставлены только `DtmfSink` и `DtmfRelay` (6 тестов), удалены legacy `TelephoneEvent`, `Rfc4733`, `DtmfDetector`, `SipInfoDtmf`.
- `GatewayService.kt` и `BootReceiver.kt`: удалены мёртвые legacy `SharedPreferences`-ветки (включая заглушку `"callagent.pro"`, `applyConfigChange()`, `EXTRA_SERVER`/`PORT`/`USER`/`PASS` и `GatewayService.start(...)`); `onSmsSendRequest` читает `activeIniConfig?.sms?.translitAscii`; `ensureForegroundAndLocks()` вызывает `cancelStaleNotification()`.
- `app/build.gradle.kts` и `build.sh`: оставлен единственный flavor `pjsip` (убран `legacy` и временный блок `KotlinCompile.exclude(...)`).
- `tools/check_invariants.py` и `tools/Dev.ps1`: добавлен инвариант `check_stage5_cleanup` (отсутствие удалённых путей, `legacy` flavor и `"callagent.pro"` в `GatewayService.kt`) и запуск Python-тестов `tools/test_*.py` в `.\tools\Dev.ps1 check`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (102 files checked)`, Python `unittest` `3/3`, Windows host CTest `2/2`).
- Docker `ctest --test-dir native/build-linux --output-on-failure && bash -n build.sh && bash -n tools/push-config.sh` — PASS (`3/3` за `1.63 s`, синтаксис shell OK).
- Docker `./gradlew testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `3m`, `155/155` в 26 тест-классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений).
- Верификация `app-pjsip-debug.apk` (`13M`) и `app-pjsip-release.apk` (`12M`) в Docker: `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтвердил `0` legacy SIP/RTP/STUN/codec классов.
- Физическое устройство Poco X3 NFC и FreeSWITCH в этой задаче не использовались; итоговая полевая приёмка `5.2` остаётся открытой (`TODO`).

## 2026-12-01 — R4, ревью после этапа 5.1

На `3520a3b` выявлено восемь открытых замечаний. Две пробы на Kotlin-классах шлюза подтвердили несовместимость вывода Python-конвертера с валидатором и устаревшую ошибку при восстановлении рабочего INI. Windows gate прошёл, Linux CTest 3/3, Kotlin/Robolectric 155/155. Критерии исправления и границы полевой проверки приведены в [отчёте R4](CODE_REVIEW_R4.md).

## 2026-12-01 — R4.1: устранение всех 8 замечаний ревью R4 (`R4-01`..`R4-08`)

### Контекст
Закрыты все 8 подтверждённых замечаний пост-очисточного ревью [R4](CODE_REVIEW_R4.md) (3 × P1, 4 × P2, 1 × P3) с добавлением постоянных регрессионных автотестов (+2 Python, +10 Kotlin/Robolectric) и инварианта `check_scripts_and_git_modes` без затрагивания защищённых зон (`magisk/`, `native/.deps/pjproject`).

### Внесённые исправления
- **R4-01 [P1] (`tools/ini-from-android-xml.py`, `tools/test_ini_from_android_xml.py`, `GatewayIniParserAndValidatorTest.kt`):** оффлайн-конвертер `shared_prefs/gateway.xml` → `gateway.ini` переведён строго на канонический набор ключей `GatewayIniValidator.ALLOWED_KEYS` (убраны невалидные `reg_retry_min_sec`, `reg_retry_max_sec`, `rtp_port_min`, `rtp_port_max`, `allowed_senders`; `agent_vol_step` ограничен `[-3, 3]` с предупреждением; отбрасываются MMI-номера и обе формы заглушки `+49123123123123`/`49123123123123`; пароли со спецсимволами квотируются). Python-тесты теперь напрямую сверяют каждый сгенерированный `[section].key` с `GatewayIniValidator.kt`, а новый JVM-тест в `GatewayIniParserAndValidatorTest` запускает реальный `tools/ini-from-android-xml.py` и проверяет результат реальным `GatewayIniValidator.parseAndValidate()`.
- **R4-02 [P1] и R4-07 [P2] (`tools/push-config.sh`, Git `100755`, `tools/check_invariants.py`):** переписана доставка в `tools/push-config.sh` — весь блок атомарной установки (`chown`/`chmod 0600`/`restorecon`/`mv`) и reload передаются через stdin в единый root-shell (`run_adb shell "su -c sh" <<'EOF' ... EOF`), устраняя разрыв многострочного `su -c "..."` на обычном нерутованном `adbd`; поддержаны `--serial`/`-s` и `--no-reload` в любом порядке. Выставлен Git-режим `100755` на `tools/push-config.sh`, `tools/ini-from-android-xml.py` и `tools/check_invariants.py` (все 7 исполняемых скриптов) и закреплён инвариантом `check_scripts_and_git_modes`.
- **R4-03 [P1] (`GsmAudioEngine.kt`, `PjCallOrchestrator.kt`):** добавлен `notifyFatalWorkerError(reason)` с `AtomicBoolean` при отказах `AudioTrack.play()`, `writeRootPlaybackFrame`, EOF `captureRootPcmLoop` и неперехваченных исключениях потоков; в `PjCallOrchestrator.startGsmAudioForBridgedCall()` добавлены флаги `startFinished`/`startSucceeded`, чтобы терминальная ошибка рабочего потока во время `BRIDGED` (или асинхронно до возврата `start()`) немедленно завершала оба плеча SIP и GSM, не ломая синхронный путь `R3-03` и игнорируя поздние callback от прошлых сессий (`callGeneration`/`activeAudioSession`).
- **R4-04 [P2] (`SipEngine.kt`, `PjSipEngine.kt`, `PjCallOrchestrator.kt`):** введён отдельный callback `SipEngine.Listener.onCallMediaConnectFailed(handle, reason)`. Отказ подключения направлений конференции PJMEDIA (в `onCallMediaState` или `onConfConnectCompleted`) больше не маскируется под `onCallMediaInactive` (hold) — оркестратор разрывает оба плеча и освобождает шлюз как до первого `BRIDGED`, так и при ошибке переподключения в активном вызове.
- **R4-05 [P2] (`PjSipEngine.kt`, `PjSipEngineSupportTest.kt`, `GatewayLogSipTraceTest.kt`):** поднята константа `PJSIP_CONSOLE_LEVEL = 4L` (согласовано с `PJSIP_LOG_LEVEL = 4L`), чтобы `pjsua_core.c::log_writer` доставлял дампы SIP RX/TX (`PJ_LOG(4,...)`) в `GatewayLogWriter`. Тестами подтверждены настройка уровня 4, классификатор `isSipWireTrace` и маскированная запись `GatewayLog.sipTrace` в `logcat` и `files/logs/gateway.log` при `sip_trace=true` с полным подавлением при `false`.
- **R4-06 [P2] (`ConfigReloadController.kt`, `GatewayService.kt`):** при совпадении SHA-256 с активной или отложенной конфигурацией (`Action.NoChange`) `ConfigReloadController` очищает устаревшую `lastError` и вычисляет актуальную метку через `deriveStatusLabel(currentLabel, hasRuntime)`, а `GatewayService` обновляет `configStatusLabel`/`configErrorSummary` (`CONFIG_ERROR -> OK`, `PENDING_RELOAD -> OK`, `CONFIG_ERROR -> PENDING_RELOAD`, `CONFIG_ERROR -> AUTOCONNECT_OFF`) без перезапуска SIP.
- **R4-08 [P3] (`GsmAudioEngine.kt`, `SipGatewayRuntime.kt`, `SipGatewayRuntimeFactory.kt`, `PjCallOrchestrator.kt`, `GatewayService.kt`):** флаг `audio.audio_diag` подключён от INI и `applyLiveSettings()` до `GsmAudioSession.audioDiagEnabled`: при включении во время разговора поток `GSM-Diag` добавляет дополнительную строку `AUDIO-DIAG:` (профиль, частоты, `volStep`, настройки и статистика очередей), не изменяя обязательную строку `AUDIO:`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (104 files checked)`, Python `unittest` `5/5`, Windows host CTest `2/2`).
- Docker Linux `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` за `1.65 s`), `bash -n build.sh tools/push-config.sh` OK, `git ls-files -s` подтвердил `100755`, функциональный тест `tools/push-config.sh` со stub-`adb` подтвердил передачу установки и reload через stdin в `su -c sh` и поддержку `--serial`/`--no-reload`.
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `57s`, `165/165` в 27 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 предупреждений компилятора).
- Верификация `app-pjsip-debug.apk` (`13M`) и `app-pjsip-release.apk` (`12M`) в Docker: `android:extractNativeLibs=false`, `zipalign -c 4` OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` подтвердил `0` legacy SIP/RTP/STUN/codec классов.
- Физическое устройство Poco X3 NFC (включая реальный нерутованный `adbd` + Magisk для `push-config.sh`, живые логи `sip_trace`/`audio_diag` и итоговую приёмку `5.2`) в этой задаче не использовались; полевые проверки остаются открытыми (`TODO`).

## 2026-12-01 — Выпуск локального pre-release `v1.5.0-rc.1` (`versionCode = 458`)

### Состав и параметры релиза
- Поднята версия приложения в `app/build.gradle.kts`: `versionCode = 458`, `versionName = "1.5.0-rc.1"` (защищённый `magisk/module.prop` не изменялся).
- Собраны локальные release-артефакты (без `git push`):
  - `gateway.apk` (`12M`, копия `app/build/outputs/apk/pjsip/release/app-pjsip-release.apk`): SHA-256 `4b6db40a7f0db6def2669519419bfc92edfacefe05ebb74ec342f1361e951378`
  - `gateway-magisk.zip` (`8.9M`, Magisk-модуль с `system/priv-app/Gateway/Gateway.apk`): SHA-256 `2d07484ffbf6a61a7db39c3e3be18e233ebe9b84a3ed2be2e1d886063b2adbbf`
- Создан локальный аннотированный Git-тег `v1.5.0-rc.1` на ветке `pjsip-migration`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`INVARIANTS OK (104 files checked)`, Python `unittest` `5/5`, Windows host CTest `2/2`).
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 56s`, `165/165` в 27 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped).
- Верификация `gateway.apk` и `gateway-magisk.zip` (Docker): `versionCode='458'`, `versionName='1.5.0-rc.1'`, `sdkVersion=26`, `targetSdkVersion=34`, `debuggable=false`, `extractNativeLibs=false`, `zipalign -c 4` OK, `apksigner verify` (APK Signature Scheme v2) OK, `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `dexdump` `0` legacy-классов, `unzip -tq gateway-magisk.zip` OK, SHA-256 встроенного `Gateway.apk` совпадает с `gateway.apk`.
- Полевая приёмка `5.2` на физическом Poco X3 NFC + FreeSWITCH 1.10.12 остаётся `TODO` и должна выполняться на данном `v1.5.0-rc.1` перед выпуском финального `v1.5.0`.

## 2026-12-01 — Автоназначение и гарантированный запрос роли Default Dialer при установке/запуске

### Причины проблемы
1. `GatewayService.checkDefaultDialer()` вызывался только внутри `initSipClient()` — на свежей установке без `gateway.ini` (или при `WAITING_FOR_CONFIG`/`autoconnect=false`) root self-heal вообще не запускался.
2. В `MainActivity.onCreate()` синхронно вызывались `requestPermissions()` и `RoleManager.createRequestRoleIntent(ROLE_DIALER)` в одной транзакции: на Android 12–15 второй системный диалог проглатывался поверх диалога разрешений; кроме того, отсутствовали fallback на `TelecomManager.ACTION_CHANGE_DEFAULT_DIALER` и `Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS`.
3. `BootReceiver.earlyPermissionSetup()` (запускаемый на `BOOT_COMPLETED` и `MY_PACKAGE_REPLACED`) выдавал `RECORD_AUDIO`, но не выставлял роль Default Dialer.
4. На Android 12–15 с `pm disable com.*permissioncontroller` (fallback в `magisk/service.sh`) `cmd role`/`cmd telecom` не могли достучаться до `RoleControllerService`.

### Исправления
- `DefaultDialerHelper.kt`: добавлен 4-й fallback-шаг (только если шаги 1–3 не помогли на API ≥ 29): временное включение отключённого `PermissionController` → `cmd role add-role-holder` + `cmd telecom set-default-dialer` → немедленное отключение, `killall` и восстановление `RECORD_AUDIO allow`.
- `GatewayService.kt`: добавлен `ensureDefaultDialerAsync("service-start")` в начале `startGatewayFromIni()` (до ветвления на `WaitForValidConfig`), а `STATUS_ACTION` дополнен `default_dialer` / `default_dialer_pkg`.
- `BootReceiver.kt`: в `earlyPermissionSetup()` добавлен вызов `DefaultDialerHelper.ensureDefaultDialer(...)`.
- `MainActivity.kt`: устранена гонка двух диалогов (при нехватке разрешений запрос Default Dialer запускается в `onRequestPermissionsResult()`), сначала выполняется автоматический root self-heal, а при его отказе/отсутствии root обязательно запускается системный диалог (`RoleManager` → `ACTION_CHANGE_DEFAULT_DIALER` → `ACTION_MANAGE_DEFAULT_APPS_SETTINGS`); на экране добавлена строка `Default dialer: YES/NO` (с повторным открытием диалога по тапу, без добавления `Button`/`EditText`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`104` файла, `5/5` Python, `2/2` Windows CTest).
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m`, **169/169** в 27 классах: `DefaultDialerHelperTest=6`, `ServiceMainActivityTest=5`, 0 предупреждений в новом коде/тестах).
- Пересобраны и верифицированы локальные артефакты (`extractNativeLibs=false`, `zipalign`, `apksigner v2`, `unzip -tq`):
  - `gateway.apk` (`12M`): SHA-256 `de62894be40f488adb4b105e12f04124e7876a43726b1ad7acced8deaa780f62`
  - `gateway-magisk.zip` (`8.9M`): SHA-256 `deb1eb0188857d46dfd17a402cab046a2ad4bf7b60608434dd50452f26707fe4`
- Полевая проверка на реальном Poco X3 NFC (с Magisk и на чистой установке APK) ожидает прогона на устройстве.

## 2026-12-01 — Обновление `tools/push-config.sh` на `adb shell -T su`

### Изменения
- В `tools/push-config.sh` переведены оба вызова root-оболочки на `run_adb shell -T su <<'EOF'` (отключение PTY флагом `-T` предотвращает зависания/артефакты PTY при передаче скрипта в Magisk `su` через stdin) и добавлено явное предупреждение `WARN: reload intent failed` при сбое `am start-foreground-service`/`am startservice`, с сохранением поддержки `--serial`/`-s`, `--no-reload`, кавычек `<<'EOF'` и Git-режима `100755`.
- Синхронизирован инвариант `check_scripts_and_git_modes` в `tools/check_invariants.py` (`shell -T su <<`) и документация (`docs/ARCHITECTURE.md`, `docs/STATUS.md`, `docs/TESTING.md`).

### Проверки
- `.\tools\Dev.ps1 check` — PASS (`104` файла, Python `5/5`, Windows CTest `2/2`).
- Docker Linux `bash -n tools/push-config.sh` + функциональный прогон `tools/push-config.sh` со stub-`adb` (подтверждены вызовы `shell -T su`, `--serial`, `--no-reload`, предупреждение при сбое reload и Git-режим `100755`).
## 2026-12-01 — Полевой хотфикс `F1`: ~4 с задержка SIP `BYE` и 18 с таймаут HAL drain на SM6150 (Android 15)

### Расследование (PCAP `9b79e134` + `logcat` + `dumpsys media.audio_flinger`)
1. **Причина ~4.0 с задержки SIP `BYE` и ~3.95 с тишины `0xd5` в RTP после отбоя GSM:**
   - Сопоставление PCAP (`19:03:45.795` `200 OK` / `19:04:06.751` `BYE`) и лога телефона (`+0.458 s` сдвиг часов) показало, что Telecom/модем сообщил `GSM call disconnected (cause=1)` мгновенно (`19:04:02.273` ↔ `+26.14s` PCAP, сразу по окончании речи).
   - Однако `PjCallOrchestrator.tearDown()` вызывал `audio.stop()` **до** `sipEngine.hangup(sip)`. Внутри `GsmAudioEngine.stop()` синхронно на потоке `pj-bridge` сначала сбрасывался HAL (`call_state=1` в `19:04:02.372`), а затем вызывался `initialCap?.close()` (`AudioRecord.stop()`), который в `audioserver` SM6150 блокировался на **3.92–4.05 с** (воспроизвелось на обоих звонках: `19:04:02.273 -> 19:04:06.293` и `19:16:31.294 -> 19:16:35.341`). Пока `pj-bridge` стоял в `AudioRecord.stop()`, `BYE` не отправлялся, а PJMEDIA слал пустые `0xd5` кадры в RTP.
2. **Причина 18-секундного `Audio HAL TELEPHONY_TX drain timed out after 18000ms (dump=empty)` и 9 перезапусков `RootShell`:**
   - Диагностический прогон `dumpsys -t 3 media.audio_flinger` на телефоне подтвердил, что оба потока `0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX)` уже перешли в `threadLoop_standby` / `Standby: yes` ещё за ~1 с до завершения `GSM-Stop` (`19:04:05.388` и `19:16:34.312`), но в хвосте дампа поток `0x1 (AUDIO_DEVICE_OUT_EARPIECE)` (`Standby: no`) подвешивал `dumpsys` до его дефолтного 10 с таймаута.
   - Вызов `RootShell.execForOutput("dumpsys media.audio_flinger 2>/dev/null", timeoutMs = 2_000L)` гарантированно истекал по 2 с таймауту раньше `dumpsys`, каждый раз убивая и перезапуская `su` (`gen 36..44`, `gen 45..53`), возвращая `""` (`dump=empty`) и выжигая все 18 с окна `audioStopSettleDelayMs`.

### Исправления
- `PjCallOrchestrator.kt`: в `tearDown()` вызов `sipEngine.hangup(...)` перенесён **до** `audio.stop()`, чтобы `BYE` уходил немедленно при отбое GSM; для опроса HAL drain введена команда `AUDIO_FLINGER_DUMP_CMD = "dumpsys -t 1 media.audio_flinger 2>/dev/null"` с `AUDIO_FLINGER_DUMP_TIMEOUT_MS = 3_500L` (1 с таймаут `dumpsys` возвращает уже выведенные блоки `TELEPHONY_TX` до срабатывания сторожа `RootShell`).
- `GsmAudioEngine.kt`: `stop()` сделан строго неблокирующим на вызывающем потоке; закрытие `AudioRecord`, ожидание `initFinished`, `releaseWorkersAndResources()` (с `AudioTrack.pause()` + `flush()` до `stop()` + `release()`) и сброс HAL (`stopHalAudioImmediately()` + `restoreHalCallParams()` **после** закрытия `AudioRecord`/`AudioTrack`, чтобы не рвать голосовую сессию DSP под активными дескрипторами) перенесены в `GSM-Stop` с подробной телеметрией времени `GsmAudioEngine stopped cleanly (total=..., capClose=..., initWait=..., join=..., capRel=..., trkRel=..., hal=...)`.
- `AudioHalDrainParser.kt`: строгий отбор блоков по заголовку `Output devices:` с `AUDIO_DEVICE_OUT_TELEPHONY_TX`, отсечение следующего потока по границе `Output|Input|Direct output|Offload|Mmap|Duplicating thread` и поддержка многострочного `Hal stream dump:` в Android 15.
- Добавлено 6 регрессионных тестов (`AudioHalDrainParserTest` +3, `GsmAudioEngineLifecycleTest` +1, `PjCallOrchestratorTest` +2).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`104` управляемых файла, `5/5` Python-тестов, `2/2` Windows host CTest).
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 6s`, **175/175** в 27 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 предупреждений компилятора).
- Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`BUILD SUCCESSFUL` за `47s`), пересобраны и верифицированы локальные артефакты (`zip testzip=None`, встроенный `Gateway.apk` побитно совпадает с `gateway.apk`):
  - `gateway.apk` (`12 071 418` байт): SHA-256 `8d7bf383bc9fc3919d060374e4572412654a3a3d855e71faaa53942e905618ba`
  - `gateway-magisk.zip` (`9 248 837` байт): SHA-256 `a451c97a84e895d4f5d43d8ea85b13885d8ac35c42f24374655187e4ce75f1ec`
- Повторная полевая проверка на Poco X3 NFC + FreeSWITCH 1.10.12 (задержка `BYE`, разбивка `GsmAudioEngine stopped cleanly` и быстрый `Audio HAL TELEPHONY_TX ready` без перезапусков `RootShell`) ожидает установки обновлённого `gateway-magisk.zip`.
## 2026-12-01 — `F2`: Аудит и устранение всех источников звука/писков/вибрации на телефоне-шлюзе

### Найденные источники утечки звука во внешнюю среду
1. `GsmCallManager.restoreAudio()` после каждого звонка размьючивал `STREAM_VOICE_CALL` и поднимал громкость до 67% — из-за этого на `onCallRemoved` громко звучал системный писк окончания вызова (`TONE_CALL_ENDED`), а на следующем исходящем звонке (`DIALING`/`CONNECTING` до `ACTIVE`) в динамик уходили гудки КПВ и «занято».
2. `GsmCallManager.enforceVolumes()` в самом начале безусловно делал `ADJUST_UNMUTE` на `STREAM_VOICE_CALL` перед `if (profile.silenceLocalAudio) ADJUST_MUTE`, создавая короткий всплеск/щелчок динамика при каждом из 3–4 вызовов за звонок, и не понижал уровень `STREAM_VOICE_CALL` до минимума (и молча глотал `SecurityException`).
3. `DeviceProfile.sm6150().mixerSetupCmd` содержал устаревший `tinymix 'Voice Rx Device Mute' 0 ...` (рудимент акустического захвата), открывавший динамик на первые ~200–500 мс звонка до выполнения `mixerCaptureCmd` (`Voice Rx Device Mute 1`), а `mixerIncallMusicCmd` не переподтверждал `Voice Rx Device Mute 1`.
4. Локальные писки DTMF (`Call.playDtmfTone` → `STREAM_DTMF` при `dtmf_tone=1`), call-waiting писки, системные звуки Android (`STREAM_NOTIFICATION`, `STREAM_SYSTEM`, `STREAM_ALARM`, звуки блокировки/зарядки/нажатий) и вибрация (при `setStreamVolume(STREAM_RING, 0)` система переходила в `RINGER_MODE_VIBRATE`) не отключались.
5. `GsmCallService` не перехватывал `onCallAudioStateChanged` при переключении `EARPIECE -> SPEAKER` (Android AudioPolicyService хранит громкость/мьют раздельно для каждого устройства вывода), а `onCallStateChanged(STATE_RINGING)` не глушил рингтон.

### Исправления
- Создан `DeviceSilenceHelper.kt` (`NON_CALL_SILENT_STREAMS = [RING, NOTIFICATION, SYSTEM, DTMF, ALARM]`, без `STREAM_MUSIC` — критично для `incall_music`), `silenceAudioStreams(...)` и пакетная root-команда `buildRootSilenceCommand(...)` (`dtmf_tone=0`, `sound_effects_enabled=0`, `lockscreen_sounds_enabled=0`, `charging_sounds_enabled=0`, отключение вибрации, `mode_ringer=0` + `cmd audio set-ringer-mode SILENT`, `cmd media_session volume --stream 1/2/4/5/8 --set 0`, без `--stream 3`).
- `DeviceProfile.kt` (`sm6150()`): `Voice Rx Device Mute 1 4294967295 20` в `mixerSetupCmd` и `mixerIncallMusicCmd`.
- `GsmCallManager.kt` + `GsmCallService.kt`: убран `ADJUST_UNMUTE` перед `ADJUST_MUTE`; добавлено глушение на `makeCall`, `onCallAdded`, всех состояниях `onCallStateChanged`, вторичном call-waiting и `onCallAudioStateChanged`; в `restoreStreamsAfterCall()` для `silenceLocalAudio = true` `STREAM_VOICE_CALL` остаётся замьюченным между звонками.
- `GatewayService.kt`: применение `DeviceSilenceHelper` в `onCreate()` (in-process + root) и при смене `[audio].profile`; явные `setSound(null, null)` и `enableVibration(false)` на `NotificationChannel`.
- Проверено, что `PjSipEngine` всегда использует `audDevManager().setNullDev()` и не открывает физические динамики.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest).
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `2m 1s`, **182/182** в 28 классах, вкл. `DeviceSilenceHelperTest=7`, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений).
- Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`BUILD SUCCESSFUL` за `50s`), пересобраны и верифицированы локальные артефакты (`zip testzip=None`, встроенный `Gateway.apk` совпадает с `gateway.apk`):
  - `gateway.apk` (`12 075 514` байт): SHA-256 `0163e1424d2c9488df123f05d50c61a83f08f896ae40139a12ce6902907b303d`
  - `gateway-magisk.zip` (`9 250 854` байт): SHA-256 `97043b37d7f0982786528ddaee6f3cafc243ba26791f50ea54189d5d90a9169e`
- Физическая проверка полной тишины телефона на Poco X3 NFC (входящий/исходящий набор, КПВ, активный разговор, DTMF, call-waiting, сброс вызова) ожидает установки обновлённого `gateway-magisk.zip`.

## 2026-12-01 — `F3`: Автоназначение Default Dialer при установке/загрузке Magisk и гарантированный запрос при запуске

### Причины проблемы
1. `magisk/service.sh` при установке/загрузке модуля выдавал runtime-разрешения и отключал `PermissionController`, но никогда не назначал `com.callagent.gateway` приложением для звонков по умолчанию (`ROLE_DIALER`).
2. При автозагрузке `BootReceiver` запускал `MainActivity` с `boot_launch=true`: `onCreate()` делал `moveTaskToBack(true); return` без проверки Default Dialer. Когда пользователь позже открывал приложение (возврат к существующей `MainActivity` из launcher/Recents), вызывался только `onResume()`, где проверки Default Dialer не было вообще.
3. При отключённом `PermissionController` системный `TelecomManager.ACTION_CHANGE_DEFAULT_DIALER` (`ChangeDefaultDialerDialog`) на Android 10–15 завершался с `RESULT_CANCELED` молча без исключения и без показа UI, при этом старый код выставлял `dialerPromptLaunched = true` и больше ничего не показывал.
4. Параллельные вызовы `DefaultDialerHelper.ensureDefaultDialer()` из `BootReceiver`, `GatewayService` и `MainActivity` могли накладываться друг на друга (гонка `pm enable` vs `pm disable`/`killall`), а шаг 4 не использовал `cmd role set-bypassing-role-qualification true`, ограничивался 1 попыткой с `sleep 1` и таймаутом `8_000 ms`.

### Исправления
- `magisk/service.sh` *(по прямому согласованию пользователя)*: добавлена `set_default_dialer()` сразу после `pm grant` и в отложенном проходе `sleep 45` (динамический поиск отключённых `*permissioncontroller*`, `pm enable`, `cmd role set-bypassing-role-qualification true`, до 5 повторов `cmd role add-role-holder` + `cmd telecom set-default-dialer` + `settings put secure dialer_default_application` с проверкой `cmd telecom get-default-dialer`, возврат `bypassing=false`, повторное отключение/убийство `PermissionController` и подтверждение `appops RECORD_AUDIO allow`).
- `DefaultDialerHelper.kt` + `GatewayService.kt` + `BootReceiver.kt` + `MainActivity.kt`: сериализация `synchronized(ensureLock)`, динамический поиск отключённых `*permissioncontroller*`, `set-bypassing-role-qualification true/false`, до 3 повторов и увеличение root-таймаута до `15_000 ms`.
- `MainActivity.kt`: проверка роли Default Dialer в `onResume()` с учётом `bootLaunchBackgrounding` и сбросом `dialerPromptLaunched` в `onStop()`; видимый fallback `AlertDialog` (`showDefaultDialerFallbackDialog()`: «Сделать по умолчанию» / «Настройки» / «Позже») при `onActivityResult(REQ_DEFAULT_DIALER)` без полученной роли или при недоступности системных интентов; очистка диалога в `onDestroy()`.
- Добавлено 5 регрессионных тестов (`DefaultDialerHelperTest` +2: `8/8`, `ServiceMainActivityTest` +3: `8/8`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest).
- Docker `sh -n magisk/service.sh` — PASS (LF, UTF-8 без BOM).
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `1m 1s`, **187/187** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений).
- Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`BUILD SUCCESSFUL` за `47s`), пересобраны и верифицированы локальные артефакты (`zip testzip=None`, встроенный `Gateway.apk` побитно совпадает с `gateway.apk`, встроенный `service.sh` содержит `set_default_dialer`):
  - `gateway.apk` (`12 075 514` байт): SHA-256 `acc31b73265bef7e0731de9035cbb1c423af5e9134adc0475eeef162b56b316e`
  - `gateway-magisk.zip` (`9 253 198` байт): SHA-256 `55a220daa6971ae292b0a2afdeceb35a9be8e3858ce4a07e12fe7128096217f4`
- Полевая проверка на Poco X3 NFC (свежая установка `gateway-magisk.zip` + перезагрузка и запуск без роли Default Dialer) ожидает установки обновлённого `gateway-magisk.zip`.

## 2026-12-02 — `F4`: Zero-touch автостарт после установки Magisk и автоинициализация `files/` для автоматического деплоя

### Причина проблемы
После свежей установки `gateway-magisk.zip` и перезагрузки Android помечает новый системный пакет `com.callagent.gateway` флагом `FLAG_STOPPED` (`stopped=true`) до первого явного запуска. Из-за этого:
1. Android не доставляет `ACTION_BOOT_COMPLETED` в `BootReceiver`, и приложение вообще не стартует после установки/перезагрузки.
2. Каталог `/data/user/0/com.callagent.gateway/files` создаётся только при первом обращении приложения к `context.filesDir`, поэтому автоматический SSH/ADB-деплой `gateway.ini` падал с `ERROR: /data/user/0/com.callagent.gateway/files does not exist (launch app once first)`.

### Исправления
- `magisk/service.sh`: добавлена `autostart_gateway()` сразу после `set_default_dialer` и повторно в `sleep 45` (чистый POSIX `sh`-проверщик `[sip] autoconnect = false`, проверка `dumpsys activity services`, до 5 попыток `am start --user 0 -n "$PKG/.MainActivity" --ez boot_launch true` для снятия `FLAG_STOPPED` и нативного создания `files/`/`config/`/`logs/` + запуска `GatewayService` в TOP-состоянии, fallback на `am start-foreground-service`, и аварийное создание `files/config/` с `UID:GID` от `/data/user/0/$PKG`, `0700` и `restorecon -R`).
- `tools/push-config.sh`: автоинициализация отсутствующего `files/` через `am start --user 0` (до 5 с ожидания) + fallback `mkdir`/`chown`/`0700`/`restorecon` (отказ только если сам `/data/user/0/$PKG` отсутствует); при reload запуск `MainActivity --ez boot_launch true`, если `GatewayService` ещё не запущен.
- `MainActivity.kt` + `GatewayService.kt`: `onNewIntent(boot_launch=true)` вызывает `GatewayService.startFromConfig(..., bootLaunch = true)`; `ACTION_APPLY_CONFIG`/`ACTION_RELOAD_CONFIG` вызывают `startForeground(...)` перед `handleIniReloadEvent(...)`.
- Добавлен регрессионный тест `ServiceMainActivityTest.onNewIntentWithBootLaunchStartsGatewayServiceAndStaysBackground` (`9/9`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest).
- Docker `sh -n magisk/service.sh && bash -n tools/push-config.sh` + функциональный тест POSIX-парсера `autoconnect` под `/bin/sh` (`got_a=true`, `got_b=false`) и stub-`adb` тест `tools/push-config.sh` — PASS.
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `55s`, **188/188** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений).
- Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`BUILD SUCCESSFUL` за `44s`), пересобраны и верифицированы локальные артефакты (`zip testzip=None`, встроенный `Gateway.apk` совпадает с `gateway.apk`, встроенный `service.sh` содержит `set_default_dialer` и `autostart_gateway`):
  - `gateway.apk` (`12 075 514` байт): SHA-256 `2aacd5961f90aec1ce856e55b48a69d018dc4b1fb557ba160002420d750c6380`
  - `gateway-magisk.zip` (`9 254 346` байт): SHA-256 `813cbb6c486a2f2b90e3ff3760b17f3028211c7f522c4c5342e725b43cc2ee29`
- Полевая проверка на Poco X3 NFC (чистая установка `gateway-magisk.zip` + перезагрузка + автоматический SSH-деплой `gateway.ini` без касания телефона) ожидает прогона на устройстве.
## 2026-12-02 — `F5`: Жёсткий `SIGKILL`-лимит для `dumpsys media.audio_flinger`, защита `RootShell` и диагностика HAL drain

### Причина проблемы (`faklsjdfklas.log`)
Полевой лог с Poco X3 NFC (SM6150, LineageOS Android 15) показал, что даже после перехода на `dumpsys -t 1 media.audio_flinger 2>/dev/null` (`F1`) проба HAL drain 6 раз подряд упиралась в 3500 мс таймаут `RootShell`, каждый раз убивая/перезапуская `su` (`gen 6..11`) и завершаясь через 18 с строкой `WARN: Audio HAL TELEPHONY_TX drain timed out after 18000ms (dump=empty)`.
Причины по исходникам AOSP `frameworks/native/cmds/dumpsys/dumpsys.cpp` и `RootShell.kt`:
1. `Dumpsys::writeDump()` пишет вывод кусками напрямую через небуферизованный `android::base::WriteFully(STDOUT_FILENO, ...)`, однако сам процесс `dumpsys` не гарантирует выход за 1 с: при закрытии pipe удалённой стороной до возврата Binder IPC `stopDumpThread(true)` вызывает `activeThread_.join()`, `Dumpsys::main()` выходит через `return 0` (C++ `exit()` / разрушение `libbinder` вместо `_exit(0)`), а `sm_->checkService()` выполняется вне таймера `-t`.
2. Когда `RootShell.execForOutput(..., 3500L)` срабатывал по таймауту, он отбрасывал весь уже записанный в pipe вывод (`dump=empty`), убивал только `su` (оставляя осиротевший `dumpsys` конкурировать за dump-мьютекс `audioserver`) и респавнил `su` 6 раз подряд.
3. Дополнительно выявлена тонкая ошибка протокола `RootShell`: если принудительно убитый `dumpsys` оборвал вывод без завершающего `\n`, следующий `echo "___ROOT_SHELL_DONE___$?"` приклеивался к хвосту последней строки и не проходил проверку `line.startsWith(MARKER)`.

### Исправления
- **`PjCallOrchestrator.kt`:**
  - `AUDIO_FLINGER_DUMP_CMD` обёрнут в `timeout -s KILL 2 dumpsys -t 1 media.audio_flinger </dev/null 2>&1` (синтаксис проверен по исходникам Android Toybox и Magisk BusyBox 1.36.x) с чистым POSIX `sh`-fallback (`kill -9`) при отсутствии `timeout`, `</dev/null` для защиты stdin-канала `su`, `2>&1` для сохранения диагностики и завершающим `; echo` для гарантии новой строки перед маркером `RootShell`.
  - `AUDIO_FLINGER_DUMP_TIMEOUT_MS` увеличен с `3_500L` до `5_000L` (строго выше 2-секундного `SIGKILL`-лимита с запасом 3 с на очередь `RootShell`, чтобы `su` больше никогда не сбрасывался).
  - В `onAudioSessionStopped()` при пробах без строк `Output devices:` (`!AudioHalDrainParser.hasUsableOutput(dump)`) используется щадящий backoff-интервал `HAL_DRAIN_FAILED_POLL_INTERVAL_MS = 500L` (с ограничением по остатку до `deadlineNs`) вместо плотного опроса раз в 100 мс.
- **`AudioHalDrainParser.kt`:** добавлены `hasUsableOutput(...)`, защита от ложного `ready` при ошибках/таймаутах без `Output devices:` и при `DUMP TIMEOUT` до секции `TELEPHONY_TX` (с сохранением `ready = true`, если все блоки `AUDIO_DEVICE_OUT_TELEPHONY_TX` уже перешли в `Standby: yes` до хвостового таймаута `EARPIECE`), а `describeTelephonyTxState(...)` теперь явно выводит `dump=no-output-threads [...]` или `blocks=0 (dump timeout before TELEPHONY_TX)`.
- Добавлены 3 регрессионных теста (`AudioHalDrainParserTest` +2: `11/11`, `PjCallOrchestratorTest` +1: `32/32`).

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`106` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest).
- Docker `/bin/sh` smoke-тест точного `AUDIO_FLINGER_DUMP_CMD` против заглушки `dumpsys` (игнорирующей `SIGTERM` и обрывающей вывод без `\n`): `SYNTAX_OK`, `PRIMARY_ELAPSED=2s` (`PRIMARY_OK`), `FALLBACK_HANG_ELAPSED=2s` (`FALLBACK_HANG_OK`), `FALLBACK_FAST_ELAPSED=0s` (`FALLBACK_FAST_OK`), сохранены `AUDIO_DEVICE_OUT_TELEPHONY_TX`, `Standby: yes` и `^___ROOT_SHELL_DONE___`.
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL` за `2m 3s`, **191/191** в 28 классах, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 предупреждений компилятора).
- Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`BUILD SUCCESSFUL` за `43s`), пересобраны и верифицированы локальные артефакты (`zip testzip=None`, встроенный `Gateway.apk` побитно совпадает с `gateway.apk`):
  - `gateway.apk` (`12 075 514` байт): SHA-256 `63b1f9ffe4d3f1cc74fc2efe567b650c0ed66c6edb5239992b29b555dfe12a13`
  - `gateway-magisk.zip` (`9 255 298` байт): SHA-256 `9199eb858d069e8075f1f48a9c7bce1827cdd3e1488c23172b59791f9a6af41f`
- Полевая проверка отсутствия респавнов `RootShell` и быстрого `Audio HAL TELEPHONY_TX ready` на Poco X3 NFC ожидает установки обновлённого `gateway-magisk.zip`.
## 2026-12-02 — `R5`: Устранение 10 замечаний внешнего ревью (`BUG-01`..`BUG-08`, `BUG-10`, `BUG-11`)

### Объём и архитектурное решение по `BUG-09`
По результатам внешнего ревью кода (`gsm2sip-bug-fix-plan.md`, 11 замечаний: 3 × P2, 8 × P3) приняты и исправлены 10 замечаний (`BUG-01`..`BUG-08`, `BUG-10`, `BUG-11`).
Замечание **`BUG-09`** (отключение SMS-уведомлений в `magisk/service.sh` и присутствие `SmsReceiver`/`SmsSender`/`SmsOutbox`) **осознанно не применялось**:
1. Тишина системных SMS-уведомлений является частью требования полной акустической тишины шлюза (`F2`).
2. Сохранение SMS-классов необходимо для чистого переноса двух локальных SQLite SMS-коммитов заказчика (см. `docs/STATUS.md`).

### Исправления
1. **`RootShell.kt` (`BUG-01`, `BUG-11`):**
   - `awaitCommand()` разделён на ожидание старта команды в очереди (`queueWaitTimeoutMs = 60_000L`) и ожидание выполнения от `command.startedAtNs` (`timeoutMs`); при таймауте очереди команда удаляется без сброса исправного `su`; `drainPendingCommands()` корректно завершает оба `startedLatch` и `latch`.
   - Введены пер-процессные `intentionallyClosed` и `procRefusal`: `RootShell-Err` вызывает `reportDenied()` только после EOF stderr и реального завершения процесса `!proc.isAlive` при `!intentionallyClosed.get()`, а вывод дочерних команд (`Operation not allowed` / `Permission denied`) на живом `su` сбрасывается при успехе и не помечает root как отказавший.
2. **`PjSipEngine.kt` + `native/src/sip_filter_policy.hpp` (`BUG-02`, `BUG-05`):**
   - Добавлен выделенный демон-executor `sip-dns` (закрывается в `stop()`) и test seams (`dnsResolver`, `allowedIpsSink`, `dnsResolveTimeoutMs`, `dnsRetryDelayMs`); IPv4/IPv6-литералы обходят DNS, при сбое DNS raw hostname не попадает в `SipFilterPolicy` и планируется повторный резолв через `15s`.
   - `refreshAllowedServerIpsAsync()` вызывается вне потока `sip-control` из `retryRegistrationNow()`, `handleIpChange()`, `scheduleRegistrationRetryLocked()` и каждой успешной `GatewayAccount.onRegState(ok)` (устраняет устаревание списка IP при DNS failover / round-robin).
   - `SipFilterPolicy::normalizeIp()` обрезает IPv6 `%scope` (`fe80::1%wlan0` / `[FE80::1%eth0]` → `fe80::1`).
3. **`GsmCallManager.kt` (`BUG-03`, `BUG-10`):**
   - Реализован country-aware `samePhoneNumber(first, second, countryIso)` с учётом `subInfo?.countryIso` / `TelephonyManager.simCountryIso` / `networkCountryIso`, `PhoneNumberUtils.formatNumberToE164`, детерминированной нормализацией RU/KZ `8XXXXXXXXXX` ↔ `+7...`, US/CA 10-digit ↔ `+1...`, международного префикса `00`, точным сравнением коротких номеров (`1001`) и строгим запретом межстрановых совпадений (`+79001234567` vs `+19001234567`).
   - Аннотация `@SuppressLint("MissingPermission")` и `[headless]` KDoc перенесены с `SimNumberLookup` на `fun makeCall(...)`.
4. **`PjCallOrchestrator.kt` (`BUG-04`):**
   - Добавлен `cancelPendingDiallerForIncoming()` в `onIncomingCall()` (после валидации номера/MMI) и `onIncomingGsmCall()` (после busy-check), очищающий `pendingDialNumber` с логированием и уведомлением слушателя.
5. **`native/src/gsm2sip_jni.cpp` (`BUG-08`):**
   - Очереди `g_queues8k`/`g_queues16k` публикуются через `std::atomic_store_explicit`/`std::atomic_load_explicit`, убрав `g_portsMutex` с горячего пути `nativePushUplinkFrame`/`nativePopDownlinkFrame`/`nativeGetQueueStats`; добавлена проверка чётного `byteCount` и alignment-safe `std::memcpy` при невыровненном `DirectByteBuffer`. Пересобран `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` (`7.1M`, 0 предупреждений).
6. **`BootReceiver.kt` (`BUG-07`):**
   - Внедрён `goAsync()` с гарантированным `pendingResult?.finish()` в `finally`; инициализация логов, миграция, чтение/валидация INI, однократная выдача разрешений/Default Dialer (без 90 с цикла внутри ресивера) и root `am start` / fallback `GatewayService.startFromConfig` вынесены на поток `boot-receiver`.
7. **`magisk/service.sh` (`BUG-06`):**
   - Блок проверки/отключения `PermissionController` + `appops set RECORD_AUDIO allow` + 5 с верификация перенесены внутрь `( wait_for_pm ... ) &` сразу после `set_default_dialer` и до `autostart_gateway` (порядок строк `48 < 179 < 213 < 339`).
   - В POSIX INI-парсере `autostart_gateway()` добавлено отсечение хвостовых inline-комментариев `#`/`;` в строках `[section]` и `autoconnect = ...`.

### Фактически запущенные проверки
- `.\tools\Dev.ps1 check` — PASS (`107` управляемых файлов, `5/5` Python-тестов, `2/2` Windows host CTest: `frame_queue`, `sip_filter_policy`).
- Docker `magisk/service.sh`: `sh -n magisk/service.sh`, проверка порядка секций (`48 < 179 < 213 < 339`) и `SERVICE_SH_INI_TESTS_OK` (`false` / `true` / empty) — PASS.
- Docker Linux PJSIP 2.18 `ctest --test-dir native/build-linux --output-on-failure` — PASS (`3/3` за `1.76 s`: `frame_queue` `0.02s`, `sip_filter_policy` `0.00s`, `pjsip_integration` `1.68s`, сборка с `-Wall -Wextra -Werror`).
- Docker `./native/build-pjsip.sh --target=android` — PASS (`libpjsua2.so` `7.1M`, `libc++_shared.so` `1.8M`, `nm -D` экспорты OK, `-Wall -Wextra -Werror` 0 предупреждений).
- Docker `./gradlew --offline testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary` — PASS (`BUILD SUCCESSFUL`, **206/206** в 29 классах, `+15` тестов, `lintVitalPjsipRelease` OK, 0 failures/errors/skipped, 0 новых предупреждений).
- Docker `SKIP_INSTALL=1 ./build.sh release` — PASS (`BUILD SUCCESSFUL` за `50s`), пересобраны и верифицированы локальные артефакты (`zip testzip=None`, встроенный `Gateway.apk` побитно совпадает с `gateway.apk`, `service.sh` в LF с исправлениями `BUG-06`):
  - `gateway.apk` (`12 085 586` байт): SHA-256 `65b1cdb904745df24fb79c51b0bdc2c60cc4ef365ab45c889a61b53bd4812a34`
  - `gateway-magisk.zip` (`9 265 873` байт): SHA-256 `86bab72a372f00e43d95c2e06b2f317922a8545d1694ce611e672f913c16eb35`
- Полевая проверка исправлений `F5` и `R5` на Poco X3 NFC + FreeSWITCH 1.10.12 ожидает установки обновлённого `gateway-magisk.zip`.
