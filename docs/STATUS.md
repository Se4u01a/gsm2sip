# Status — gsm2sip (2026-11-30)

## Быстрое восстановление контекста (Handover)
- **Текущая фаза / веха:** Этап 1 (`1.1`..`1.3`, `R1`) и Этап `2.1` (`GsmAudioEngine`, `PlaybackPacer`, `GsmAudioDsp`, `AudioHalDrainParser`) завершены (`DONE`); базовый SIP-обмен Этапа 1 подтверждён пользователем на реальном телефоне. Активно выполняется `2.2` — подключение `GsmAudioEngine` к `GsmAudioPort` и `PjCallOrchestrator`.
- **Ветка Git:** `pjsip-migration` (база: `pulpoff/gsm2sip` @ `535c4a6`, локальная, без push)
- **Активная задача:** `2.2` — подключение `GsmAudioEngine` к `PjSipEngine` (`GsmAudioPort` 8/16 кГц) и `PjCallOrchestrator` (переключение с тона 440 Гц на реальный GSM-звук + Qualcomm HAL drain wait + 10-секундная телеметрия).
- **Единая команда проверки (локально на Windows):** `.\tools\Dev.ps1 check`
- **Команды полной сборки (Docker `gsm2sip-pjsip-builder:latest` / Linux-сервер):**
  1. `./native/build-pjsip.sh --target=linux-test`
  2. `./native/build-pjsip.sh --target=android`
  3. `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest assemblePjsipDebug assembleLegacyDebug --no-daemon`
- **Блокеры:** отсутствуют для кодовой и сборочной части; для полевых проверок требуется физический Xiaomi Poco X3 NFC (`surya`) + FreeSWITCH 1.10.12.

## Реализовано и покрыто автотестами (фактически запущено и пройдено)
- **Инварианты и гигиена (`python tools/check_invariants.py` / `.\tools\Dev.ps1 check`):** PASS (`62` управляемых файла, UTF-8 без BOM, строгие LF/CRLF, архитектурные границы `pjsip` vs `legacy` vs `sip.engine`, закрепление PJPROJECT `2.18` @ `bd4a7189`).
- **Native C++ host unit-тесты (Windows MinGW g++ `-Wall -Wextra -Werror -Wpedantic`):** PASS (`2/2`: `test_frame_queue` 7 наборов, `test_sip_filter_policy` 4 набора).
- **Native C++ интеграционные тесты с реальным PJSIP 2.18 (Docker Linux `build-linux`):** PASS (`3/3` в `1.62 s`):
  - `frame_queue` (7 наборов), `sip_filter_policy` (4 набора);
  - `pjsip_integration`: живые UDP-запросы через `mod-gsm2sip-filter` (`403 Forbidden` с чужого IP, молчаливый drop чужого `ACK`, `405 Method Not Allowed` с `Allow:` без `MESSAGE` на `MESSAGE` с разрешённого IP), проверка кодеков (только `PCMA/8000/1`, `PCMU/8000/1`, `G722/16000/1`), ресемплинг `GsmAudioPort` `8 kHz -> 16 kHz` через конференц-мост PJMEDIA, корректный `onUnload` при `ep.libDestroy()`.
- **Android `arm64-v8a` нативная сборка (`env -u ANDROID_NDK_ROOT ./native/build-pjsip.sh --target=android`):** PASS — собраны `libpjsua2.so` (`7.1 MB`) и `libc++_shared.so` (`1.8 MB`), подтверждены экспорты `JNI_OnLoad` и `Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeSelfTest`, подтверждена поддержка `ANDROID_NDK_HOME`.
- **Kotlin JVM & Robolectric unit-тесты (Docker `./gradlew testPjsipDebugUnitTest testLegacyDebugUnitTest`):** PASS:
  - `testPjsipDebugUnitTest`: **56/56** (`GsmAudioDspTest=10`, `PlaybackPacerTest=6`, `AudioHalDrainParserTest=5`, `PjCallOrchestratorTest=4`, `SipHeaderParserTest=6`, `SipConfigValidatorTest=5`, `RegistrationBackoffPolicyTest=2`, `DtmfTimestampTrackerTest=3`, `CallMediaReadinessTrackerTest=2`, `DtmfTest=13`);
  - `testLegacyDebugUnitTest`: **34/34** (`PcmaCodecTest=3`, `DtmfTest=13`, и общие тесты `sip.engine`).
- **Сборка и верификация APK (`assemblePjsipDebug`, `assembleLegacyDebug`):** PASS:
  - `app-pjsip-debug.apk`: `android:extractNativeLibs=false`, `zipalign -c -v 4` -> `Verification succesful`, `dexdump` подтверждает отсутствие legacy `Sip*`/`CallOrchestrator`/`RtpSession`/`Srtp`/`G722Codec`/`StunClient` классов в DEX.
  - `app-legacy-debug.apk`: собирается без изменений в legacy SIP/RTP исходниках.

## Подтверждено в реальной / ручной проверке
- Базовый SIP-обмен и генерация тона 440 Гц в RTP (Этап 1, `v1.5.0-pjsip.1`) подтверждены пользователем на реальном Android-устройстве (SIP-регистрация и установление вызова корректны).

## Ожидает реальной / ручной проверки
- `FIELD-0.3` / `FIELD-0.4` — Этап 0 (эталон SIP → GSM, задержка, причина пачек RTP, откат Magisk ZIP, 3 перезагрузки на Poco X3 NFC).
- `FIELD-1.1` .. `FIELD-1.6` — Этап 1 (установка `pjsipDebug` APK в Magisk priv-app, `nativeSelfTest`, регистрация UDP/TCP на FreeSWITCH 1.10.12, звонки с тоном/эхом, 403 с чужого IP, 405 на MESSAGE, 603 на REFER, 484 без номера, отказ старта при TLS/SRTP, 50 циклов вызовов подряд).

## Известные ограничения
- Два локальных коммита этапа П (локальное сохранение SMS в SQLite) отсутствуют в публичном `535c4a6` и будут применены/перенесены заказчиком отдельно (учесть правки в `SmsReceiver.kt` и `GatewayService.kt` при слиянии).
- GSM-аудио ещё не подключено к `GsmAudioPort` (Этап 1 работает в режиме тона 440 Гц / loopback / тишины; подключение `GsmAudioEngine` — Этап 2).

## Следующие шаги
1. Выполнить полевую приёмку Этапа 0 и Этапа 1 (`FIELD-0.3`..`FIELD-1.6`) на Poco X3 NFC + FreeSWITCH 1.10.12.
2. После приёмки Этапа 1 перейти к Этапу 2 (`2.1`: выделение `GsmAudioEngine` из `RtpSession.kt`).
