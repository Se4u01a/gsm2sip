# Status — gsm2sip (2026-11-30)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 — Инженерный каркас и прототип PJSIP без GSM-звука
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** `1.2` (`DONE`, переход к `1.3`)
- **Единая команда проверки:** `.\tools\Dev.ps1 check`
- **Блокеры:** Docker Desktop daemon не запущен на локальной Windows-машине (инварианты и C++ host-тесты выполняются нативно через Python + MinGW g++ 16.1.0 + CMake/Ninja; сборка PJSIP 2.18 `linux-test`/`android` и Gradle-тесты требуют запуска Docker Desktop либо Linux сборочного сервера).

## Реализовано и покрыто автотестами
- `1.1` — Инженерный каркас, `AGENTS.md`, `docs/`, `.gitattributes`, `.gitignore`, быстрые инварианты (`tools/check_invariants.py`), CLI `tools/Dev.ps1`, `.githooks/pre-commit`, `native/Dockerfile`.
- `1.2` — Нативный C++-слой и сборка PJSIP 2.18:
  - `native/config_site.h`, `native/build-pjsip.sh`, `native/CMakeLists.txt`;
  - `native/src/frame_queue.hpp` (покрыто `test_frame_queue`: 7 наборов — тишина/underrun, 8/16 кГц, overrun, clock-drift сброс тихого кадра с сохранением порядка, поколения/stale writes, lossless и drift-drop многопоточные SPSC-стрессы);
  - `native/src/sip_filter_policy.hpp` (покрыто `test_sip_filter_policy`: 4 набора — 403/тихий ACK от чужих IP, 405 на MESSAGE от сервера, нормализация IPv6/`::ffff:`, динамическое обновление IP, удаление `MESSAGE` из `Allow`);
  - `native/src/sip_filter.cpp`, `native/src/gsm_audio_port.cpp`, `native/src/gsm2sip_jni.cpp`, `native/tests/test_pjsip_integration.cpp` (сверены по реальным заголовкам PJPROJECT 2.18 @ `bd4a7189`; компиляция и прогон с линкованным PJSIP выполняются через `./native/build-pjsip.sh --target=linux-test` в Docker/Linux).

## Подтверждено в реальной / ручной проверке
- Пока нет (полевые проверки на Poco X3 NFC ещё не выполнялись).

## Ожидает реальной / ручной проверки
- Контейнерный/Linux прогон `./native/build-pjsip.sh --target=linux-test` (`test_pjsip_integration` с реальным `pj::Endpoint`) и `./native/build-pjsip.sh --target=android` (кросс-сборка `libpjsua2.so` `arm64-v8a`).
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.1` .. `FIELD-1.6` — Этап 1 (после завершения задачи `1.3` и сборки `pjsipDebug` APK на Linux/Docker).

## Известные ограничения
- Локальная Windows-среда не имеет JDK/Android SDK/NDK/SWIG в PATH; Android/PJSIP сборка и Kotlin unit-тесты выполняются в Docker (`native/Dockerfile`) или на Linux сборочном сервере заказчика.
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно.

## Следующие шаги
1. Выполнить `1.3`: `SipEngine`, доменные протокольные правила, `PjSipEngine` (Этап 1 без GSM-звука), Gradle flavors `pjsip`/`legacy` и JVM unit-тесты.
2. Запустить Docker/Linux сборку `./native/build-pjsip.sh --target=linux-test`, `--target=android` и `./gradlew testPjsipDebugUnitTest assemblePjsipDebug`.
