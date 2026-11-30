# Архитектура системы — gsm2sip

Актуальное описание фактического устройства проекта, границ модулей, потоков данных, жёстких инвариантов и ограничений. Нереализованные элементы явно помечены как `planned`.
Детальная таблица соответствия стандартам RFC и параметрам PJSIP 2.18 ведётся в `docs/RFC_MATRIX.md`.

---

## 1. Назначение и границы

`gsm2sip` — внутренний Android-шлюз GSM↔SIP (`com.callagent.gateway`, `priv-app` через Magisk) на Xiaomi Poco X3 NFC (`surya`, LineageOS Android 15 / SDK 35, `arm64-v8a`), регистрирующийся на FreeSWITCH 1.10.12.

- **В границах MVP:** голосовые вызовы GSM → SIP и SIP → GSM (UDP + TCP, локальный порт 5062, RTP 30000–40000), кодеки PCMA / PCMU / G.722 + DTMF RFC 4733 (`telephone-event`), RFC 4028 Session Timers, RFC 3264 hold / `re-INVITE` / `UPDATE`, hold-aware 30 с контроль RTP-активности, сохранение входящих SMS локально (перенос патча этапа П отдельно).
- **Вне границ MVP:** TLS и SRTP (отложены без срока; при включении в настройках шлюз обязан отказаться запускаться), отправка/пересылка SMS по SIP (`MESSAGE` отклоняется с `405` и убирается из `Allow`), видео, STUN/NAT (NAT между телефоном и FreeSWITCH отсутствует), поддержка других устройств вне существующих профилей.

---

## 2. Структура модулей и слоёв

### Общие и legacy-модули (legacy SIP/RTP read-only до Этапа 5)
- `app/src/main/java/com/callagent/gateway/service/GatewayService.kt` + `DefaultDialerHelper.kt` — foreground service (`phoneCall|microphone`), сетевые колбэки (проброс `localIp`, отслеживание `networkWasLost` для немедленного пересоздания транспортов и перерегистрации даже при возврате Wi-Fi с тем же IP), самовосстановление Default Dialer через root (`cmd telecom` / `cmd role`), уведомления, жизненный цикл; делегирует создание SIP-стека в flavor-специфичный `SipGatewayRuntimeFactory`.
- `app/src/main/java/com/callagent/gateway/gsm/` — `GsmCallService` (`InCallService`), `GsmCallManager`, `CallConnectionService`.
- `app/src/main/java/com/callagent/gateway/rtp/` — `RtpSession.kt`, `Dtmf.kt` (`DtmfRelay`, `DtmfDetector`), `RootPcm.kt`, `RootPcmCapture.kt`, `CaptureSource.kt`.
- `app/src/main/java/com/callagent/gateway/sip/` — legacy SIP/SDP-стек (`SipClient`, `SipCall`, `SipMessage`, `SipAuth`, `SipTransport`) и `bridge/CallOrchestrator.kt`. **Не изменяются и не удаляются до Этапа 5** (подключаются только через `app/src/legacy/.../SipGatewayRuntimeFactory.kt`).
- `magisk/` — Magisk-модуль (`priv-app`, разрешения, `tinymix`, `tinycap`, `tinypcm`). Состав не меняется.

### Реализованные слои PJSIP 2.18 (Этапы 1–3)
Зависимости направлены к доменным/протокольным правилам; `org.pjsip.*` изолирован в адаптере `app/src/pjsip/`:

