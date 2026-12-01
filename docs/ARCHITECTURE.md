# Архитектура системы — gsm2sip

Актуальное описание фактического устройства проекта, границ модулей, потоков данных, жёстких инвариантов и ограничений. Нереализованные элементы явно помечены как `planned`.
Детальная таблица соответствия стандартам RFC и параметрам PJSIP 2.18 ведётся в `docs/RFC_MATRIX.md`.

---

## 1. Назначение и границы

`gsm2sip` — внутренний Android-шлюз GSM↔SIP (`com.callagent.gateway`, `priv-app` через Magisk) на Xiaomi Poco X3 NFC (`surya`, LineageOS Android 15 / SDK 35, `arm64-v8a`), регистрирующийся на FreeSWITCH 1.10.12.

- **В границах MVP:** голосовые вызовы GSM → SIP и SIP → GSM (UDP + TCP, локальный порт 5062, RTP 30000–40000), кодеки PCMA / PCMU / G.722 + DTMF RFC 4733 (`telephone-event`), RFC 4028 Session Timers, RFC 3264 hold / `re-INVITE` / `UPDATE`, hold-aware 30 с контроль RTP-активности, единый INI-конфиг с безопасным атомарным reload, ротируемые файловые логи с маскированием секретов, headless служебная Activity, сохранение входящих SMS локально (перенос патча этапа П отдельно).
- **Вне границ MVP:** TLS и SRTP (отложены без срока; при включении в настройках шлюз обязан отказаться запускаться), отправка/пересылка SMS по SIP (`MESSAGE` отклоняется с `405` и убирается из `Allow`), видео, STUN/NAT (NAT между телефоном и FreeSWITCH отсутствует), поддержка других устройств вне существующих профилей.

---

## 2. Структура модулей и слоёв

На Этапе 5 (`5.1`) удалены каталог `linux/`, Gradle flavor `legacy` и заменённый legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI код; в репозитории остался единственный SIP/RTP-стек **PJSIP 2.18**. Зависимости направлены к чистым доменным правилам; `org.pjsip.*` строго изолирован в адаптере `app/src/pjsip/`:

### Платформенные Android-модули (`app/src/main/`)
- `app/src/main/java/com/callagent/gateway/service/` — `GatewayService` (foreground service `phoneCall|microphone`, сетевые колбэки с пробросом `localIp`, отслеживанием `networkWasLost` и `NetworkRecoveryTracker` с отложенным восстановлением после активного вызова, управление жизненным циклом INI-конфига), `DefaultDialerHelper` (самовосстановление роли Default Dialer через root `cmd telecom` / `cmd role`), `GatewayConfigManager`, `GatewayLog` (`logcat` + ротируемые файлы), `BootReceiver` (автозапуск через root `am start`), `CallLogStore`.
- `app/src/main/java/com/callagent/gateway/gsm/` — `GsmCallService` (`InCallService`), `GsmCallManager` (с сериализатором `MixerCommandSerializer`, поддержкой `[audio].profile` и `SimNumberLookup`/`configuredSimNumbers` для выбора исходящей SIM из INI), `CallConnectionService`.
- `app/src/main/java/com/callagent/gateway/rtp/` — `Dtmf.kt` (только `DtmfSink` и `DtmfRelay` для воспроизведения DTMF в GSM-модем; legacy RFC 4733 / Goertzel / SIP INFO удалены на Этапе 5), `RootPcm.kt`, `RootPcmCapture.kt`, `CaptureSource.kt`.
- `app/src/main/java/com/callagent/gateway/sms/` — `SmsReceiver`, `SmsSender`, `SmsStore`, `SmsOutbox`, `Transliterate` (сохранены для локального приёма/хранения SMS и интеграции с патчем этапа П).
- `app/src/main/java/com/callagent/gateway/DeviceProfile.kt` и `RootShell.kt` — аппаратные профили чипов (SM6150/Qualcomm, Exynos, MediaTek, Tensor) и потокобезопасный постоянный root-shell с безопасным teardown по таймауту.
- `magisk/` — Magisk-модуль (`priv-app`, разрешения, `tinymix`, `tinycap`, `tinypcm`). Состав не меняется.
- `tools/` — операторские и сборочные утилиты (`push-config.sh`, `ini-from-android-xml.py` — перенесено из `linux/` и приведено в точное соответствие со схемой `GatewayIniValidator`, `check_invariants.py`, `Dev.ps1`).

