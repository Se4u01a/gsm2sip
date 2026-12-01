# Тестирование — gsm2sip

Постоянная стратегия тестирования, команды сборки/проверок, окружение и воспроизводимые ручные/полевые тест-кейсы.

---

## 1. Стратегия тестирования

1. **Автоматические инварианты (< 1 с):** `python tools/check_invariants.py` — кодировки (UTF-8 без BOM), чистота ASCII в `.ps1`, отсутствие смешанных CRLF/LF (`100` управляемых файлов, включая корневые скрипты, `tools/push-config.sh`, `docs/gateway.ini.example`, Gradle/Kotlin-модули Этапов 1–4 и `docs/RFC_MATRIX.md`), архитектурные границы (нет импортов `org.pjsip.*` вне `app/src/pjsip/` и `app/src/testPjsip/`, нет legacy-импортов в `app/src/pjsip/`, нет `android.*` и `org.pjsip.*` в чистых доменных пакетах `sip/engine/`, `config/`, `logging/`), фиксация версии PJSIP `2.18` / `bd4a7189`, отсутствие незаполненных шаблонов в `docs/` и проверка структуры `docs/gateway.ini.example`. Запускается в `.\tools\Dev.ps1 check` и `.githooks/pre-commit`.
2. **Native C++ host unit-тесты (Windows MinGW g++ / Linux g++):** детерминированные тесты с `-Wall -Wextra -Werror -Wpedantic` для SPSC `FrameQueue` (тишина на пустой очереди, поколения, clock drift drop, многопоточный стресс) и `SipFilterPolicy` (403, тихий drop ACK, 405 на MESSAGE, очистка `Allow`).
3. **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Linux / Docker):** `native/build-pjsip.sh --target=linux-test` — сборка PJPROJECT 2.18 и проверка `GsmAudioPort` в PJMEDIA conference bridge, `TestEndpoint::onAudioMediaOpCompleted` + отказ `pjsua_conf_connect` на невалидном слоте, компиляционного набора кодеков, живых UDP-пакетов через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow` без `MESSAGE`, полные имена заголовков `Via`/`From`/`To`/`Call-ID`/`Content-Length` без 1-буквенных сокращений) и выгрузки модуля (`onUnload`).
4. **Kotlin JVM & Robolectric unit-тесты (Linux / Docker / сборочный сервер):**
   - `./gradlew testPjsipDebugUnitTest` — **159 тестов**:
     - чистый домен `sip.engine`: `SipConfigValidatorTest`=6, `SipHeaderParserTest`=7 (вкл. `isMmiCode`), `RegistrationBackoffPolicyTest`=2, `DtmfTimestampTrackerTest`=6 (вкл. повторы с `IS_UPDATE`, перестановки и поздние дубли), `CallMediaReadinessTrackerTest`=4 (вкл. `onHold` и `resetSipLeg`), `GsmDisconnectSipMapperTest`=6, `RtpInactivityMonitorTest`=8 (вкл. hold/MOH/resume/re-INVITE reset), `NetworkRecoveryTrackerTest`=5;
     - чистый домен `config` и `logging` (Этап 4): `GatewayIniParserAndValidatorTest`=6 (синтаксис, дубликаты, типы, диапазоны, запрет `codec`/`call_monitor`/заглушек/MMI/TLS/SRTP, `toIniString` round-trip, `toRedactedSummary`), `SharedPrefsMigratorTest`=2 (миграция без `codec`/`call_monitor`/заглушек и устаревшего `srtp_enabled`), `ConfigReloadControllerTest`=8 (все 5 режимов ТЗ §4.2 + регрессии `R3-04`/`R3-07`: дедупликация во время in-flight apply, сохранность правки `C` при завершении рестарта `B`, немедленное применение live-полей в смешанных правках и коалесцирование), `LogRedactorAndFileWriterTest`=4 (маскирование паролей/Digest/SRTP/SMS/SIP `MESSAGE`, формат строки с `[call=<id|->]`, ротация и немедленная обрезка активного файла и архивов при уменьшении лимита `updatePolicy` — `R3-08`);
     - сервис, микшер и DTMF: `DefaultDialerHelperTest`=5, `MixerCommandSerializerTest`=6, `DtmfTest`=13, `RootShellTest`=2 (Robolectric, `R3-01`: таймаут при блокирующем `readLine()` без взаимной блокировки `BufferedReader.close()` и безопасный `destroy()`), `GsmSimSelectionTest`=3 (Robolectric, `R3-02`: dual-SIM выбор из INI без `SharedPreferences`, приоритет INI + reload, legacy fallback), `GatewayConfigManagerTest`=3 (Robolectric: миграция, дедупликация SHA-256 и регрессия `R3-06` на read-only `evaluateDiskConfig()` и фильтрацию `ATTRIB` каталога), `ServiceMainActivityTest`=2 (Robolectric: отсутствие `EditText`/`Button` legacy GUI, старт `GatewayService` на `onCreate`/`boot_launch`, рендер `STATUS_ACTION`);
     - чистый GSM DSP / `PlaybackPacer` / `AudioHalDrainParser` / `GsmAudioEngine`: `GsmAudioDspTest`=10, `PlaybackPacerTest`=8 (вкл. deep-buffer SM6150), `AudioHalDrainParserTest`=6, `GsmAudioEngineLifecycleTest`=5 (вкл. конечный автомат остановки, in-process AppOps и ранний `GSM-Capt`);
     - PJSIP-адаптер и оркестратор: `PjSipEngineSupportTest`=6 (`BidirectionalConfConnectTracker`, `CancelableCallAttempt`), `PjCallOrchestratorTest`=26 (Robolectric: Stage 1–3 + регрессии `R2` + прогрев `3.3` + регрессии `R3-03`/`R3-05`: teardown при отказе/исключении старта аудио, занятость и очистка `pendingIncomingGsm` во время HAL drain).
   - `./gradlew testLegacyDebugUnitTest` — **91 тест** обратной совместимости legacy flavor (`PcmaCodecTest`=3, `DtmfTest`=13, `DefaultDialerHelperTest`=5, `MixerCommandSerializerTest`=6 и все общие чистые тесты `sip.engine`, `config`, `logging`).
5. **Верификация артефакта APK:** проверка `android:extractNativeLibs=false` (`aapt2`), 4 KB выравнивания (`zipalign -c -v 4`), наличия `lib/arm64-v8a/{libpjsua2.so,libc++_shared.so}` и отсутствия legacy SIP/RTP классов в DEX `pjsip`-сборки (`dexdump`).
6. **Ручные / полевые проверки на Xiaomi Poco X3 NFC + FreeSWITCH 1.10.12:** фиксируются в `docs/STATUS.md` только после фактического прогона на устройстве.

---

## 2. Команды сборки, проверок и диагностики

### Windows (локальная разработка)
```powershell
# Полный pre-commit gate (инварианты + сборка и прогон C++ host unit-тестов)
.\tools\Dev.ps1 check