| Слой | Расположение | Ответственность |
|---|---|---|
| Домен / контракты SIP | `app/src/main/java/com/callagent/gateway/sip/engine/` | `SipEngine`, `SipModels` (вкл. `SipStreamStats`), `SipGatewayRuntime`, `SipConfigValidator`, `SipHeaderParser`, `RegistrationBackoffPolicy`, `DtmfTimestampTracker`, `CallMediaReadinessTracker` (с отслеживанием `mediaOnHold`), `GsmDisconnectSipMapper`, `RtpInactivityMonitor`. Без зависимостей на `org.pjsip.*` и Android SDK. |
| PJSIP адаптер (Android) | `app/src/pjsip/` | `Gsm2SipJni` (`org.pjsip.gsm2sip`), `PjSipNativeBridge`, `PjSipEngine` (поток `sip-control`, PJSUA2 `Endpoint`/`Account`/`Call`, явный `delete()`, RFC 4028 Session Timers + RFC 3264 hold, audio-only guard `onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer` против `m=text`, привязка `GsmAudioPort` 8/16 кГц с сохранением частоты через hold/re-INVITE и MOH на `REMOTE_HOLD`, `getCallStreamStats()`), `PjCallOrchestrator` (управление `GsmAudioSession`, ожидание Qualcomm HAL drain, `GsmDisconnectSipMapper`, `STATE_DISCONNECTING` + 250 мс GSM watchdog, 30 с / 70 с таймеры GSM → SIP, hold-aware 30 с RTP inactivity watchdog, DTMF RFC 4733 → Telecom), `SipGatewayRuntimeFactory`. Включается только в Gradle flavor `pjsip`. |
| Legacy адаптер (Android) | `app/src/legacy/` | `SipGatewayRuntimeFactory` — оборачивает нетронутые `SipClient` + `CallOrchestrator` + `StunClient` для отката. Включается только в Gradle flavor `legacy`. |
| Нативный C++-слой | `native/src/` | Lock-free SPSC `FrameQueue`, `GsmAudioPort` (`pjmedia_port` + `pj::AudioMedia`), `SipFilterPolicy` + `pjsip_module` (`PJSIP_MOD_PRIORITY_TSX_LAYER - 1`), JNI-функции (`gsm2sip_jni.cpp`). Линкуется в единую `libpjsua2.so`. |
| GSM-аудио | `app/src/pjsip/.../pjsip/audio/` | `GsmAudioEngine` (`GsmAudioSession`), `PlaybackPacer` (unsigned 32-bit `playbackHeadPosition` + wall-clock fallback + дописывание partial writes), `GsmAudioDsp` (чистый DSP/эхо-шумоподавление/soft-limiter/ресемплинг), `AudioFramePipe` (`PjSipAudioFramePipe` через `DirectByteBuffer`, 0 вызовов `pjlib`), `AudioHalDrainParser` (`dumpsys media.audio_flinger`). |

---

## 3. Потоки данных и точки интеграции

- **Управление SIP:** один выделенный поток `sip-control`, зарегистрированный через `Endpoint.libRegisterThread`. PJSIP callbacks не блокируются и не выполняют root-команды; синхронно выполняются только требуемые библиотекой решения (создание `Call`, `603` на `REFER`, отклонение `Replaces`, принудительно audio-only `CallSetting` в `onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer`). Удаление `Call` (`delete()`) всегда переносится на `sip-control`.
- **Аудиопоток (Этапы 2–3 — `GSM_BRIDGE` по умолчанию):** PJMEDIA conference bridge (16 кГц, тактирование null-устройством, `sndAutoCloseTime=-1`) ↔ C++ `GsmAudioPort` (8 или 16 кГц, фиксируется на первом активном медиа вызова и не меняется при hold/re-INVITE; при `PJSUA_CALL_MEDIA_REMOTE_HOLD` порт остаётся подключённым для передачи MOH, а `onHold=true` ставит на паузу RTP-таймаут) ↔ две lock-free SPSC `FrameQueue` (uplink/downlink) ↔ `DirectByteBuffer` JNI (`PjSipAudioFramePipe`) ↔ `GsmAudioEngine` (`GSM-Play` с `PlaybackPacer` и `GSM-Capt` на `THREAD_PRIORITY_URGENT_AUDIO`, `GSM-Diag` раз в 10 с). Медиапоток PJSIP **никогда** не вызывает Java/JNI, а аудиопотоки Kotlin **никогда** не вызывают `pjlib`/PJSUA2.
- **Контроль живости вызова и таймеры (Этап 3):**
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
| Изоляция домена от PJSUA2 | Код вне `app/src/pjsip/` не импортирует `org.pjsip.*`; `sip/engine/` не импортирует `android.*` | `tools/check_invariants.py` |
| Один SIP-стек в APK | Выбор стека только compile-time (Gradle flavors `pjsip` / `legacy`), без скрытого runtime-переключателя | `tools/check_invariants.py` + `app/build.gradle.kts` |
| Запрет TLS/SRTP в MVP | Включённые `sip_tls` или `srtp_enabled` блокируют запуск шлюза с явной ошибкой, без отката в открытый режим | `SipConfigValidatorTest` + `PjSipEngine.start` |
| Запрет правок legacy-стека | Файлы `app/src/main/java/com/callagent/gateway/sip/{SipClient,SipCall,SipMessage,SipAuth,SipTransport}.kt`, `bridge/CallOrchestrator.kt` и `rtp/RtpSession.kt` не модифицируются до приёмки Этапа 5 | `git diff` / ревью |
| Фиксированная версия PJSIP | PJPROJECT строго тег `2.18`, коммит `bd4a7189d83d94237b6f42f3b8274664dbe6ff94`; никаких ручных правок в дереве | `native/build-pjsip.sh` + `tools/check_invariants.py` |
| Единая `libpjsua2.so` | Весь собственный C++ линкуется в `libpjsua2.so`; JNI-класс `org.pjsip.gsm2sip.Gsm2SipJni` экспортируется через штатный `pjsua2jni.map` без дублирования `JNI_OnLoad` | `native/build-pjsip.sh` (`nm -D` проверка) |
| Потоки без `pjlib` | `FrameQueue` не вызывает `pjlib` и не блокируется, пустая очередь отдаёт нули | `test_frame_queue` + `tools/check_invariants.py` |
| Строго аудио-SDP | Входящие и исходящие `INVITE` / `re-INVITE` / `UPDATE` всегда с `audioCount=1, videoCount=0, textCount=0` (без `m=text`) | `PjSipEngine` (`onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer`) |
| Гигиена файлов и PowerShell 5.1 | UTF-8 без BOM, нет смешанных CRLF/LF, `.ps1` строго чистый ASCII | `tools/check_invariants.py` |