### Доменные и PJSIP 2.18 слои
| Слой | Расположение | Ответственность |
|---|---|---|
| Домен / контракты SIP | `app/src/main/java/com/callagent/gateway/sip/engine/` | `SipEngine` (вкл. `onCallMediaConnectFailed` отдельно от `onCallMediaInactive`), `SipModels` (вкл. `SipStreamStats`), `SipGatewayRuntime` (вкл. `setAudioDiagEnabled`), `SipConfigValidator`, `SipHeaderParser`, `RegistrationBackoffPolicy`, `DtmfTimestampTracker`, `CallMediaReadinessTracker` (с `mediaOnHold` и `resetSipLeg`), `GsmDisconnectSipMapper`, `RtpInactivityMonitor`, `NetworkRecoveryTracker`. Без зависимостей на `org.pjsip.*` и Android SDK. |
| Домен конфигурации | `app/src/main/java/com/callagent/gateway/config/` | `GatewayIniParser`, `GatewayIniConfig` (8 секций: `[sip]`, `[security]`, `[media]`, `[gsm]`, `[audio]`, `[sms]`, `[logging]`, `[recovery]`), `GatewayIniValidator`, `SharedPrefsMigrator` (однократная миграция без `codec`/`call_monitor`/заглушек), `ConfigReloadController` (все 5 правил ТЗ §4.2 + очистка `lastError` и `deriveStatusLabel` при восстановлении рабочего INI на `NoChange`). Без зависимостей на `android.*` и `org.pjsip.*`. |
| Домен логирования | `app/src/main/java/com/callagent/gateway/logging/` | `LogLevel`, `LogRedactor` (редактура паролей, Digest `Authorization`/`Proxy-Authorization`, SRTP `a=crypto inline:...`, тела SIP `MESSAGE`/SMS), `RotatingFileLogWriter` (формат `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`, жёсткая ротация `maxFileSizeBytes * maxFiles`, права `0600`). Без зависимостей на `android.*` и `org.pjsip.*`. |
| PJSIP адаптер + Headless Activity (Android) | `app/src/pjsip/` | `MainActivity` (минимальная read-only служебная `android.app.Activity` без интерактивного GUI — для `BOOT_COMPLETED` -> root `am start` -> `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` и `ACTION_DIAL` Default Dialer), `Gsm2SipJni`, `PjSipNativeBridge`, `PjSipEngine` (поток `sip-control`, PJSUA2 `Endpoint`/`Account`/`Call`, `BidirectionalConfConnectTracker` с `onCallMediaConnectFailed` на фатальном отказе подключения, отменяемая попытка `makeCall`, RFC 4028 Session Timers + RFC 3264 hold, audio-only guard, `GsmAudioPort` 8/16 кГц, `consoleLevel = 4` + `GatewayLogWriter` с маскированным `sip_trace`), `PjCallOrchestrator` (разрыв обоих плеч на `onCallMediaConnectFailed` и терминальном `onAudioError`), `SipGatewayRuntimeFactory`. |
| Нативный C++-слой | `native/src/` | Lock-free SPSC `FrameQueue`, `GsmAudioPort` (`pjmedia_port` + `pj::AudioMedia`), `SipFilterPolicy` + `pjsip_module` (`PJSIP_MOD_PRIORITY_TSX_LAYER - 1`), JNI-функции (`gsm2sip_jni.cpp` с откатом `pjsua_conf_connect` при ошибке второго направления). Линкуется в единую `libpjsua2.so`. |
| GSM-аудио | `app/src/pjsip/.../pjsip/audio/` | `GsmAudioEngine` (`GsmAudioSession`, конечный автомат `NEW/STARTING/RUNNING/STOPPING/STOPPED`, быстрая in-process проверка `RECORD_AUDIO` AppOps, ранний `GSM-Capt` на SM6150, `notifyFatalWorkerError` на терминальных отказах `GSM-Play`/`GSM-Capt`, live-флаг `audioDiagEnabled` для дополнительной телеметрии `AUDIO-DIAG:` поверх обязательной `AUDIO:`, opt-in `dumpAudio`), `PlaybackPacer` (unsigned 32-bit `playbackHeadPosition` + deep-buffer target + wall-clock fallback), `GsmAudioDsp`, `AudioFramePipe`, `AudioHalDrainParser`. |

---

