# Status — gsm2sip (2026-11-30)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 завершён в коде (`1.1`, `1.2`, `1.3` = `DONE`); следующий шаг — сборка и прогон в Docker/Linux + полевая приёмка Этапа 1 на Poco X3 NFC перед переходом к Этапу 2.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** `1.3` (`DONE`)
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** Docker Desktop daemon не запущен на локальной Windows-машине, а JDK/Android SDK/NDK/SWIG в Windows PATH отсутствуют — поэтому локально прогнаны авто-инварианты и native C++ host-тесты, а Linux PJSIP integration test, Android кросс-сборка `libpjsua2.so` и Gradle JVM unit-тесты ожидают запуска в Docker (`native/Dockerfile`) либо на Linux сборочном сервере.

## Реализовано и покрыто автотестами (фактически запущено локально)
- `1.1` — Инженерный каркас, `AGENTS.md`, `docs/`, `.gitattributes`, `.gitignore`, быстрые инварианты (`tools/check_invariants.py`), CLI `tools/Dev.ps1`, `.githooks/pre-commit`, `native/Dockerfile`.
- `1.2` — Нативный C++-слой и сборка PJSIP 2.18:
  - `native/config_site.h`, `native/build-pjsip.sh`, `native/CMakeLists.txt`;
  - `native/src/frame_queue.hpp` — **проверено `test_frame_queue` (7/7 наборов, PASS)**;
  - `native/src/sip_filter_policy.hpp` — **проверено `test_sip_filter_policy` (4/4 набора, PASS)**;
  - `native/src/sip_filter.cpp`, `native/src/gsm_audio_port.cpp`, `native/src/gsm2sip_jni.cpp`, `native/tests/test_pjsip_integration.cpp` — сверены по реальным заголовкам PJPROJECT 2.18 (`bd4a7189`).
- `1.3` — Kotlin-слой и Gradle flavors:
  - Чистый доменный пакет `app/src/main/java/com/callagent/gateway/sip/engine/` (`SipModels`, `SipEngine`, `SipGatewayRuntime`, `SipConfigValidator`, `SipHeaderParser`, `RegistrationBackoffPolicy`, `DtmfTimestampTracker`, `CallMediaReadinessTracker`);
  - PJSIP-адаптер `app/src/pjsip/` (`Gsm2SipJni`, `PjSipNativeBridge`, `PjSipEngine`, `PjCallOrchestrator`, `SipGatewayRuntimeFactory`);
  - Legacy-адаптер `app/src/legacy/` (`SipGatewayRuntimeFactory`) + минимальная привязка `GatewayService.kt` (legacy SIP/RTP файлы не изменены);
  - `app/build.gradle.kts`: flavors `pjsip` (`arm64-v8a`) / `legacy` + `useLegacyPackaging = false` (`extractNativeLibs=false`);
  - Архитектурные границы и гигиена всех 45 управляемых файлов подтверждены `tools/check_invariants.py` (PASS).

## Написано, но ожидает запуска в Docker / Linux-среде (не запускалось на Windows без JDK/Docker)
- `native/tests/test_pjsip_integration.cpp` (`./native/build-pjsip.sh --target=linux-test`).
- Кросс-сборка `libpjsua2.so` + SWIG Java биндинги (`./native/build-pjsip.sh --target=android`).
- JVM unit-тесты в `app/src/test/java/com/callagent/gateway/sip/engine/` (`SipConfigValidatorTest`, `SipHeaderParserTest`, `RegistrationBackoffPolicyTest`, `DtmfTimestampTrackerTest`, `CallMediaReadinessTrackerTest`) и сборка APK (`./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug`).

## Подтверждено в реальной / ручной проверке
- Пока нет (полевые проверки на Poco X3 NFC ещё не выполнялись).

## Ожидает реальной / ручной проверки
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.1` .. `FIELD-1.6` — Этап 1 (установка `pjsipDebug` APK в Magisk priv-app, `nativeSelfTest`, регистрация UDP/TCP на FreeSWITCH 1.10.12, звонки с тоном/эхом, 403 с чужого IP, 405 на MESSAGE, 603 на REFER, 484 без номера, отказ старта при TLS/SRTP).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно.
- GSM-аудио ещё не подключено к `GsmAudioPort` (Этап 1 работает в режиме тона 440 Гц / loopback / тишины; подключение `GsmAudioEngine` — Этап 2).

## Следующие шаги
1. На Linux-сборочном сервере (или после запуска Docker Desktop) прогнать:
   - `.\tools\Dev.ps1 docker-image` → `.\tools\Dev.ps1 docker-pjsip-test` → `.\tools\Dev.ps1 docker-android-build` (или напрямую `./native/build-pjsip.sh` + `./gradlew`).
2. Выполнить полевую приёмку Этапа 0 и Этапа 1 (`FIELD-1.1`..`FIELD-1.6`) на Poco X3 NFC.
3. После приёмки Этапа 1 перейти к Этапу 2 (`2.1`: выделение `GsmAudioEngine` из `RtpSession.kt`).