---

## 5. Источники истины (SSOT) и сгенерированные артефакты

| Артефакт | Источник истины | Команда синхронизации / проверки |
|---|---|---|
| `app/src/pjsip/jniLibs/arm64-v8a/libpjsua2.so` и `libc++_shared.so` | `native/build-pjsip.sh` + `native/config_site.h` + `native/src/` + PJPROJECT `2.18` (`bd4a7189`) | `./native/build-pjsip.sh --target=android` |
| `app/src/pjsip/java/org/pjsip/pjsua2/*` | SWIG-генерация внутри `native/build-pjsip.sh` | `./native/build-pjsip.sh --target=android` |
| `compile_commands.json` (native) | `native/CMakeLists.txt` | `.\tools\Dev.ps1 test-native` (`-DCMAKE_EXPORT_COMPILE_COMMANDS=ON`) |
| `docs/PLAN.md`, `docs/STATUS.md`, `docs/RFC_MATRIX.md` | Ручное обновление в каждом коммите этапа | `python tools/check_invariants.py` |

---

## 6. Жизненный цикл, потокобезопасность и ограничения

- `targetSdk = 34` (не поднимать до 35 без отдельной проверки запрета запуска foreground service `phoneCall` из `BOOT_COMPLETED`).
- `minSdk = 26`, `ABI = arm64-v8a`, `extractNativeLibs = false` (`packaging.jniLibs.useLegacyPackaging = false`, несжатые `.so` в APK + `zipalign`) для загрузки из `priv-app` без изменения структуры Magisk-модуля.
- Объекты PJSUA2 `Endpoint`, `LogWriter`, `Account`, `ToneGenerator`, `StreamStat` и `Call` удерживаются по сильной ссылке и освобождаются явным `delete()` в потоке `sip-control`.
- `GsmAudioPort` освобождает ресурсы только в `on_destroy` по `pj_grp_lock_t`, так как удаление порта из PJMEDIA conference bridge асинхронно.
- Все изменения остаются локальными (передаются патчами); лицензия PJSIP (GPL v2+ / commercial) ограничивает использование внутренним контуром компании.

---

## 7. Архитектурные решения (ADR)

Ключевые решения зафиксированы в проектных документах:
1. **PJSIP 2.18 (`bd4a7189`) + PJSUA2 + тонкий C++-слой** (вместо латания legacy SIP-стека или полного JNI с нуля).
2. **Свои lock-free SPSC-очереди кадров вместо `pjmedia_delay_buf`** (`delaybuf` не отдаёт тишину при опустошении, падает по assert из незарегистрированных потоков, скрывает заполнение).
3. **SIP-фильтр на приоритете `PJSIP_MOD_PRIORITY_TSX_LAYER - 1`** (приоритет перед PJSUA обходился внутридиалоговыми `BYE`/`MESSAGE`).
4. **Compile-time разделение стеков (Gradle flavors `pjsip` и `legacy`)**: сохраняет нетронутый legacy-код до Этапа 5 и гарантирует физическое наличие ровно одного SIP-стека в APK.
5. **Набор кодеков MVP:** PCMA, PCMU, G.722, `telephone-event` (RFC 4733); порядок собственного предложения `PCMA, PCMU, G722`; TLS/SRTP/STUN/видео отключены.
6. **JNI-пакет `org.pjsip.gsm2sip.Gsm2SipJni`:** позволяет линковать наш C++ в единую `libpjsua2.so` и экспортировать символы через штатный `pjsua2jni.map` (`Java_org_pjsip_*;`) без модификации upstream PJPROJECT.
7. **Явный audio-only `CallSetting` в `onCallRxOffer`/`onCallRxReinvite`/`onCallTxOffer`:** нейтрализует дефолт `pjsua_call_setting_default()` (`txt_cnt = 1`) в PJSIP 2.18, чтобы `re-INVITE`/`UPDATE` никогда не добавляли `m=text`.
8. **Hold-aware контроль RTP-активности по `stat.rtcp.rxStat.pkt` (`RtpInactivityMonitor`):** приостанавливает 30 с таймаут на hold/re-INVITE, отслеживает MOH-пакеты в удержании и корректно обрабатывает сброс счётчика при пересоздании PJMEDIA stream.