## 3. Потоки данных и точки интеграции

- **Управление SIP:** один выделенный поток `sip-control`, зарегистрированный через `Endpoint.libRegisterThread`. PJSIP callbacks не блокируются и не выполняют root-команды; синхронно выполняются только требуемые библиотекой решения (создание `Call`, `603` на `REFER`, отклонение `Replaces`, принудительно audio-only `CallSetting` в `onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer`). Удаление `Call` (`delete()`) всегда переносится на `sip-control`.
- **Аудиопоток (`GSM_BRIDGE` по умолчанию):** PJMEDIA conference bridge (16 кГц, тактирование null-устройством, `sndAutoCloseTime=-1`) ↔ C++ `GsmAudioPort` (8 или 16 кГц, фиксируется на первом активном медиа вызова и не меняется при hold/re-INVITE; при `PJSUA_CALL_MEDIA_REMOTE_HOLD` порт остаётся подключённым для передачи MOH, а `onHold=true` ставит на паузу RTP-таймаут; окончательный отказ подключения направлений конференции сообщает `onCallMediaConnectFailed`, а не `onCallMediaInactive`, и немедленно завершает оба плеча) ↔ две lock-free SPSC `FrameQueue` (uplink/downlink) ↔ `DirectByteBuffer` JNI (`PjSipAudioFramePipe`) ↔ `GsmAudioEngine` (`GSM-Play` с `PlaybackPacer` и `GSM-Capt` на `THREAD_PRIORITY_URGENT_AUDIO`, `GSM-Diag` на `t = 5 s` и далее раз в 10 с, с дополнительной строкой `AUDIO-DIAG:` при live `audio.audio_diag = true`). При терминальной ошибке рабочего потока `GSM-Play`/`GSM-Capt` во время работы `GsmAudioEngine` однократно вызывает `listener.onAudioError(...)`, по которому `PjCallOrchestrator` разрывает оба плеча и освобождает вызов (поздние callback от прежней сессии игнорируются по `callGeneration` и ссылке `activeAudioSession`). Медиапоток PJSIP **никогда** не вызывает Java/JNI, а аудиопотоки Kotlin **никогда** не вызывают `pjlib`/PJSUA2.
- **Конфигурация и безопасное перечитывание:**
  - Единый файл `/data/user/0/com.callagent.gateway/files/config/gateway.ini` (права `0600`), доставляется через `tools/push-config.sh` (передаёт весь сценарий установки и reload через stdin в единый root-shell `adb shell "su -c sh"`, сохраняет UID:GID приложения, права `0600`, SELinux-контекст `restorecon`, атомарный `mv` в каталог `files/config/`). Для оффлайн-конвертации ранее снятого `shared_prefs/gateway.xml` доступна утилита `tools/ini-from-android-xml.py` (генерирует строго канонический набор ключей `GatewayIniValidator.ALLOWED_KEYS`, ограничивает `agent_vol_step` в `[-3, 3]`, отфильтровывает MMI и заглушки). Шаблон: `docs/gateway.ini.example`.
  - При первом запуске без `gateway.ini` выполняется однократная миграция из `SharedPreferences("gateway")` (`SharedPrefsMigrator` + маркер `.migrated_from_prefs`), без переноса `codec`, `call_monitor` и заглушек `callagent.pro`/`+49123123123123`, и без изменения `SmsStore`/`SmsOutbox`/`CallLogStore`.
  - `GatewayConfigManager` отслеживает каталог `files/config/` через `FileObserver` (`CLOSE_WRITE`, `MOVED_TO`, `MOVED_FROM`, `CREATE`, `DELETE`, `ATTRIB`, `DELETE_SELF`, `MOVE_SELF`, с фильтрацией директории `ATTRIB` с `path == null` и `.tmp`-файлов) с debounce `300 ms` и дедупликацией по SHA-256; `evaluateDiskConfig()` строго read-only (не меняет права каталога при чтении); также поддерживается явный триггер `GatewayService.ACTION_RELOAD_CONFIG`.
  - `ConfigReloadController` реализует все 5 правил ТЗ §4.2:
    1. Ошибка при старте → режим `WAITING_FOR_VALID_CONFIG` (уведомление + `FileObserver` активен; при появлении валидного INI автоматический старт).
    2. Ошибка при обновлении в работе → отклонение с логом причины, активная конфигурация и звонки не прерываются; восстановление прежнего рабочего INI (даже побайтно идентичного) по ветке `NoChange` сбрасывает `lastError` и восстанавливает фактический статус сервиса (`OK` / `PENDING_RELOAD` / `AUTOCONNECT_OFF`) через `deriveStatusLabel` без лишнего перезапуска SIP.
    3. Изменение во время активного или ожидающего звонка (`PjCallOrchestrator.hasActiveOrPendingCall`, включая `pendingIncomingGsm` во время HAL drain) → неразрушающие параметры (`[logging]`, `audio.agent_vol_step`, `audio.audio_diag`, `sms.translit_ascii`, `recovery.screen_off_wifi_rescue`) применяются сразу (в том числе в составе смешанной правки через `DeferUntilIdle.liveApplied`); параметры, требующие рестарта SIP-runtime (`[sip]`, `[security]`, `[media]`, `[gsm]`, `[audio].profile`/`dump_audio`, `[sms].sms_forward_sip`), откладываются (коалесцируется последняя валидная версия) и применяются последовательно через однопоточный `iniApplyExecutor` (с учётом `inFlightConfig`) сразу после возврата моста в `IDLE`.
    4. Локальный сбой применения новой конфигурации → автоматический откат на предыдущую рабочую конфигурацию.
    5. Недоступность SIP-сервера / ошибка регистрации → конфигурация **не** откатывается; действует штатный backoff перерегистрации.
