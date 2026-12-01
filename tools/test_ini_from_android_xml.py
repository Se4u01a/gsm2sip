#!/usr/bin/env python3
"""Unit tests for tools/ini-from-android-xml.py."""

from __future__ import annotations

import importlib.util
import io
import os
import pathlib
import re
import stat
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPT_PATH = ROOT / "tools" / "ini-from-android-xml.py"
VALIDATOR_PATH = ROOT / "app/src/main/java/com/callagent/gateway/config/GatewayIniValidator.kt"

SPEC = importlib.util.spec_from_file_location("ini_from_android_xml", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


SAMPLE_XML = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="server">172.16.10.113</string>
    <int name="port" value="5160" />
    <string name="user">gw01</string>
    <string name="pass">SuperSecretPass99!</string>
    <boolean name="autoconnect" value="true" />
    <boolean name="sip_tls" value="false" />
    <boolean name="srtp_enabled" value="true" />
    <boolean name="use_stun" value="true" />
    <string name="codec">g722</string>
    <boolean name="call_monitor" value="true" />
    <string name="own_number">+49123123123123</string>
    <string name="own_number_slot_0">+79001112233</string>
    <string name="own_number_slot_1">+79004445566</string>
    <int name="agent_vol_step" value="2" />
    <boolean name="audio_diag" value="true" />
    <boolean name="translit_ascii" value="true" />
</map>
"""


def _parse_validator_allowed_keys() -> dict[str, set[str]]:
    """Extract ALLOWED_KEYS directly from GatewayIniValidator.kt so schema drift fails immediately."""
    text = VALIDATOR_PATH.read_text(encoding="utf-8")
    m = re.search(
        r"private\s+val\s+ALLOWED_KEYS\s*:\s*Map<String,\s*Set<String>>\s*=\s*mapOf\((.*?)\n\s*\)\s*\n\s*private\s+val\s+SLOT_KEY_REGEX",
        text,
        re.DOTALL,
    )
    assert m is not None, "Could not locate ALLOWED_KEYS in GatewayIniValidator.kt"
    body = m.group(1)
    result: dict[str, set[str]] = {}
    for sec_match in re.finditer(r'"([a-z0-9_]+)"\s+to\s+setOf\((.*?)\)', body, re.DOTALL):
        sec = sec_match.group(1)
        keys = set(re.findall(r'"([a-z0-9_]+)"', sec_match.group(2)))
        result[sec] = keys
    return result


class IniFromAndroidXmlTest(unittest.TestCase):
    def test_converts_xml_drops_legacy_matches_validator_schema_and_never_prints_password(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            xml_path = os.path.join(td, "gateway.xml")
            ini_path = os.path.join(td, "gateway.ini")
            with open(xml_path, "w", encoding="utf-8") as f:
                f.write(SAMPLE_XML)

            out_buf = io.StringIO()
            err_buf = io.StringIO()
            with redirect_stdout(out_buf), redirect_stderr(err_buf):
                rc = MOD.main([xml_path, ini_path])

            self.assertEqual(rc, 0, err_buf.getvalue())
            stdout_text = out_buf.getvalue()
            self.assertNotIn("SuperSecretPass99!", stdout_text)
            self.assertIn("codec", stdout_text)
            self.assertIn("call_monitor", stdout_text)

            content = pathlib.Path(ini_path).read_text(encoding="utf-8")
            for sec in ("[sip]", "[security]", "[media]", "[gsm]", "[audio]", "[sms]", "[logging]", "[recovery]"):
                self.assertIn(sec, content)
            self.assertIn("server = 172.16.10.113\n", content)
            self.assertIn("port = 5160\n", content)
            self.assertIn("user = gw01\n", content)
            self.assertIn("pass = SuperSecretPass99!\n", content)
            self.assertIn("registration_expires_sec = 1800\n", content)
            self.assertIn("sip_tls = false\n", content)
            self.assertIn("srtp_enabled = false\n", content)
            self.assertIn("use_stun = false\n", content)
            self.assertIn("rtp_port_start = 30000\n", content)
            self.assertIn("rtp_port_range = 10000\n", content)
            self.assertIn("rtp_inactivity_timeout_sec = 30\n", content)
            self.assertIn("stage1_audio_mode = gsm\n", content)
            self.assertIn("own_number = \n", content)
            self.assertIn("own_number_slot_0 = +79001112233\n", content)
            self.assertIn("own_number_slot_1 = +79004445566\n", content)
            self.assertIn("dial_timeout_sec = 45\n", content)
            self.assertIn("agent_vol_step = 2\n", content)
            self.assertIn("audio_diag = true\n", content)
            self.assertIn("translit_ascii = true\n", content)
            self.assertIn("reg_backoff_initial_sec = 15\n", content)
            self.assertIn("reg_backoff_max_sec = 300\n", content)

            # R4-01 regression: invalid/legacy keys must NEVER be emitted.
            for forbidden in (
                "reg_retry_min_sec",
                "reg_retry_max_sec",
                "rtp_port_min",
                "rtp_port_max",
                "allowed_senders",
                "codec =",
                "call_monitor =",
                "+49123123123123",
            ):
                self.assertNotIn(forbidden, content)

            # Cross-check every emitted [section].key against GatewayIniValidator.ALLOWED_KEYS.
            allowed = _parse_validator_allowed_keys()
            self.assertEqual(len(allowed), 8)
            current_sec: str | None = None
            for line in content.splitlines():
                stripped = line.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                if stripped.startswith("[") and stripped.endswith("]"):
                    current_sec = stripped[1:-1]
                    self.assertIn(current_sec, allowed, f"Unexpected section [{current_sec}]")
                    continue
                self.assertIsNotNone(current_sec, f"Key outside section: {line}")
                key = stripped.split("=", 1)[0].strip()
                is_slot = current_sec == "gsm" and re.match(r"^own_number_slot_[0-7]$", key) is not None
                self.assertTrue(
                    key in allowed[current_sec] or is_slot,
                    f"Emitted key [{current_sec}].{key} is NOT in GatewayIniValidator.ALLOWED_KEYS",
                )

            if os.name == "posix":
                mode = stat.S_IMODE(os.stat(ini_path).st_mode)
                self.assertEqual(mode, 0o600)

    def test_clamps_agent_vol_step_to_validator_bounds_with_warning(self) -> None:
        # R4-01 regression: GatewayIniValidator allows agent_vol_step in -3..3 (not -6..6).
        for raw, expected in ((6, 3), (-6, -3), (4, 3), (-4, -3)):
            ini_text, _, _, warnings = MOD.convert_prefs_to_ini(
                {
                    "server": "172.16.10.113",
                    "user": "gw01",
                    "pass": "secret",
                    "agent_vol_step": raw,
                }
            )
            self.assertIn(f"agent_vol_step = {expected}\n", ini_text)
            self.assertTrue(
                any("agent_vol_step" in w for w in warnings),
                f"Expected clamp warning for raw={raw}, got {warnings}",
            )

    def test_drops_mmi_numbers_and_quotes_special_passwords(self) -> None:
        ini_text, _, _, warnings = MOD.convert_prefs_to_ini(
            {
                "server": "172.16.10.113",
                "user": "gw01",
                "pass": '"quoted\\secret ',
                "own_number": "*100#",
                "own_number_slot_7": "+79009998877",
            }
        )
        self.assertIn('pass = "\\"quoted\\\\secret "\n', ini_text)
        self.assertIn("own_number = \n", ini_text)
        self.assertIn("own_number_slot_7 = +79009998877\n", ini_text)
        self.assertTrue(any("MMI/USSD" in w for w in warnings))

    def test_refuses_overwrite_without_force_and_allows_with_force(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            xml_path = os.path.join(td, "gateway.xml")
            ini_path = os.path.join(td, "gateway.ini")
            pathlib.Path(xml_path).write_text(SAMPLE_XML, encoding="utf-8")
            pathlib.Path(ini_path).write_text("existing", encoding="utf-8")

            err_buf = io.StringIO()
            with redirect_stderr(err_buf):
                rc_no_force = MOD.main([xml_path, ini_path])
            self.assertEqual(rc_no_force, 1)
            self.assertEqual(pathlib.Path(ini_path).read_text(encoding="utf-8"), "existing")

            out_buf = io.StringIO()
            with redirect_stdout(out_buf):
                rc_force = MOD.main([xml_path, ini_path, "--force"])
            self.assertEqual(rc_force, 0)
            self.assertIn("[sip]", pathlib.Path(ini_path).read_text(encoding="utf-8"))

    def test_rejects_placeholder_server(self) -> None:
        xml = """<?xml version='1.0' encoding='utf-8'?>
        <map>
            <string name="server">callagent.pro</string>
            <string name="user">gw01</string>
            <string name="pass">secret</string>
        </map>
        """
        with tempfile.TemporaryDirectory() as td:
            xml_path = os.path.join(td, "gateway.xml")
            ini_path = os.path.join(td, "gateway.ini")
            pathlib.Path(xml_path).write_text(xml, encoding="utf-8")

            err_buf = io.StringIO()
            with redirect_stderr(err_buf):
                rc = MOD.main([xml_path, ini_path])
            self.assertEqual(rc, 1)
            self.assertFalse(os.path.exists(ini_path))


if __name__ == "__main__":
    unittest.main()