# Только быстрые авто-инварианты (< 1 с)
.\tools\Dev.ps1 invariants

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

# 3. Kotlin unit-тесты обоих flavors (pjsip + legacy)
./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest --no-daemon

# 4. Сборка APK обоих flavors
./gradlew assemblePjsipDebug assembleLegacyDebug --no-daemon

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

### Дополнения по ревью R3 и исправлениям R3.1 (2026-12-01)

Все 8 дефектов из [отчёта R3](CODE_REVIEW_2026-12-01.md) (`R3-01`..`R3-08`) исправлены в `R3.1` и закреплены 14 постоянными регрессионными тестами в основном наборе (`159/159` pjsip, `91/91` legacy, `2/2` Windows CTest, `3/3` Linux CTest, `100` управляемых файлов в `check_invariants.py`):
- `RootShellTest` (`R3-01`), `GsmSimSelectionTest` (`R3-02`), `PjCallOrchestratorTest` (`R3-03`, `R3-05`), `ConfigReloadControllerTest` (`R3-04`, `R3-07`), `GatewayConfigManagerTest` (`R3-06`), `LogRedactorAndFileWriterTest` (`R3-08`).
- Полевые проверки сценариев R3 на физическом Poco X3 NFC (перечисленные в конце [CODE_REVIEW_2026-12-01.md](CODE_REVIEW_2026-12-01.md) и в `docs/STATUS.md`) ещё не выполнялись и остаются открытыми до полевой приёмки.