- **Файловые логи и маскирование секретов:**
  - `GatewayLog` пишет одновременно в Android `logcat` и `RotatingFileLogWriter` (`/data/user/0/com.callagent.gateway/files/logs/gateway.log`, `.1..N`, права `0600`, лимит `max_file_size_kb * max_files`, live-обновление политики без перезапуска с немедленным удалением лишних архивов и обрезкой активного файла и оставшихся архивов по границам строк UTF-8).
  - Каждая запись проходит через `LogRedactor`: маскируются пароли (`password=...`), заголовки `Authorization`/`Proxy-Authorization`, ключи SRTP `a=crypto inline:...`, поля текста SMS и тело SIP `MESSAGE`. В `PjSipEngine` установлены `level = 4` и `consoleLevel = 4`, чтобы `pjsua_core.c::log_writer` доставлял дампы SIP RX/TX (`PJ_LOG(4,...)`) в `GatewayLogWriter`, который записывает трассу только при `logging.sip_trace = true` и всегда через `LogRedactor.redactSipTrace(...)`.
- **Контроль живости вызова и таймеры:**
  - GSM → SIP: 30 с таймаут ожидания `180`/`183` (с до 2 повторами при отсутствии предварительного ответа), затем 70 с таймаут ожидания `200 OK`; `183 Session Progress` с early media сохраняет готовность медиа для немедленного `BRIDGED` после `200 OK`.
  - SIP → GSM: 45 с таймаут набора GSM, немедленный разрыв по `STATE_DISCONNECTING` / `STATE_DISCONNECTED` с маппингом причины в SIP-код (`GsmDisconnectSipMapper`) + 250 мс GSM state watchdog.
  - Активный `BRIDGED`: hold-aware 30 с watchdog по `stat.rtcp.rxStat.pkt` (`RtpInactivityMonitor`, опрос раз в 2 с); на hold / `mediaInactive` таймаут приостановлен, при возобновлении выдаётся новое 30 с окно, а счётчик `lastRxPackets` отслеживает MOH-пакеты, чтобы устаревший счётчик не маскировал обрыв после resume.
- **Фильтрация входящего SIP:** `pjsip_module` (`native/src/sip_filter.cpp`) с приоритетом `PJSIP_MOD_PRIORITY_TSX_LAYER - 1`, регистрируемый до создания транспортов (и явный `use_compact_form = PJ_FALSE` — полные имена SIP-заголовков `Via`, `From`, `To`, `Call-ID`, `Contact`, `Content-Type`, `Content-Length`; запросы > 1300 байт автоматически уходят по TCP):
  - чужой IP + не `ACK` → stateless `403 Forbidden`;
  - чужой IP + `ACK` → молчаливое поглощение;
  - разрешённый IP + `MESSAGE` → `405 Method Not Allowed` + `Allow` без `MESSAGE`;
  - исходящие сообщения → удаление `MESSAGE` из `Allow`.

---

## 4. Жёсткие инварианты и границы (что нельзя нарушать)

