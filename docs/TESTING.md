# Тестирование — gsm2sip

Постоянная стратегия тестирования, команды сборки/проверок, окружение и воспроизводимые ручные/полевые тест-кейсы.

---

## 1. Стратегия тестирования

1. **Автоматические инварианты (< 1 с):** `python tools/check_invariants.py` — кодировки (UTF-8 без BOM), чистота ASCII в `.ps1`, отсутствие смешанных CRLF/LF (`107` управляемых файлов, включая корневые скрипты, `tools/push-config.sh`, `tools/ini-from-android-xml.py`, `tools/test_ini_from_android_xml.py`, `docs/gateway.ini.example`, Gradle/Kotlin-модули Этапов 1–5, `R4.1`, `F1`–`F5`, `R5` и `docs/RFC_MATRIX.md`), архитектурные границы (нет импортов `org.pjsip.*` вне `app/src/pjsip/` и `app/src/testPjsip/`, нет legacy-импортов в `app/src/pjsip/`, нет `android.*` и `org.pjsip.*` в чистых доменных пакетах `sip/engine/`, `config/`, `logging/`), инвариант Этапа 5 (отсутствие `linux/`, `app/src/legacy/`, `app/src/testLegacy/`, всех удалённых legacy SIP/RTP/STUN/codec файлов, flavor `legacy` и заглушки `callagent.pro` в `GatewayService.kt`), инвариант скриптов (`check_scripts_and_git_modes`: Git-режим `100755` у всех 7 исполняемых скриптов и передача root-команд в `tools/push-config.sh` через stdin `shell -T su <<`), фиксация версии PJSIP `2.18` / `bd4a7189`, отсутствие незаполненных шаблонов в `docs/` и проверка структуры `docs/gateway.ini.example`. Запускается в `.\tools\Dev.ps1 check` и `.githooks/pre-commit`.
2. **Python unit-тесты операторских утилит (`python -m unittest discover -s tools -p "test_*.py"`):** `tools/test_ini_from_android_xml.py` (**5 тестов**) — оффлайн-конвертация `shared_prefs/gateway.xml` → канонический 8-секционный `gateway.ini` с прямой сверкой всех `[section].key` по `GatewayIniValidator.kt` (`ALLOWED_KEYS`), ограничение `agent_vol_step` в `[-3, 3]` с предупреждением, отбрасывание `codec`/`call_monitor`/заглушек (`+49123123123123`, `49123123123123`)/MMI-номеров, экранирование спецсимволов пароля, отсутствие секретов в stdout и защита `--force`. Включены в `.\tools\Dev.ps1 check`.
3. **Native C++ host unit-тесты (Windows MinGW g++ / Linux g++):** детерминированные тесты с `-Wall -Wextra -Werror -Wpedantic` для SPSC `FrameQueue` (тишина на пустой очереди, поколения, clock drift drop, многопоточный стресс) и `SipFilterPolicy` (403, тихий drop ACK, 405 на MESSAGE, очистка `Allow`, нормализация IPv6 `%scope` — `BUG-05`).
4. **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Linux / Docker):** `native/build-pjsip.sh --target=linux-test` — сборка PJPROJECT 2.18 и проверка `GsmAudioPort` в PJMEDIA conference bridge, lock-free публикации указателей очередей под конкурентным push/pop + `resetSession` (`BUG-08`), `TestEndpoint::onAudioMediaOpCompleted` + отказ `pjsua_conf_connect` на невалидном слоте, компиляционного набора кодеков, живых UDP-пакетов через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow` без `MESSAGE`, полные имена заголовков `Via`/`From`/`To`/`Call-ID`/`Content-Length` без 1-буквенных сокращений) и выгрузки модуля (`onUnload`), а также синтаксическая и функциональная проверка shell-скриптов (`sh -n magisk/service.sh`, порядок секций `wait_for_pm < set_default_dialer < pc_block < autostart_gateway` и inline `#`/`;` комментарии INI — `BUG-06`, `bash -n build.sh tools/push-config.sh`).
5. **Kotlin JVM & Robolectric unit-тесты (Linux / Docker / сборочный сервер):**
   - `./gradlew testPjsipDebugUnitTest` — **206 тестов** (29 тест-классов):
     - чистый домен `sip.engine`: `SipConfigValidatorTest`=6, `SipHeaderParserTest`=7 (вкл. `isMmiCode`), `RegistrationBackoffPolicyTest`=2, `DtmfTimestampTrackerTest`=6 (вкл. повторы с `IS_UPDATE`, перестановки и поздние дубли), `CallMediaReadinessTrackerTest`=4 (вкл. `onHold` и `resetSipLeg`), `GsmDisconnectSipMapperTest`=6, `RtpInactivityMonitorTest`=8 (вкл. hold/MOH/resume/re-INVITE reset), `NetworkRecoveryTrackerTest`=5;
     - чистый домен `config` и `logging`: `GatewayIniParserAndValidatorTest`=7 (синтаксис, дубликаты, типы, диапазоны, запрет `codec`/`call_monitor`/заглушек/MMI/TLS/SRTP, `toIniString` round-trip, `toRedactedSummary` + сквозная валидация реального вывода `tools/ini-from-android-xml.py` — `R4-01`), `SharedPrefsMigratorTest`=2, `ConfigReloadControllerTest`=10 (все 5 режимов ТЗ §4.2 + регрессии `R3-04`/`R3-07` + очистка `lastError` и `deriveStatusLabel` на `NoChange` — `R4-06`), `LogRedactorAndFileWriterTest`=4 (маскирование секретов, формат строки, ротация и обрезка при уменьшении лимита `updatePolicy` — `R3-08`);
     - сервис, загрузка, роль Default Dialer, тишина шлюза, микшер, SMS-транслитерация и DTMF-релей: `DefaultDialerHelperTest`=8 (`F3`: шаг 4 с `set-bypassing-role-qualification` и динамическим поиском отключённых `*permissioncontroller*`, сериализация параллельных вызовов `ensureLock`), `DeviceSilenceHelperTest`=7 (Robolectric, `F2`: потоки тишины без `STREAM_MUSIC`, root-команда, `sm6150` `Voice Rx Device Mute 1`, `enforceVolumes` и `restoreStreamsAfterCall`), `MixerCommandSerializerTest`=6, `DtmfTest`=6 (`DtmfRelay`, вкл. перенесённый из `linux/` кейс `endWithoutBeginPlaysAsPulse`), `TransliterateTest`=3 (перенесённые из `linux/` тесты ASCII-транслитерации), `RootShellTest`=6 (Robolectric, `R3-01` + `BUG-01`/`BUG-11`: раздельный таймаут очереди и выполнения, отказ команды на живом `su` vs выход `su` с отказом root), `GsmSimSelectionTest`=7 (Robolectric, `R3-02` + `BUG-03`: RU/US национальный формат CID, короткие номера, защита от межстрановой коллизии), `GatewayConfigManagerTest`=3 (Robolectric, вкл. `R3-06`), `BootReceiverTest`=4 (Robolectric, `BUG-07`: `goAsync()` + `finish()`, фоновый поток `boot-receiver`, `autoconnect=false`, невалидный INI), `ServiceMainActivityTest`=9 (Robolectric, вкл. `F3`/`F4`: интерактивный `onResume` после `boot_launch`, видимый fallback `AlertDialog` при `RESULT_CANCELED`, повторный запрос после `onStop` → `onResume`, повторный `onNewIntent(boot_launch=true)`), `GatewayLogSipTraceTest`=1 (Robolectric, `R4-05`: маскированная запись `sip_trace` в `logcat` и `files/logs/gateway.log` при `true` и подавление в обоих при `false`);
     - чистый GSM DSP / `PlaybackPacer` / `AudioHalDrainParser` / `GsmAudioEngine`: `GsmAudioDspTest`=10, `PlaybackPacerTest`=8 (вкл. deep-buffer SM6150), `AudioHalDrainParserTest`=11 (вкл. многострочный `Hal stream dump:` Android 15, обрезку границ потоков, фильтрацию `CFG_EVENT_CREATE_AUDIO_PATCH` — `F1`, и защиту от ошибок/таймаута до `TELEPHONY_TX` — `F5`), `GsmAudioEngineLifecycleTest`=8 (конечный автомат остановки, неблокирующий `stop()` при блокирующем `capture.close()` — `F1`, in-process AppOps, ранний `GSM-Capt`, терминальный отказ `GSM-Play` — `R4-03`, live-переключение `audioDiagEnabled` — `R4-08`);
     - PJSIP-адаптер и оркестратор: `PjSipEngineSupportTest`=9 (Robolectric: `BidirectionalConfConnectTracker`, `CancelableCallAttempt`, `PJSIP_CONSOLE_LEVEL == 4` + классификатор SIP RX/TX — `R4-05`, асинхронный DNS вне `sip-control` — `BUG-02`, запрет вставки raw hostname и обновление IP при failover — `BUG-05`), `PjCallOrchestratorTest`=33 (Robolectric: Stage 1–3 + регрессии `R2` + прогрев `3.3` + регрессии `R3-03`/`R3-05` + регрессии `R4-03`/`R4-04`/`R4-08` + `F1`: `SIP_HANGUP` до `AUDIO_STOP` + `F5`: контракт `AUDIO_FLINGER_DUMP_CMD`/`AUDIO_FLINGER_DUMP_TIMEOUT_MS` и диагностика пустых/ошибочных дампов + `BUG-04`: отмена `pendingDialNumber` при входящем SIP/GSM-вызове).