### Основная полевая матрица

| ID | Этап | Сценарий | Ожидаемый результат | Связь с требованиями |
|---|---|---|---|---|
| `FIELD-0.3` | 0 | Эталон SIP → GSM по Wi-Fi (экран вкл / выкл / `force-low-latency`) | Сохранены `Capture: source=...`, лог звуковых команд, захваты wlan0 + FreeSWITCH, медиана задержки (10 замеров в каждую сторону), причина пачек RTP установлена | ТЗ §1, План §0.3 |
| `FIELD-0.4` | 0 | Откат прежним Magisk ZIP поверх тестового + 3 перезагрузки без касания | `pm path` и версия совпадают с эталоном; после каждой из 3 перезагрузок регистрация и звук SIP → GSM восстанавливаются без касания | ТЗ §1, §4.4, План §0.4 |
| `FIELD-1.1` | 1 | Установка APK (`pjsip` flavor) в `priv-app` через Magisk + перезагрузка | `extractNativeLibs=false`, `zipalign` OK; `libpjsua2.so` загружается, проходят вызовы и в PJSUA2, и в `nativeSelfTest()` | ТЗ §2, План §Этап 1 |
| `FIELD-1.2` | 1 | Запуск со старыми настройками с `sip_tls=true` или `srtp_enabled=true` | Шлюз отказывается запускаться и логирует понятную причину (без отката на открытый SIP/RTP и без цикла перезапусков) | ТЗ §3.4, План §Этап 1 |
| `FIELD-1.3` | 1 | Регистрация UDP 5062, обновление, перезапуск FreeSWITCH | Регистрация с `Expires: 1800`, без периодических OPTIONS, восстановление с backoff 15 с..5 мин после рестарта сервера | ТЗ §3.4, План §Этап 1 |
| `FIELD-1.4` | 1 | Вызовы в обе стороны без GSM-звука (тон/эхо), GSM → SIP с PAI | Один `m=audio` (без `m=text`), PAI содержит номер звонящего (и в 1-м, и в повторном INVITE после 407), From = аккаунт шлюза, INVITE > 1300 байт идёт по TCP | ТЗ §3.3–3.4, План §Этап 1 |
| `FIELD-1.5` | 1 | Безопасность и фильтр: MESSAGE, REFER, запросы с чужого IP (UDP/TCP, включая CANCEL/BYE/ACK) | `405` с `Allow` без `MESSAGE` на MESSAGE; `603` на REFER; `403` stateless с чужого IP; чужой ACK молча поглощён; `484` при INVITE без номера | ТЗ §3.2–3.3, План §Этап 1 |
| `FIELD-1.6` | 1 | 50 циклов вызова подряд без падений | Стабильное создание/освобождение `Call` (`delete()`), нет утечек и крашей | План §Этап 1 |
| `FIELD-2.1` | 2 | Двусторонний голос GSM → SIP и SIP → GSM (PCMA/8 кГц и G.722/16 кГц) | Чистая разборчивая речь в обе стороны без гудка 440 Гц, без эха и щелчков в начале; `AudioTrack` маршрутизируется в `TYPE_TELEPHONY` (`routedTo=18`), захват через `VOICE_DOWNLINK` | ТЗ §2–3, План §Этап 2 |
| `FIELD-2.2` | 2 | Телеметрия раз в 10 с и контроль темпа `PlaybackPacer` | В `logcat` и файловом логе присутствуют `AUDIO: ... trk(HEAD unp=...f/...ms ... pw=... err=0 to=0) \| ul(...) dl(...) \| rtp(...)`; `unplayedMs` стабильно ~20–60 мс без роста | План §2.1–2.2 |
| `FIELD-2.3` | 2 | Два последовательных звонка подряд на Poco X3 NFC (пауза < 2 с) | Второй звонок (как входящий GSM, так и исходящий SIP → GSM с `180 Ringing`) ждёт `Audio HAL TELEPHONY_TX ready` и проходит со звуком без залипания | План §2.2 |
| `FIELD-2.4` | 2 | 30-минутный непрерывный разговор + замер задержки SIP → GSM | Нет нарастания задержки, нет срыва звука и утечек; медианная задержка SIP → GSM сравнима с эталоном или лучше | ТЗ §4, План §2.2 |
| `FIELD-3.1` | 3 | Отмена/отбой до ответа и причины GSM (занят, отклонён, несуществующий номер, `CANCEL` от FreeSWITCH, второй одновременный вызов `486`) | FreeSWITCH получает точные SIP-коды `486`/`603`/`404`/`480`/`487`, `STATE_DISCONNECTING` рвёт плечо мгновенно, второй вызов получает `486` без помех активному | ТЗ §3.1, `docs/RFC_MATRIX.md` |
| `FIELD-3.2` | 3 | `183 Session Progress` (early media) → `200 OK`, hold/resume с MOH, `re-INVITE`/`UPDATE` смена кодека (PCMA ↔ G.722), Session Timers (`Session-Expires`) | `183` → `200 OK` переходит в `BRIDGED` со звуком; на hold идёт MOH без разрыва; `re-INVITE`/`UPDATE` отвечают `200 OK` с одним `m=audio` (без `m=text`) и без перезапуска `GsmAudioEngine`; таймер сессии продлевается | ТЗ §3.2, `docs/RFC_MATRIX.md` |
| `FIELD-3.3` | 3 | DTMF RFC 4733 в реальный IVR (включая подряд одинаковые цифры `555`) и 30 с RTP-таймаут (активный звонок vs hold) | Все цифры IVR распознаны без дублей и потерь; обрыв RTP на активном звонке разрывает вызов через ~30 с; 2+ мин на hold без RTP **не** разрывают вызов | ТЗ §3.2, §3.4, `docs/RFC_MATRIX.md` |
| `FIELD-3.4` | 3 | Обрыв Wi-Fi на 10–30 с с возвратом того же IP и перезапуск FreeSWITCH | После возврата Wi-Fi с тем же IP транспорты PJSIP пересоздаются и `REGISTER` восстанавливается немедленно; звонки проходят в обе стороны | ТЗ §3.4, §4.4, `docs/RFC_MATRIX.md` |
| `FIELD-4.1` | 4 | Однократная миграция `SharedPreferences` → `files/config/gateway.ini` и доставка нового INI через `tools/push-config.sh` | Файл `gateway.ini` создан с правами `0600` и владельцем `com.callagent.gateway` (без `codec`/`call_monitor`/заглушек); `SmsStore`/`SmsOutbox`/`CallLogStore` не затронуты; `tools/push-config.sh` атомарно обновляет конфиг с сохранением UID:GID, `0600` и SELinux-контекста | ТЗ §4.1–4.2, План §4.1 |
| `FIELD-4.2` | 4 | Все 5 сценариев reload: невалидный INI на старте, невалидный INI в работе, правка во время активного звонка, недоступный SIP-сервер | На старте с битым INI шлюз ждёт исправления и сам стартует после правки; в работе битый INI отклоняется с сохранением регистрации; правка SIP во время звонка не рвёт разговор и применяется сразу после `IDLE`; при недоступном сервере конфиг не откатывается | ТЗ §4.2, План §4.1 |
| `FIELD-4.3` | 4 | Ротация файловых логов `files/logs/gateway.log[.1..N]` и маскирование секретов (вкл. `logging.sip_trace = true`) | Права `0600`, формат `YYYY-MM-DD HH:MM:SS.SSS LEVEL [call=<id|->] [TAG] message`, общий объём ограничен `max_file_size_kb * max_files`; в логах нет пароля SIP, Digest `Authorization`, SRTP `inline:` и текста SMS | ТЗ §4.3, План §4.1 |
| `FIELD-4.4` | 4 | Headless `MainActivity` в `pjsip` и автозапуск после `adb reboot` без касания экрана | При открытии приложения нет редактора настроек/номеронабирателя/USSD/Snoop (только статус и пути); после `adb reboot` `BootReceiver` → `am start` запускает `GatewayService` с `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE`, Default Dialer сохраняется, звонок проходит со звуком | ТЗ §4.4, План §4.1 |