| Инвариант | Правило | Как проверяется |
|---|---|---|
| Изоляция домена от PJSUA2 и Android | Код вне `app/src/pjsip/` не импортирует `org.pjsip.*`; пакеты `sip/engine/`, `config/`, `logging/` не импортируют `android.*` и `org.pjsip.*` | `tools/check_invariants.py` |
| Единственный SIP-стек (PJSIP 2.18) | В репозитории и APK отсутствует legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI стек и каталог `linux/`; Gradle собирает единственный flavor `pjsip` | `tools/check_invariants.py` (`check_stage5_cleanup`) + `dexdump` |
| Запрет TLS/SRTP в MVP | Включённые `sip_tls` или `srtp_enabled` блокируют запуск шлюза с явной ошибкой, без отката в открытый режим | `SipConfigValidatorTest` + `GatewayIniParserAndValidatorTest` + `PjSipEngine.start` |
| Маскирование секретов в логах | Пароли, Digest `Authorization`/`Proxy-Authorization`, `a=crypto inline:...` и текст SMS/SIP `MESSAGE` никогда не попадают в `logcat` и `files/logs/gateway.log*` | `LogRedactorAndFileWriterTest` + `GatewayLogSipTraceTest` + `GatewayLog` + `GatewayIniConfig.toRedactedSummary` |
| Фиксированная версия PJSIP | PJPROJECT строго тег `2.18`, коммит `bd4a7189d83d94237b6f42f3b8274664dbe6ff94`; никаких ручных правок в дереве | `native/build-pjsip.sh` + `tools/check_invariants.py` |
| Единая `libpjsua2.so` | Весь собственный C++ линкуется в `libpjsua2.so`; JNI-класс `org.pjsip.gsm2sip.Gsm2SipJni` экспортируется через штатный `pjsua2jni.map` без дублирования `JNI_OnLoad` | `native/build-pjsip.sh` (`nm -D` проверка) |
| Потоки без `pjlib` | `FrameQueue` не вызывает `pjlib` и не блокируется, пустая очередь отдаёт нули | `test_frame_queue` + `tools/check_invariants.py` |
| Строго аудио-SDP | Входящие и исходящие `INVITE` / `re-INVITE` / `UPDATE` всегда с `audioCount=1, videoCount=0, textCount=0` (без `m=text`) | `PjSipEngine` (`onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer`) |
| Исполняемые скрипты и `push-config.sh` | Все 7 CLI-скриптов имеют Git-режим `100755`; `tools/push-config.sh` передаёт root-блок через stdin `shell "su -c sh" <<` без многострочного `su -c "..."` | `tools/check_invariants.py` (`check_scripts_and_git_modes`) |
| Гигиена файлов и PowerShell 5.1 | UTF-8 без BOM, нет смешанных CRLF/LF, `.ps1` строго чистый ASCII | `tools/check_invariants.py` |

---

## 5. Источники истины (SSOT) и сгенерированные артефакты

| Артефакт | Источник истины | Команда синхронизации / проверки |
|---|---|---|
| `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` и `libc++_shared.so` | `native/build-pjsip.sh` + `native/config_site.h` + `native/src/` + PJPROJECT `2.18` (`bd4a7189`) | `./native/build-pjsip.sh --target=android` |
| `app/src/pjsip/java/org/pjsip/pjsua2/*` | SWIG-генерация внутри `native/build-pjsip.sh` | `./native/build-pjsip.sh --target=android` |
| `docs/gateway.ini.example` и `tools/ini-from-android-xml.py` | Схема 8 секций в `GatewayIniConfig` / `GatewayIniValidator` | `python tools/check_invariants.py` + `tools/test_ini_from_android_xml.py` + `GatewayIniParserAndValidatorTest` |
| `compile_commands.json` (native) | `native/CMakeLists.txt` | `.\tools\Dev.ps1 test-native` (`-DCMAKE_EXPORT_COMPILE_COMMANDS=ON`) |
| `docs/PLAN.md`, `docs/STATUS.md`, `docs/RFC_MATRIX.md` | Ручное обновление в каждом коммите этапа | `python tools/check_invariants.py` |

---

## 6. Жизненный цикл, потокобезопасность и ограничения