6. **Верификация артефактов APK (debug и release):** проверка `android:extractNativeLibs=false` (`aapt2`), 4 KB выравнивания (`zipalign -c 4`), наличия `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}`, `lintVitalPjsipRelease` и отсутствия legacy SIP/RTP/STUN/codec классов в DEX (`dexdump`).
7. **Ручные / полевые проверки на Xiaomi Poco X3 NFC + FreeSWITCH 1.10.12:** фиксируются в `docs/STATUS.md` только после фактического прогона на устройстве.

---

## 2. Команды сборки, проверок и диагностики

### Windows (локальная разработка)
```powershell
# Полный pre-commit gate (инварианты + Python-тесты утилит + сборка и прогон C++ host unit-тестов)
.\tools\Dev.ps1 check

# Только быстрые авто-инварианты (< 1 с)
.\tools\Dev.ps1 invariants

# Только Python unit-тесты операторских утилит
.\tools\Dev.ps1 test-tools

# Только сборка и прогон C++ host unit-тестов (CMake + Ninja + MinGW g++)
.\tools\Dev.ps1 test-native

# Сборка Docker-образа для Linux/Android сборки PJSIP 2.18
.\tools\Dev.ps1 docker-image

# Запуск Linux-тестов PJSIP 2.18 в Docker
.\tools\Dev.ps1 docker-pjsip-test

# Сборка PJSIP 2.18 (arm64-v8a) + Android APK (pjsip flavor) в Docker
.\tools\Dev.ps1 docker-android-build
```

