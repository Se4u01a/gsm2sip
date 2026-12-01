#!/usr/bin/env python3
"""Generate an Android PJSIP gateway.ini from a pulled SharedPreferences gateway.xml.

Ported and adapted from linux/tools/conf-from-android-xml.py during Stage 5 cleanup.
The input is the Android app's legacy preferences file,
/data/data/com.callagent.gateway/shared_prefs/gateway.xml (pulled via adb/root
or from a backup). Because the output contains the SIP password, it is written
with mode 0600 on POSIX systems and never prints secret values to stdout: only
key names are reported.

Usage:
    ini-from-android-xml.py gateway.xml gateway.ini [--force]
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import xml.etree.ElementTree as ET
from typing import Any

PLACEHOLDER_SERVERS = {"callagent.pro"}
PLACEHOLDER_NUMBERS = {"+49123123123123", "49123123123123"}

DROPPED_LEGACY_KEYS = {
    "codec": "MVP fixes codecs to PCMA/PCMU/G722 in PJSIP",
    "call_monitor": "Snoop/call monitor GUI removed in headless mode",
    "use_stun": "NAT/STUN disabled in MVP (LAN link to FreeSWITCH)",
}

SLOT_KEY_RE = re.compile(r"^own_number_slot_([0-7])$")
AGENT_VOL_MIN = -3
AGENT_VOL_MAX = 3


def read_prefs(path: str) -> dict[str, Any]:
    """Parse Android SharedPreferences XML into a plain Python dict."""
    prefs: dict[str, Any] = {}
    root = ET.parse(path).getroot()
    for el in root:
        name = el.get("name")
        if name is None:
            continue
        if el.tag == "string":
            prefs[name] = el.text or ""
        elif el.tag in ("int", "long"):
            val = el.get("value")
            if val is not None:
                prefs[name] = int(val)
        elif el.tag == "boolean":
            prefs[name] = el.get("value") == "true"
        elif el.tag == "float":
            val = el.get("value")
            if val is not None:
                prefs[name] = float(val)
    return prefs


def _clean_single_line(value: Any) -> str:
    return str(value).replace("\r", "").replace("\n", "").strip()


def _format_ini_value(value: str) -> str:
    """Match GatewayIniParser quoting rules so special passwords round-trip safely."""
    if not value:
        return ""
    if value.startswith('"') or value != value.strip():
        escaped = value.replace("\\", "\\\\").replace('"', '\\"')
        return f'"{escaped}"'
    return value


def _bool_str(value: Any, default: bool = False) -> str:
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, str):
        low = value.strip().lower()
        if low in ("true", "1", "yes"):
            return "true"
        if low in ("false", "0", "no"):
            return "false"
    return "true" if default else "false"


def _int_clamped(value: Any, default: int, lo: int, hi: int) -> tuple[int, bool]:
    try:
        n = int(value)
    except (TypeError, ValueError):
        return default, False
    clamped = max(lo, min(hi, n))
    return clamped, (clamped != n)


def _sanitize_phone(raw: str, key: str, warnings: list[str]) -> str:
    if not raw:
        return ""
    if raw in PLACEHOLDER_NUMBERS:
        warnings.append(f"dropped placeholder {key} value")
        return ""
    if "*" in raw or "#" in raw:
        warnings.append(f"dropped MMI/USSD {key} value (contains * or #)")
        return ""
    return raw


def convert_prefs_to_ini(prefs: dict[str, Any]) -> tuple[str, list[str], list[str], list[str]]:
    """Convert parsed SharedPreferences dict into canonical 8-section gateway.ini text.

    Every emitted section and key strictly matches GatewayIniValidator.ALLOWED_KEYS.
    Returns (ini_text, carried_keys, skipped_reasons, warnings).
    """
    carried: list[str] = []
    skipped: list[str] = []
    warnings: list[str] = []

    raw_server = _clean_single_line(prefs.get("server", ""))
    if raw_server.lower() in PLACEHOLDER_SERVERS:
        warnings.append("dropped placeholder server value (configure [sip].server manually)")
        server = ""
    else:
        server = raw_server
        if server:
            carried.append("server")

    port, port_clamped = _int_clamped(prefs.get("port", 5060), 5060, 1, 65535)
    if "port" in prefs:
        carried.append("port")
        if port_clamped:
            warnings.append(f"clamped out-of-range port={prefs.get('port')} to {port}")

    user = _clean_single_line(prefs.get("user", ""))
    if user:
        carried.append("user")

    raw_pass = str(prefs.get("pass", "")).replace("\r", "").replace("\n", "")
    password = raw_pass
    if password:
        carried.append("pass")

    autoconnect = _bool_str(prefs.get("autoconnect", True), default=True)
    if "autoconnect" in prefs:
        carried.append("autoconnect")

    sip_tls_bool = _bool_str(prefs.get("sip_tls", False), default=False) == "true"
    if "sip_tls" in prefs:
        carried.append("sip_tls")
        if sip_tls_bool:
            warnings.append("sip_tls=true is blocked in MVP; gateway will refuse to start until disabled")

    raw_srtp_bool = _bool_str(prefs.get("srtp_enabled", False), default=False) == "true"
    if raw_srtp_bool and not sip_tls_bool:
        warnings.append("stale srtp_enabled=true ignored because sip_tls=false")
        srtp_bool = False
    else:
        srtp_bool = raw_srtp_bool
        if "srtp_enabled" in prefs:
            carried.append("srtp_enabled")
            if srtp_bool:
                warnings.append("srtp_enabled=true is blocked in MVP; gateway will refuse to start until disabled")

    own_number = _sanitize_phone(_clean_single_line(prefs.get("own_number", "")), "own_number", warnings)
    if own_number:
        carried.append("own_number")

    slot_numbers: dict[int, str] = {}
    for key, val in sorted(prefs.items()):
        m = SLOT_KEY_RE.match(key)
        if not m:
            continue
        cleaned = _sanitize_phone(_clean_single_line(val), key, warnings)
        if not cleaned:
            continue
        slot_numbers[int(m.group(1))] = cleaned
        carried.append(key)

    agent_vol_step, vol_clamped = _int_clamped(
        prefs.get("agent_vol_step", 0), 0, AGENT_VOL_MIN, AGENT_VOL_MAX
    )
    if "agent_vol_step" in prefs:
        carried.append("agent_vol_step")
        if vol_clamped:
            warnings.append(
                f"clamped legacy agent_vol_step={prefs.get('agent_vol_step')} to {agent_vol_step} "
                f"(allowed {AGENT_VOL_MIN}..{AGENT_VOL_MAX})"
            )

    audio_diag = _bool_str(prefs.get("audio_diag", False), default=False)
    if "audio_diag" in prefs:
        carried.append("audio_diag")

    translit_ascii = _bool_str(prefs.get("translit_ascii", False), default=False)
    if "translit_ascii" in prefs:
        carried.append("translit_ascii")

    sms_forward_sip = _bool_str(prefs.get("sms_forward_sip", False), default=False)
    if "sms_forward_sip" in prefs:
        carried.append("sms_forward_sip")

    for k, why in DROPPED_LEGACY_KEYS.items():
        if k in prefs:
            skipped.append(f"{k} ({why})")

    lines = [
        "# Generated by tools/ini-from-android-xml.py from SharedPreferences gateway.xml.",
        "# Contains SIP credentials: keep mode 0600 and deploy via tools/push-config.sh.",
        "",
        "[sip]",
        f"server = {server}",
        f"port = {port}",
        f"user = {user}",
        f"pass = {_format_ini_value(password)}",
        "local_port = 5062",
        f"autoconnect = {autoconnect}",
        "registration_expires_sec = 1800",
        "",
        "[security]",
        f"sip_tls = {'true' if sip_tls_bool else 'false'}",
        f"srtp_enabled = {'true' if srtp_bool else 'false'}",
        "use_stun = false",
        "",
        "[media]",
        "rtp_port_start = 30000",
        "rtp_port_range = 10000",
        "rtp_inactivity_timeout_sec = 30",
        "stage1_audio_mode = gsm",
        "stage1_sip_only = false",
        "",
        "[gsm]",
        f"own_number = {own_number}",
    ]
    for slot in sorted(slot_numbers):
        lines.append(f"own_number_slot_{slot} = {slot_numbers[slot]}")
    lines.extend([
        "dial_timeout_sec = 45",
        "",
        "[audio]",
        "profile = auto",
        f"agent_vol_step = {agent_vol_step}",
        f"audio_diag = {audio_diag}",
        "dump_audio = false",
        "",
        "[sms]",
        f"sms_forward_sip = {sms_forward_sip}",
        f"translit_ascii = {translit_ascii}",
        "",
        "[logging]",
        "level = INFO",
        "sip_trace = false",
        "max_file_size_kb = 1024",
        "max_files = 5",
        "",
        "[recovery]",
        "reg_backoff_initial_sec = 15",
        "reg_backoff_max_sec = 300",
        "screen_off_wifi_rescue = true",
        "",
    ])
    return "\n".join(lines), carried, skipped, warnings


def write_private_file(path: str, text: str, force: bool) -> None:
    flags = os.O_WRONLY | os.O_CREAT | (os.O_TRUNC if force else os.O_EXCL)
    try:
        fd = os.open(path, flags, 0o600)
    except FileExistsError:
        raise FileExistsError(f"{path} exists -- pass --force to replace it") from None
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
        if hasattr(os, "fchmod"):
            os.fchmod(f.fileno(), 0o600)
        f.write(text)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(
        description="Convert Android SharedPreferences gateway.xml into a mode-0600 gateway.ini"
    )
    ap.add_argument("xml", help="Path to Android shared_prefs/gateway.xml")
    ap.add_argument("ini", help="Destination gateway.ini path")
    ap.add_argument("--force", action="store_true", help="Overwrite destination file if it exists")
    args = ap.parse_args(argv)

    prefs = read_prefs(args.xml)
    ini_text, carried, skipped, warnings = convert_prefs_to_ini(prefs)

    missing = [k for k in ("server", "user", "pass") if k not in carried]
    if missing:
        sys.stderr.write(
            "gateway.xml is missing required non-placeholder setting(s): "
            + ", ".join(missing)
            + " -- refusing to write incomplete gateway.ini\n"
        )
        return 1

    try:
        write_private_file(args.ini, ini_text, force=args.force)
    except FileExistsError as exc:
        sys.stderr.write(str(exc) + "\n")
        return 1

    print(f"wrote {args.ini} (mode 0600) with keys: " + ", ".join(carried))
    if skipped:
        print("dropped legacy keys: " + "; ".join(skipped))
    for w in warnings:
        print("warning: " + w)
    return 0


if __name__ == "__main__":
    sys.exit(main())