- `targetSdk = 34` (не поднимать до 35 без отдельной проверки запрета запуска foreground service `phoneCall` из `BOOT_COMPLETED`).
- `minSdk = 26`, `ABI = arm64-v8a`, `extractNativeLibs = false` (`packaging.jniLibs.useLegacyPackaging = false`, несжатые `.so` в APK + `zipalign`) для загрузки из `priv-app` без изменения структуры Magisk-модуля.
- `MainActivity` намеренно является минимальной `android.app.Activity` без AppCompat и без интерактивного GUI: при `BOOT_COMPLETED` `BootReceiver` запускает её через root `am start -n com.callagent.gateway/.MainActivity --ez boot_launch true`, что гарантирует `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` для `GatewayService` на Android 12+/15, после чего Activity уходит в фон (`moveTaskToBack(true)`).
- Объекты PJSUA2 `Endpoint`, `LogWriter`, `Account`, `ToneGenerator`, `StreamStat` и `Call` удерживаются по сильной ссылке и освобождаются явным `delete()` в потоке `sip-control`.
- `GsmAudioPort` освобождает ресурсы только в `on_destroy` по `pj_grp_lock_t`, так как удаление порта из PJMEDIA conference bridge асинхронно.
- `RootShell` при таймауте/сбросе (`teardownShellLocked`) сначала отцепляет ссылки, повышает `generation`, дренирует очередь и принудительно завершает процесс (`destroy()`/`destroyForcibly()` + закрытие raw streams), и только затем закрывает обёртки `BufferedReader`/`OutputStreamWriter` (на daemon-потоке `RootShell-Close`, если старый worker ещё жив), исключая взаимную блокировку по монитору `BufferedReader`.
- Все изменения остаются локальными (передаются патчами); лицензия PJSIP (GPL v2+ / commercial) ограничивает использование внутренним контуром компании.

---

## 7. Архитектурные решения (ADR)

Ключевые решения зафиксированы в проектных документах:
1. **PJSIP 2.18 (`bd4a7189`) + PJSUA2 + тонкий C++-слой** (вместо латания legacy SIP-стека или полного JNI с нуля).
2. **Свои lock-free SPSC-очереди кадров вместо `pjmedia_delay_buf`** (`delaybuf` не отдаёт тишину при опустошении, падает по assert из незарегистрированных потоков, скрывает заполнение).
3. **SIP-фильтр на приоритете `PJSIP_MOD_PRIORITY_TSX_LAYER - 1`** (приоритет перед PJSUA обходился внутридиалоговыми `BYE`/`MESSAGE`).
4. **Единственный стек PJSIP 2.18 в Gradle flavor `pjsip` (после Этапа `5.1`):** legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI и `linux/` удалены после переноса полезных утилит и тестов (`tools/ini-from-android-xml.py`, `TransliterateTest`, `DtmfTest`); сохранение имени flavor `pjsip` поддерживает изоляцию `app/src/pjsip/` (`org.pjsip.*`) и стабильность сборочных команд.
5. **Набор кодеков MVP:** PCMA, PCMU, G.722, `telephone-event` (RFC 4733); порядок собственного предложения `PCMA, PCMU, G722`; TLS/SRTP/STUN/видео отключены.
6. **JNI-пакет `org.pjsip.gsm2sip.Gsm2SipJni`:** позволяет линковать наш C++ в единую `libpjsua2.so` и экспортировать символы через штатный `pjsua2jni.map` (`Java_org_pjsip_*;`) без модификации upstream PJPROJECT.
7. **Явный audio-only `CallSetting` в `onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer`:** нейтрализует дефолт `pjsua_call_setting_default()` (`txt_cnt = 1`) в PJSIP 2.18, чтобы `re-INVITE`/`UPDATE` никогда не добавляли `m=text`.
8. **Hold-aware контроль RTP-активности по `stat.rtcp.rxStat.pkt` (`RtpInactivityMonitor`):** приостанавливает 30 с таймаут на hold/re-INVITE, отслеживает MOH-пакеты в удержании и корректно обрабатывает сброс счётчика при пересоздании PJMEDIA stream.
9. **Чистый домен конфигурации и логирования (`config/`, `logging/`) + служебная `android.app.Activity`:** INI-парсер, валидатор, мигратор, 5-режимный `ConfigReloadController`, `LogRedactor` и `RotatingFileLogWriter` не зависят от Android SDK (тестируются на чистой JVM), а `pjsip/MainActivity` наследует `android.app.Activity` напрямую без AppCompat/GUI-оверхеда.