### Linux / Docker / сборочный сервер заказчика
```bash
# 1. Сборка PJSIP 2.18 для host Linux и прогон C++ интеграционных тестов
./native/build-pjsip.sh --target=linux-test

# 2. Сборка PJSIP 2.18 + SWIG + C++-слоя под Android arm64-v8a
./native/build-pjsip.sh --target=android

# 3. Kotlin unit-тесты и сборка debug + release APK (PJSIP 2.18)
./gradlew testPjsipDebugUnitTest --rerun assemblePjsipDebug assemblePjsipRelease --no-daemon --warning-mode=summary

# 4. Оффлайн-конвертация старого SharedPreferences XML в gateway.ini (опционально)
python3 ./tools/ini-from-android-xml.py ./gateway.xml ./my-gateway.ini

# 5. Атомарная доставка INI-конфига на телефон через adb + root
./tools/push-config.sh ./my-gateway.ini            # или --serial <adb-serial>
```

> **Совет для Docker-прогонов с Robolectric:** монтируйте постоянные тома `-v gsm2sip-gradle-cache:/root/.gradle -v gsm2sip-m2-cache:/root/.m2`, чтобы Robolectric не скачивал `android-all-instrumented` с Maven Central при каждом запуске (и не упирался в `HTTP 429`).

---

## 3. Окружение, переменные и фикстуры

- **Локальная Windows-среда:** `git`, `python` (3.x), `g++` (MinGW-W64), `cmake`, `ninja`, `docker` (Docker Desktop для контейнерных целей `gsm2sip-pjsip-builder:latest`).
- **Linux / Docker (`native/Dockerfile`):** Ubuntu 22.04, OpenJDK 17, Android SDK (platform 34, build-tools 34.0.0), Android NDK (`26.3.11579264`), SWIG (`4.1.x` / системный пакет с проверкой версии), `build-essential`, `cmake`, `ninja-build`, `git`, `curl`, `zip`, `unzip`.
- **Переменные окружения для `native/build-pjsip.sh`:**
  - `ANDROID_NDK_ROOT` или `ANDROID_NDK_HOME` — путь к NDK (по умолчанию `/opt/android-sdk/ndk/26.3.11579264`, fallback также ищет под `ANDROID_SDK_ROOT`/`ANDROID_HOME`);
  - `PJPROJECT_DIR` — опциональный путь к уже скачанному кэшу PJPROJECT 2.18 (для оффлайн-сборки);
  - `PJSIP_JOBS` — число параллельных потоков `make -j` (по умолчанию `nproc`).

