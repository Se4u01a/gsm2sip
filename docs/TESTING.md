# Тестирование — gsm2sip

Постоянная стратегия тестирования, команды сборки/проверок, окружение и воспроизводимые ручные/полевые тест-кейсы.

---

## 1. Стратегия тестирования

1. **Автоматические инварианты (< 1 с):** `python tools/check_invariants.py` — кодировки (UTF-8 без BOM), чистота ASCII в `.ps1`, отсутствие смешанных CRLF/LF (64 управляемых файла, включая корневые скрипты, Gradle/Kotlin-модули, `DefaultDialerHelper` и Stage 2 аудио-слой), архитектурные границы (нет импортов `org.pjsip.*` вне `app/src/pjsip/` и `app/src/testPjsip/`, нет legacy-импортов в `app/src/pjsip/`), фиксация версии PJSIP `2.18` / `bd4a7189`, отсутствие незаполненных шаблонов в `docs/`. Запускается в `.\tools\Dev.ps1 check` и `.githooks/pre-commit`.
2. **Native C++ host unit-тесты (Windows MinGW g++ / Linux g++):** детерминированные тесты с `-Wall -Wextra -Werror -Wpedantic` для SPSC `FrameQueue` (тишина на пустой очереди, поколения, clock drift drop, многопоточный стресс) и `SipFilterPolicy` (403, тихий drop ACK, 405 на MESSAGE, очистка `Allow`).
3. **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Linux / Docker):** `native/build-pjsip.sh --target=linux-test` — сборка PJPROJECT 2.18 и проверка `GsmAudioPort` в PJMEDIA conference bridge, компиляционного набора кодеков, живых UDP-пакетов через `mod-gsm2sip-filter` (`403`, тихий drop `ACK`, `405` с `Allow` без `MESSAGE`, полные имена заголовков `Via`/`From`/`To`/`Call-ID`/`Content-Length` без 1-буквенных сокращений) и выгрузки модуля (`onUnload`).
4. **Kotlin JVM & Robolectric unit-тесты (Linux / Docker / сборочный сервер):**
   - `./gradlew testPjsipDebugUnitTest` — 66 тестов: доменная логика (`SipConfigValidatorTest`=6, `SipHeaderParserTest`=6, `RegistrationBackoffPolicyTest`=2, `DtmfTimestampTrackerTest`=3, `CallMediaReadinessTrackerTest`=2), `DefaultDialerHelperTest`=5, чистый GSM DSP / `PlaybackPacer` / `AudioHalDrainParser` (`GsmAudioDspTest`=10, `PlaybackPacerTest`=6, `AudioHalDrainParserTest`=5), `DtmfTest`=13 и Robolectric-тесты оркестратора `PjCallOrchestratorTest`=8 (включая `GSM_BRIDGE`, hold/re-INVITE, Qualcomm HAL drain);
   - `./gradlew testLegacyDebugUnitTest` — 40 тестов обратной совместимости legacy flavor (`PcmaCodecTest`=3, `DtmfTest`=13, `DefaultDialerHelperTest`=5 и общие тесты `sip.engine`).
5. **Верификация артефакта APK:** проверка `android:extractNativeLibs=false` (`aapt2`), 4 KB выравнивания (`zipalign -c -v 4`) и отсутствия legacy SIP/RTP классов в DEX `pjsip`-сборки (`dexdump`).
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
```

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
| `FIELD-2.2` | 2 | Телеметрия раз в 10 с и контроль темпа `PlaybackPacer` | В `logcat` и UI-статистике каждые 10 с присутствуют `AUDIO: ... trk(HEAD unp=...f/...ms ... pw=... err=0 to=0) \| ul(...) dl(...) \| rtp(...)`; `unplayedMs` стабильно ~20–60 мс без роста | План §2.1–2.2 |
| `FIELD-2.3` | 2 | Два последовательных звонка подряд на Poco X3 NFC (пауза < 2 с) | Второй звонок (как входящий GSM, так и исходящий SIP → GSM с `180 Ringing`) ждёт `Audio HAL TELEPHONY_TX ready` и проходит со звуком без залипания | План §2.2 |
| `FIELD-2.4` | 2 | 30-минутный непрерывный разговор + замер задержки SIP → GSM | Нет нарастания задержки, нет срыва звука и утечек; медианная задержка SIP → GSM сравнима с эталоном или лучше | ТЗ §4, План §2.2 |
