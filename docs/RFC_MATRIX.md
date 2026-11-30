# RFC Compliance Matrix — gsm2sip (PJSIP 2.18)

Матрица соответствия требованиям RFC из ТЗ для нового SIP/RTP-стека `pjsip` (PJPROJECT 2.18 @ `bd4a7189`).
Явно разделяются: **реализация в коде**, **покрытие автотестами** и **статус полевой проверки** на Xiaomi Poco X3 NFC + FreeSWITCH 1.10.12.

---

## 1. SIP-сигналинг и транспорт

| RFC | Требование (ТЗ §3.2–3.4) | Реализация в `gsm2sip` | Автотесты | Полевая проверка |
|---|---|---|---|---|
| **RFC 3261 §7.3.3** | Полные имена SIP-заголовков (`Via`, `From`, `To`, `Call-ID`, `Contact`, `Content-Type`, `Content-Length`) без 1-буквенных сокращений; парсер принимает обе формы | `native/src/sip_filter.cpp` (`use_compact_form = PJ_FALSE`) | `test_pjsip_integration` (живые UDP `403`/`405` с проверкой `Via:`/`From:`/`To:`/`Call-ID:`/`Content-Length:` и отсутствия `v:/f:/t:/i:/l:`) | Ожидает проверки (`FIELD-2.x`) |
| **RFC 3261 §18.1.1** | Транспорт UDP + TCP на локальном порту 5062; автоматический переход на TCP при размере запроса > 1300 байт (`PJSIP_UDP_SIZE_THRESHOLD`) | `PjSipEngine.kt` (`PJSIP_TRANSPORT_UDP` + `PJSIP_TRANSPORT_TCP`, `localPort = 5062`, `publicAddress = localIp`), `PJSIP_UDP_SIZE_THRESHOLD = 1300` | `test_pjsip_integration` (UDP+TCP транспорты), `SipConfigValidatorTest` (`localIp`) | Подтверждено UDP (`pcap` 2026-12-01); TCP >1300 B ожидает `FIELD-1.4` |
| **RFC 3261 §17 / §8.2** | Фильтрация чужих IP до transaction layer (`403 Forbidden` stateless); молчаливое поглощение чужого `ACK` (на `ACK` ответы запрещены) | `native/src/sip_filter.cpp` (`PJSIP_MOD_PRIORITY_TSX_LAYER - 1`) + `native/src/sip_filter_policy.hpp` | `test_sip_filter_policy` (4 набора), `test_pjsip_integration` (живые UDP `403` и silent drop `ACK`) | Ожидает `FIELD-1.5` |
| **RFC 3261 §8.2.1 / §21.4.5** | Запрет `SIP MESSAGE` в MVP: ответ `405 Method Not Allowed` с `Allow` без `MESSAGE`; вычищение `MESSAGE` из исходящих `Allow`; отключение авто-200 PJSIP | `native/src/sip_filter.cpp` (`onRxRequest`, `stripMessageFromAllowInTx`), `PjSipEngine.kt` (`autoRespondSipMessage = false`) | `test_sip_filter_policy`, `test_pjsip_integration` (живой UDP `MESSAGE` → `405` с `Allow` без `MESSAGE`) | `Allow` без `MESSAGE` подтверждён в `pcap` (`180 Ringing`/`408`); `405` ожидает `FIELD-1.5` |
| **RFC 3261 §21.4.22 / §21.4.24 / §21.4.26 / §21.6.2** | Корректные финальные коды: `484 Address Incomplete` (нет номера назначения / невалидный номер), `486 Busy Here` (шлюз занят / абонент занят), `404` (несуществующий номер), `403` (MMI/USSD / запрет вызова), `480` (недоступен), `503` (радио/HAL недоступны), `408` (таймаут набора 45 с), `487` (отмена), `603 Decline` (отказ / `REFER` / `Replaces`) | `PjCallOrchestrator.kt`, `GsmDisconnectSipMapper.kt`, `PjSipEngine.kt` (`onCallTransferRequest`, `onCallReplaceRequest`) | `GsmDisconnectSipMapperTest` (6), `PjCallOrchestratorTest` (`484`/`403`/`486`/`404`/`408`/`503`) | `408` на 45 с подтверждён в `pcap`; остальные коды ожидают `FIELD-3.1` |
| **RFC 3261 §9 / §15** | `CANCEL` на каждой стадии установления (`GSM_DIALING` / `SIP_CALLING` / `SIP_RINGING`), `BYE` после `200 OK`; немедленное завершение SIP при GSM `STATE_DISCONNECTING` и по 250 мс watchdog | `PjCallOrchestrator.kt` (`handleGsmTerminated`, `ensureGsmStateWatchdog`, `tearDown`), `PjSipEngine.kt` (`Call.hangup`) | `PjCallOrchestratorTest` (`STATE_DISCONNECTING`, `gsmWatchdog`, ранний отбой в `GSM_DIALING`) | Ожидает `FIELD-3.1` |
| **RFC 3261 §10** | Регистрация `Expires: 1800` (или меньше по ответу сервера), обновление до истечения, backoff повторов `15 с .. 5 мин`, без периодических `OPTIONS` | `PjSipEngine.kt` (`timeoutSec = 1800`, `retryIntervalSec = 0`), `RegistrationBackoffPolicy.kt` | `RegistrationBackoffPolicyTest` (2) | `200 OK, expires=1800s` подтверждён в `pjsip.log` |
| **RFC 5626** | Keepalive CRLF только для TCP (`PJSIP_TCP_KEEP_ALIVE_INTERVAL = 90`); для UDP keepalive отключён (`udpKaIntervalSec = 0`) | `PjSipEngine.kt` (`natConfig.udpKaIntervalSec = 0L`), PJPROJECT `sip_config.h` (`PJSIP_TCP_KEEP_ALIVE_INTERVAL = 90`) | `PjSipEngine` конфиг (проверено по исходникам PJPROJECT 2.18) | Ожидает `FIELD-3.4` |