---

## 4. Ручные / полевые тест-кейсы (Poco X3 NFC + FreeSWITCH 1.10.12)

### Дополнения по ревью R3 / R3.1, Этапу 5 (`5.1`), ревью R4 / R4.1, полевым хотфиксам `F1`–`F5` и ревью `R5`

- Все 8 дефектов из [отчёта R3](CODE_REVIEW_2026-12-01.md) (`R3-01`..`R3-08`) исправлены в `R3.1` и закреплены 14 постоянными регрессионными тестами.
- На Этапе `5.1` удалены `linux/`, flavor `legacy` и заменённый legacy SIP/SDP/RTP/SRTP/STUN/G.722/GUI код; полезные утилиты и тесты перенесены (`tools/ini-from-android-xml.py`, `tools/test_ini_from_android_xml.py`, `TransliterateTest`, `DtmfTest.endWithoutBeginPlaysAsPulse`).
- Все 8 дефектов из [отчёта R4](CODE_REVIEW_R4.md) (`R4-01`..`R4-08`) исправлены в `R4.1` и закреплены постоянными регрессионными тестами (+2 Python, +10 Kotlin/Robolectric, инвариант `check_scripts_and_git_modes`, функциональная проверка `tools/push-config.sh` со stub-`adb`). Полевые хотфиксы `F1` (+6 тестов), `F2` (+7 тестов), `F3` (+5 тестов), `F4` (+1 тест + функциональные shell-проверки `magisk/service.sh` и `tools/push-config.sh`) и `F5` (+3 теста + Docker `/bin/sh` проверка `timeout -s KILL 2` и fallback `kill -9` для `AUDIO_FLINGER_DUMP_CMD`), а также ревью-цикл `R5` (10 из 11 замечаний: `BUG-01`..`BUG-08`, `BUG-10`, `BUG-11`, +15 Kotlin/Robolectric-тестов, расширенные C++ host и PJSIP integration тесты, пересборка `libpjsua2.so`, проверки `magisk/service.sh`) довели автопрогон до: `107` управляемых файлов в `check_invariants.py`, `5/5` Python-тестов, `2/2` Windows CTest, `3/3` Linux CTest (`1.76 s`), `sh -n magisk/service.sh`, `bash -n tools/push-config.sh`, **206/206** в 29 классах `testPjsipDebugUnitTest` (0 новых предупреждений), верификация `app-pjsip-debug.apk`, `gateway.apk` (`12 085 586` байт) и `gateway-magisk.zip` (`9 265 873` байт).
- Полевые проверки на физическом Poco X3 NFC (включая итоговую приёмку `5.2`, реальный нерутованный `adbd` + Magisk для `./tools/push-config.sh`, автоназначение Default Dialer при установке Magisk и проверку `F1`–`F5`/`R5`, живой `sip_trace=true` и live `audio_diag=true`) остаются открытыми и помечены `TODO` до фактического прогона на устройстве.

### Основная полевая матрица

