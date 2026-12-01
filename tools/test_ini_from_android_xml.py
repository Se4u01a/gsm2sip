#!/usr/bin/env python3
"""Unit tests for tools/ini-from-android-xml.py."""

from __future__ import annotations

import importlib.util
import io
import os
import pathlib
import stat
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

SCRIPT_PATH = pathlib.Path(__file__).resolve().parent / "ini-from-android-xml.py"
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


class IniFromAndroidXmlTest(unittest.TestCase):
    def test_converts_xml_drops_legacy_and_never_prints_password(self) -> None:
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
            self.assertIn("sip_tls = false\n", content)
            self.assertIn("srtp_enabled = false\n", content)
            self.assertIn("use_stun = false\n", content)
            self.assertIn("own_number = \n", content)
            self.assertIn("own_number_slot_0 = +79001112233\n", content)
            self.assertIn("own_number_slot_1 = +79004445566\n", content)
            self.assertIn("agent_vol_step = 2\n", content)
            self.assertIn("audio_diag = true\n", content)
            self.assertIn("translit_ascii = true\n", content)
            self.assertNotIn("codec =", content)
            self.assertNotIn("call_monitor =", content)
            self.assertNotIn("+49123123123123", content)

            if os.name == "posix":
                mode = stat.S_IMODE(os.stat(ini_path).st_mode)
                self.assertEqual(mode, 0o600)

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