---

## 2. Идентификация вызывающего (Privacy & Asserted Identity)

| RFC | Требование (ТЗ §3.3) | Реализация в `gsm2sip` | Автотесты | Полевая проверка |
|---|---|---|---|---|
| **RFC 3325** | GSM → SIP: `From` и Digest-авторизация — учётная запись шлюза; номер звонящего передаётся в `P-Asserted-Identity: <sip:+E164@domain>` (без `P-Preferred-Identity`). SIP → GSM: входящий caller ID читается из `P-Asserted-Identity` (от доверенного сервера), затем `From` (без опоры на нестандартный `Remote-Party-ID`) | `PjSipEngine.kt` (`makeCall`), `SipHeaderParser.kt` (`buildPAssertedIdentityValue`, `parseIncomingInvite`) | `SipHeaderParserTest` (6) | Ожидает проверки GSM → SIP (`FIELD-1.4`) |
| **RFC 3323 §4.1.1.3 + RFC 3325** | При скрытом/пустом номере звонящего передаётся канонический анонимный URI `<sip:anonymous@anonymous.invalid>` (RFC 3323 §4.1.1.3 допускает `anonymous@anonymous.invalid` для скрытой идентичности в доверенном домене) | `SipHeaderParser.buildPAssertedIdentityValue(null/blank)` → `<sip:anonymous@anonymous.invalid>` | `SipHeaderParserTest` | Ожидает `FIELD-3.1` |

---

## 3. SDP Offer/Answer, кодеки, Early Media, Hold, re-INVITE, UPDATE, Session Timers