| ID | Этап | Сценарий | Ожидаемый результат | Связь с требованиями |
|---|---|---|---|---|
| `FIELD-0.3` | 0 | Эталон SIP → GSM по Wi-Fi (экран вкл / выкл / `force-low-latency`) | Сохранены `Capture: source=...`, лог звуковых команд, захваты wlan0 + FreeSWITCH, медиана задержки (10 замеров в каждую сторону), причина пачек RTP установлена | ТЗ §1, План §0.3 |
| `FIELD-0.4` | 0 | Откат прежним Magisk ZIP поверх тестового + 3 перезагрузки без касания | `pm path` и версия совпадают с эталоном; после каждой из 3 перезагрузок регистрация и звук SIP → GSM восстанавливаются без касания | ТЗ §1, §4.4, План §0.4 |
| `FIELD-1.1` | 1 | Установка APK в `priv-app` через Magisk + перезагрузка | `extractNativeLibs=false`, `zipalign` OK; `libpjsua2.so` загружается, проходят вызовы и в PJSUA2, и в `nativeSelfTest()` | ТЗ §2, План §Этап 1 |
| `FIELD-1.2` | 1 | Запуск с настройками `sip_tls=true` или `srtp_enabled=true` | Шлюз отказывается запускаться и логирует понятную причину (без отката на открытый SIP/RTP и без цикла перезапусков) | ТЗ §3.4, План §Этап 1 |
| `FIELD-1.3` | 1 | Регистрация UDP 5062, обновление, перезапуск FreeSWITCH | Регистрация с `Expires: 1800`, без периодических OPTIONS, восстановление с backoff 15 с..5 мин после рестарта сервера | ТЗ §3.4, План §Этап 1 |
| `FIELD-1.4` | 1 | Вызовы в обе стороны, GSM → SIP с PAI | Один `m=audio` (без `m=text`), PAI содержит номер звонящего (и в 1-м, и в повторном INVITE после 407), From = аккаунт шлюза, INVITE > 1300 байт идёт по TCP | ТЗ §3.3–3.4, План §Этап 1 |
| `FIELD-1.5` | 1 | Безопасность и фильтр: MESSAGE, REFER, запросы с чужого IP (UDP/TCP, включая CANCEL/BYE/ACK) | `405` с `Allow` без `MESSAGE` на MESSAGE; `603` на REFER; `403` stateless с чужого IP; чужой ACK молча поглощён; `484` при INVITE без номера | ТЗ §3.2–3.3, План §Этап 1 |
| `FIELD-2.1` | 2 | Двусторонний голос GSM → SIP и SIP → GSM (PCMA/8 кГц и G.722/16 кГц) | Чистая разборчивая речь в обе стороны без гудка 440 Гц, без эха и щелчков в начале; `AudioTrack` маршрутизируется в `TYPE_TELEPHONY` (`routedTo=18`), захват через `VOICE_DOWNLINK` | ТЗ §2–3, План §Этап 2 |
| `FIELD-2.2` | 2 | Телеметрия раз в 10 с, контроль темпа `PlaybackPacer` и live `audio.audio_diag` | В `logcat` и файловом логе присутствуют `AUDIO: ... trk(HEAD unp=...f/...ms ... pw=... err=0 to=0) \| ul(...) dl(...) \| rtp(...)`; `unplayedMs` стабильно в целевом окне без роста; при live `audio.audio_diag=true` добавляется строка `AUDIO-DIAG:` | План §2.1–2.2, `R4.1` |
| `FIELD-2.3` | 2 | Два последовательных звонка подряд на Poco X3 NFC (пауза < 2 с) | Второй звонок (как входящий GSM, так и исходящий SIP → GSM с `180 Ringing`) ждёт `Audio HAL TELEPHONY_TX ready` и проходит со звуком без залипания | План §2.2 |
| `FIELD-3.1` | 3 | Отмена/отбой до ответа и причины GSM (занят, отклонён, несуществующий номер, `CANCEL` от FreeSWITCH, второй одновременный вызов `486`) | FreeSWITCH получает точные SIP-коды `486`/`603`/`404`/`480`/`487`, `STATE_DISCONNECTING` рвёт плечо мгновенно, второй вызов получает `486` без помех активному | ТЗ §3.1, `docs/RFC_MATRIX.md` |
| `FIELD-3.2` | 3 | `183 Session Progress` (early media) → `200 OK`, hold/resume с MOH, `re-INVITE`/`UPDATE` смена кодека (PCMA ↔ G.722), Session Timers (`Session-Expires`) | `183` → `200 OK` переходит в `BRIDGED` со звуком; на hold идёт MOH без разрыва; `re-INVITE`/`UPDATE` отвечают `200 OK` с одним `m=audio` (без `m=text`) и без перезапуска `GsmAudioEngine`; таймер сессии продлевается | ТЗ §3.2, `docs/RFC_MATRIX.md` |
| `FIELD-3.3` | 3 | DTMF RFC 4733 в реальный IVR (включая подряд одинаковые цифры `555`) и 30 с RTP-таймаут (активный звонок vs hold) | Все цифры IVR распознаны без дублей и потерь; обрыв RTP на активном звонке разрывает вызов через ~30 с; 2+ мин на hold без RTP **не** разрывают вызов | ТЗ §3.2, §3.4, `docs/RFC_MATRIX.md` |
| `FIELD-3.4` | 3 | Обрыв Wi-Fi на 10–30 с с возвратом того же IP и перезапуск FreeSWITCH | После возврата Wi-Fi с тем же IP транспорты PJSIP пересоздаются и `REGISTER` восстанавливается немедленно; звонки проходят в обе стороны | ТЗ §3.4, §4.4, `docs/RFC_MATRIX.md` |
| `FIELD-4.1` | 4 | Однократная миграция `SharedPreferences` → `files/config/gateway.ini`, оффлайн-конвертер `tools/ini-from-android-xml.py` и доставка INI через `./tools/push-config.sh` (обычный нерутованный `adbd` + Magisk) | Файл `gateway.ini` создан с правами `0600` и владельцем `com.callagent.gateway` (без `codec`/`call_monitor`/заглушек); `SmsStore`/`SmsOutbox`/`CallLogStore` не затронуты; `./tools/push-config.sh` запускается напрямую в свежем checkout и атомарно обновляет конфиг с сохранением UID:GID, `0600` и SELinux-контекста | ТЗ §4.1–4.2, План §4.1, `R4.1` |
| `FIELD-4.2` | 4 | Все 5 сценариев reload: невалидный INI на старте, невалидный INI в работе + возврат прежнего рабочего INI, правка во время активного звонка (вкл. смешанные live/deferred и серию `A -> B -> C`), недоступный SIP-сервер | На старте с битым INI шлюз ждёт исправления и сам стартует после правки; в работе битый INI отклоняется с сохранением регистрации, а возврат прежнего рабочего INI очищает `CONFIG_ERROR` → `OK` без рестарта SIP; правка SIP во время звонка не рвёт разговор и применяется сразу после `IDLE`, live-поля применяются сразу; при недоступном сервере конфиг не откатывается | ТЗ §4.2, План §4.1, `R3.1`, `R4.1` |
| `FIELD-4.3` | 4 | Ротация файловых логов `files/logs/gateway.log[.1..N]` и маскирование секретов (вкл. живой `logging.sip_trace = true` и уменьшение бюджета `updatePolicy`) | Права `0600`, формат `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`, общий объём ограничен `max_file_size_kb * max_files`; при `sip_trace=true` видны REGISTER/INVITE с маскированным `Authorization`, при `false` пакетов нет; в логах нет пароля SIP, Digest `Authorization`, SRTP `inline:` и текста SMS | ТЗ §4.3, План §4.1, `R3.1`, `R4.1` |
| `FIELD-4.4` | 4 | Headless `MainActivity` и автозапуск после `adb reboot` без касания экрана | При открытии приложения нет редактора настроек/номеронабирателя/USSD/Snoop (только статус и пути); после `adb reboot` `magisk/service.sh` и `BootReceiver` → `am start` запускают `GatewayService` с `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE`, Default Dialer назначается/сохраняется автоматически, а при отсутствии роли без root показывается диалог; звонок проходит со звуком | ТЗ §4.4, План §4.1, `F3`, `R5` |
| `FIELD-5.1` | 5 | Итоговая приёмка: 100 последовательных вызовов подряд (GSM → SIP и SIP → GSM, PCMA/PCMU/G.722) | Все 100 вызовов завершаются штатно, без крашей, залипаний `BRIDGED`/HAL и утечек потоков/FD/памяти | ТЗ §5.2, План §5.2 |
| `FIELD-5.2` | 5 | Итоговая приёмка: 30-минутный непрерывный разговор | Чистый двусторонний звук на всей длительности, нет роста задержки, нет срыва темпа `PlaybackPacer` и ложных RTP-таймаутов | ТЗ §5.2, План §5.2 |
| `FIELD-5.3` | 5 | Итоговая приёмка: 72 часа непрерывной работы в фоне с периодическими вызовами | Непрерывная регистрация, стабильный RSS/FD/число потоков, строгий бюджет `files/logs/gateway.log*` | ТЗ §5.2, План §5.2 |
| `FIELD-5.4` | 5 | Итоговая приёмка: 10 перезагрузок подряд (`adb reboot`) без касания экрана | 10/10 автоматических восстановлений регистрации, роли Default Dialer, `RECORD_AUDIO` и прохождения вызова со звуком | ТЗ §5.2, План §5.2 |
| `FIELD-5.5` | 5 | Итоговая приёмка: восстановление после потери Wi-Fi / перезапуска FreeSWITCH и финальный замер задержки | Восстановление регистрации ≤ 6 минут; медианная задержка SIP → GSM не хуже эталона Этапа 0; ранний `GSM-Capt` ~200–270 мс | ТЗ §5.2, План §5.2 |
