# План разработки — gsm2sip (миграция SIP/RTP на PJSIP 2.18)

Единый источник правды по этапам, задачам, критериям приёмки и статусам (`TODO`, `IN_PROGRESS`, `BLOCKED`, `DONE`).
Основа: `gsm2sip ТЗ на прототип GSM↔SIP-шлюза` и `gsm2sip переход на PJSIP — проект и план`, базовая ветка `pulpoff/gsm2sip` @ `535c4a6`.

---

## Этап 0 — Полевые замеры и проверка отката (на телефоне, без правок кода)

### 0.1. Эталон, замер задержки, откат и перезагрузка на Poco X3 NFC
- **Статус:** `TODO` (ручные полевые работы на устройстве заказчика, код не меняется)
- **Цель:** снять эталонные логи (`Capture: source=...`, звуковые команды), задержку SIP → GSM, проверить причину пачек RTP (Wi-Fi power save), проверить откат Magisk ZIP и 3 перезагрузки без касания телефона.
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

---

## Этап 2 — Выделение `GsmAudioEngine` и подключение GSM-звука через PJMEDIA (`planned`)

### 2.1. Выделение `GsmAudioEngine` из `RtpSession.kt` и проверка темпа вывода (`AudioTrack` / `playbackHeadPosition`)
- **Статус:** `TODO`
- **Зависимости:** приёмка Этапа 1 на Poco X3 NFC

### 2.2. Подключение `GsmAudioEngine` к `GsmAudioPort` (8/16 кГц) и замер задержки / 30-минутный прогон
- **Статус:** `TODO`
- **Зависимости:** `2.1`

---

## Этап 3 — Все сценарии звонков, DTMF, re-INVITE/UPDATE, RTP-таймаут, SMS БД (`planned`)

### 3.1. Полные сценарии вызовов, RFC-матрица, DTMF RFC 4733, hold/re-INVITE/UPDATE, восстановление после сбоев
- **Статус:** `TODO`
- **Зависимости:** приёмка Этапа 2

---

## Этап 4 — INI-конфигурация, безопасное перечитывание, файловые логи, удаление обычного GUI (`planned`)

### 4.1. INI-конфиг, атомарный reload, файловые логи с ротацией, служебная Activity
- **Статус:** `TODO`
- **Зависимости:** приёмка Этапа 3

---

## Этап 5 — Очистка legacy-кода и итоговая приёмка (`planned`)

### 5.1. Удаление `linux/` и заменённого SIP/RTP-кода, итоговая приёмка на Poco X3 NFC (100 звонков, 30 мин, 72 ч, 10 перезагрузок)
- **Статус:** `TODO`
- **Зависимости:** приёмка Этапа 4
