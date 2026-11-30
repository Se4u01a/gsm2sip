# Status — gsm2sip (2026-11-30)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 — Инженерный каркас и прототип PJSIP без GSM-звука
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** `1.1` (`DONE`, переход к `1.2`)
- **Единая команда проверки:** `.\tools\Dev.ps1 check`
- **Блокеры:** Docker Desktop daemon не запущен на локальной Windows-машине (C++ host-тесты и инварианты работают нативно через MinGW g++/CMake/Python; контейнерные сборки PJSIP 2.18 и Gradle требуют запуска Docker Desktop либо Linux сборочного сервера).

## Реализовано и покрыто автотестами
- `1.1` — Инициализирована локальная кодовая база `pulpoff/gsm2sip` (`535c4a6`), настроены `AGENTS.md`, `docs/`, `.gitattributes`, `.gitignore`, быстрые авто-инварианты (`tools/check_invariants.py`), CLI `tools/Dev.ps1`, `.githooks/pre-commit` и `native/Dockerfile`.

## Подтверждено в реальной / ручной проверке
- Пока нет (полевые проверки на Poco X3 NFC ещё не выполнялись).

## Ожидает реальной / ручной проверки
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.1` .. `FIELD-1.6` — Этап 1 (после завершения задач `1.2` и `1.3` и сборки APK на Linux/Docker).

## Известные ограничения
- Локальная Windows-среда не имеет JDK/Android SDK/NDK/SWIG в PATH; Android/PJSIP сборка и Kotlin unit-тесты выполняются в Docker (`native/Dockerfile`) или на Linux сборочном сервере заказчика.
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно.

## Следующие шаги
1. Выполнить `1.2`: `native/config_site.h`, lock-free SPSC `FrameQueue`, `GsmAudioPort`, `SipFilterPolicy` + `pjsip_module`, JNI-мост, `native/build-pjsip.sh`, CMake и host/PJSIP тесты.
2. Выполнить `1.3`: `SipEngine`, доменные протокольные правила, `PjSipEngine` (Этап 1 без GSM-звука), Gradle flavors `pjsip`/`legacy` и JVM unit-тесты.