| RFC | Требование (ТЗ §3.4) | Реализация в `gsm2sip` | Автотесты | Полевая проверка |
|---|---|---|---|---|
| **RFC 3264** | Один медиапоток `m=audio` (без `m=video` и без `m=text` — в том числе при `re-INVITE`/`UPDATE`/offerless `re-INVITE`); минимальный набор кодеков `PCMA/8000`, `PCMU/8000`, `G722/16000` + `telephone-event`; соблюдение порядка кодеков удалённой стороны (`PJMEDIA_SDP_NEG_PREFER_REMOTE_CODEC_ORDER = 1`); `488 Not Acceptable Here` при отсутствии общего кодека | `native/config_site.h`, `PjSipEngine.kt` (`configureCodecPriorities`, `onCallRxOffer`, `onCallRxReinvite`, `onCallTxOffer`, `videoCount = 0`, `textCount = 0`) | `test_pjsip_integration` (проверка точного списка компилируемых кодеков), `tools/check_invariants.py` (`config_site.h`) | Подтверждено `PCMA`/`PCMU`/`G722` на Linux; полевой `FIELD-2.1` ожидает прогона |
| **RFC 3264 §8.4 (Hold/Resume)** | Поддержка удержания (`a=sendonly`, `a=inactive`) и возврата (`a=sendrecv`): `GsmAudioEngine` и `GsmAudioPort` не переоткрываются; `REMOTE_HOLD` сохраняет медиа-путь (для MOH) и ставит на паузу 30 с RTP-таймаут | `PjSipEngine.kt` (`PJSUA_CALL_HOLD_TYPE_RFC3264`, `onCallMediaState` с `onHold = isRemoteHold`), `PjCallOrchestrator.kt`, `RtpInactivityMonitor.kt` | `CallMediaReadinessTrackerTest` (3), `RtpInactivityMonitorTest` (6), `PjCallOrchestratorTest` (`hold/resume/re-INVITE`) | Ожидает `FIELD-3.2` |
| **RFC 3261 / RFC 3960 (Early Media 183)** | `183 Session Progress` с ранним медиа и последующий `200 OK` без повторного `onCallMediaState` корректно переводят вызов в `BRIDGED` после подтверждения и ответа GSM | `CallMediaReadinessTracker.kt`, `PjCallOrchestrator.kt` (`onCallProgress`, `onCallMediaActive`) | `CallMediaReadinessTrackerTest`, `PjCallOrchestratorTest` (`183 early media -> 200 OK -> BRIDGED`) | Ожидает `FIELD-3.2` |
| **RFC 3311 (`UPDATE`) & RFC 3261 §14 (`re-INVITE`)** | Пересогласование медиа (смена кодека 8↔16 кГц, смена RTP-адреса, hold/resume) через `re-INVITE` и `UPDATE`; конференц-мост PJMEDIA ресемплирует без переоткрытия `GsmAudioEngine` | `PjSipEngine.kt` (`onCallRxOffer`, `onCallRxReinvite`, `onCallTxOffer`, фиксация `boundPortRate`), `GsmAudioPort` | `test_pjsip_integration` (`8kHz <-> 16kHz` bridge), `PjCallOrchestratorTest` | Ожидает `FIELD-3.2` |
| **RFC 4028 (Session Timers)** | Явная настройка `PJSUA_SIP_TIMER_OPTIONAL`, `Min-SE = 90 s`, `Session-Expires = 1800 s` | `PjSipEngine.kt` (`buildAccountConfig`: `callConfig.timerUse/timerMinSESec/timerSessExpiresSec`) | Проверено компиляцией против SWIG 2.18 и `assemblePjsipDebug` | Ожидает `FIELD-3.2` |

---

## 4. RTP, DTMF и прикладные тайм-ауты

| RFC | Требование (ТЗ §3.4) | Реализация в `gsm2sip` | Автотесты | Полевая проверка |
|---|---|---|---|---|
| **RFC 3550 / RFC 3551** | RTP-диапазон `30000–40000`, `noVad = true`, `ecTailLen = 0` (без дублирования с GSM DSP), правильная тишина с первого пакета (`0xD5` PCMA / `0xFF` PCMU), 30 с таймаут отсутствия RTP на активном вызове (не срабатывает на hold) | `PjSipEngine.kt`, `RtpInactivityMonitor.kt`, `PjCallOrchestrator.kt` (`startRtpWatchdog`) | `RtpInactivityMonitorTest` (6), `PjCallOrchestratorTest` (RTP timeout + hold exemption) | Ожидает `FIELD-3.3` |
| **RFC 4733 (DTMF) & RFC 6086** | Приём DTMF только через RTP `telephone-event` (RFC 4733); `SIP INFO` игнорируется (RFC 6086). Отсев по RTP `timestamp` (устойчивость к потерям START/END, перестановкам, повторным END и багу PJSIP `IS_UPDATE` на одинаковых цифрах подряд); `DtmfRelay` обеспечивает `minToneMs = 120`, `interDigitGapMs = 60`, `maxToneMs = 2000` | `PjSipEngine.kt` (`onDtmfEvent`), `DtmfTimestampTracker.kt`, `PjCallOrchestrator.kt`, `Dtmf.kt` (`DtmfRelay`) | `DtmfTimestampTrackerTest` (6), `DtmfTest` (13), `PjCallOrchestratorTest` (DTMF `"55"` + SIP INFO ignore) | Ожидает `FIELD-3.3` (голосовое меню GSM) |

---

## 5. Отложено вне MVP (явный отказ при включении)

| Стандарт | Политика MVP (решение 29.11.2026) | Реализация | Автотесты |
|---|---|---|---|
| **TLS (RFC 5630) / SRTP (RFC 3711 / RFC 4568)** | Отложены без срока; в нативной сборке `PJ_HAS_SSL_SOCK = 0`, `PJMEDIA_HAS_SRTP = 0`; при включении `tlsEnabled=true` или `srtpEnabled=true` шлюз отказывается запускаться без отката на открытый SIP/RTP | `native/config_site.h`, `SipConfigValidator.kt`, `PjSipEngine.kt` | `SipConfigValidatorTest` (6), `tools/check_invariants.py` |
