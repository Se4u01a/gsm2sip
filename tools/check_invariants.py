#!/usr/bin/env python3
"""Fast (< 1s) architectural and hygiene invariant checks for gsm2sip."""

from __future__ import annotations

import pathlib
import re
import subprocess
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parent.parent

# Directories and files owned or actively maintained during the PJSIP migration.
MANAGED_FILES = [
    "AGENTS.md",
    ".gitattributes",
    ".editorconfig",
    ".gitignore",
    ".githooks/pre-commit",
    "tools/check_invariants.py",
    "tools/Dev.ps1",
    "tools/push-config.sh",
    "tools/ini-from-android-xml.py",
    "tools/test_ini_from_android_xml.py",
    "build.sh",
    "setup.sh",
    "gradlew",
    "app/build.gradle.kts",
    "app/src/main/java/com/callagent/gateway/RootShell.kt",
    "app/src/main/java/com/callagent/gateway/service/GatewayService.kt",
    "app/src/main/java/com/callagent/gateway/service/GatewayLog.kt",
    "app/src/main/java/com/callagent/gateway/service/GatewayConfigManager.kt",
    "app/src/main/java/com/callagent/gateway/service/BootReceiver.kt",
    "app/src/main/java/com/callagent/gateway/service/DefaultDialerHelper.kt",
    "app/src/main/java/com/callagent/gateway/service/DeviceSilenceHelper.kt",
    "app/src/test/java/com/callagent/gateway/service/DefaultDialerHelperTest.kt",
    "app/src/main/java/com/callagent/gateway/gsm/GsmCallManager.kt",
    "app/src/test/java/com/callagent/gateway/gsm/MixerCommandSerializerTest.kt",
    "app/src/main/java/com/callagent/gateway/rtp/Dtmf.kt",
    "app/src/test/java/com/callagent/gateway/rtp/DtmfTest.kt",
    "app/src/main/java/com/callagent/gateway/sms/SmsReceiver.kt",
    "app/src/test/java/com/callagent/gateway/sms/TransliterateTest.kt",
]

MANAGED_DIRS = [
    "docs",
    "native/src",
    "native/tests",
    "app/src/main/java/com/callagent/gateway/sip/engine",
    "app/src/main/java/com/callagent/gateway/config",
    "app/src/main/java/com/callagent/gateway/logging",
    "app/src/test/java/com/callagent/gateway/sip/engine",
    "app/src/test/java/com/callagent/gateway/config",
    "app/src/test/java/com/callagent/gateway/logging",
    "app/src/pjsip",
    "app/src/testPjsip",
]

NATIVE_TOP_FILES = [
    "native/Dockerfile",
    "native/CMakeLists.txt",
    "native/config_site.h",
    "native/build-pjsip.sh",
]

EXECUTABLE_SCRIPTS = (
    "build.sh",
    "setup.sh",
    "gradlew",
    "native/build-pjsip.sh",
    "tools/push-config.sh",
    "tools/ini-from-android-xml.py",
    "tools/check_invariants.py",
)

CRLF_EXTS = {".ps1", ".ini", ".cmd"}
TEXT_EXTS = {
    ".h", ".hpp", ".c", ".cpp", ".kt", ".kts", ".java", ".xml", ".sh",
    ".py", ".md", ".json", ".yml", ".yaml", ".toml", ".ps1", ".ini",
    ".txt", ".map", ".example",
}
TEXT_NAMES = {
    "Dockerfile", "CMakeLists.txt", "pre-commit", "gradlew",
    ".gitignore", ".gitattributes", ".editorconfig",
}

EXPECTED_PJSIP_TAG = "2.18"
EXPECTED_PJSIP_COMMIT = "bd4a7189d83d94237b6f42f3b8274664dbe6ff94"

STAGE5_REMOVED_PATHS = (
    "linux",
    "app/src/legacy",
    "app/src/testLegacy",
    "app/src/main/java/com/callagent/gateway/sip/SipAuth.kt",
    "app/src/main/java/com/callagent/gateway/sip/SipCall.kt",
    "app/src/main/java/com/callagent/gateway/sip/SipClient.kt",
    "app/src/main/java/com/callagent/gateway/sip/SipMessage.kt",
    "app/src/main/java/com/callagent/gateway/sip/SipTransport.kt",
    "app/src/main/java/com/callagent/gateway/bridge/CallOrchestrator.kt",
    "app/src/main/java/com/callagent/gateway/rtp/RtpSession.kt",
    "app/src/main/java/com/callagent/gateway/rtp/RtpPacket.kt",
    "app/src/main/java/com/callagent/gateway/rtp/Srtp.kt",
    "app/src/main/java/com/callagent/gateway/rtp/G722Codec.kt",
    "app/src/main/java/com/callagent/gateway/net/StunClient.kt",
)


def collect_managed_files() -> list[pathlib.Path]:
    files: set[pathlib.Path] = set()
    for rel in MANAGED_FILES + NATIVE_TOP_FILES:
        p = ROOT / rel
        if p.is_file():
            files.add(p)
    for rel_dir in MANAGED_DIRS:
        d = ROOT / rel_dir
        if not d.is_dir():
            continue
        for p in d.rglob("*"):
            if not p.is_file():
                continue
            # Ignore generated SWIG bindings under app/src/pjsip/java/org/pjsip/pjsua2
            rel_posix = p.relative_to(ROOT).as_posix()
            if rel_posix.startswith("app/src/pjsip/java/org/pjsip/pjsua2/"):
                continue
            if rel_posix.startswith("app/src/pjsip/jniLibs/"):
                continue
            if p.suffix.lower() in TEXT_EXTS or p.name in TEXT_NAMES:
                files.add(p)
    return sorted(files)


def check_file_hygiene(errors: list[str]) -> int:
    files = collect_managed_files()
    for p in files:
        rel = p.relative_to(ROOT).as_posix()
        raw = p.read_bytes()

        if raw.startswith(b"\xef\xbb\xbf"):
            errors.append(f"[BOM] UTF-8 BOM forbidden: {rel}")

        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            errors.append(f"[UTF8] Invalid UTF-8 in {rel}: {exc}")
            continue

        has_crlf = b"\r\n" in raw
        has_bare_lf = b"\n" in raw.replace(b"\r\n", b"")
        if has_crlf and has_bare_lf:
            errors.append(f"[EOL] Mixed CRLF and LF line endings in {rel}")
        elif p.suffix.lower() in CRLF_EXTS:
            if has_bare_lf:
                errors.append(f"[EOL] Expected CRLF line endings in {rel}")
        else:
            if has_crlf:
                errors.append(f"[EOL] Expected LF line endings in {rel}")

        if p.suffix.lower() == ".ps1":
            non_ascii = [(idx + 1, ch) for idx, ch in enumerate(text) if ord(ch) >= 128]
            if non_ascii:
                pos, ch = non_ascii[0]
                errors.append(
                    f"[PS1-ASCII] Non-ASCII char U+{ord(ch):04X} at offset {pos} in {rel}"
                )
    return len(files)


def check_architecture_boundaries(errors: list[str]) -> None:
    # 1. No org.pjsip.* imports outside app/src/pjsip/ and app/src/testPjsip/
    for base in ("app/src/main", "app/src/test"):
        d = ROOT / base
        if not d.is_dir():
            continue
        for p in d.rglob("*.kt"):
            rel = p.relative_to(ROOT).as_posix()
            text = p.read_text(encoding="utf-8")
            if re.search(r"^\s*import\s+org\.pjsip\.", text, re.MULTILINE):
                errors.append(
                    f"[ARCH] Forbidden org.pjsip.* import outside app/src/pjsip/: {rel}"
                )

    # 2. No legacy SipClient / SipCall / RtpSession / StunClient imports inside app/src/pjsip/
    pjsip_dir = ROOT / "app/src/pjsip"
    if pjsip_dir.is_dir():
        forbidden = (
            "com.callagent.gateway.sip.SipClient",
            "com.callagent.gateway.sip.SipCall",
            "com.callagent.gateway.sip.SipBuilder",
            "com.callagent.gateway.rtp.RtpSession",
            "com.callagent.gateway.net.StunClient",
        )
        for p in pjsip_dir.rglob("*.kt"):
            rel = p.relative_to(ROOT).as_posix()
            text = p.read_text(encoding="utf-8")
            for sym in forbidden:
                if f"import {sym}" in text:
                    errors.append(
                        f"[ARCH] Single-stack violation: {rel} imports legacy {sym}"
                    )

    # 3. Pure domain packages (sip/engine, config, logging) must not import android.* or org.pjsip.*
    for domain_rel in (
        "app/src/main/java/com/callagent/gateway/sip/engine",
        "app/src/main/java/com/callagent/gateway/config",
        "app/src/main/java/com/callagent/gateway/logging",
    ):
        domain_dir = ROOT / domain_rel
        if not domain_dir.is_dir():
            continue
        for p in domain_dir.rglob("*.kt"):
            rel = p.relative_to(ROOT).as_posix()
            text = p.read_text(encoding="utf-8")
            if re.search(r"^\s*import\s+android\.", text, re.MULTILINE):
                errors.append(
                    f"[DOMAIN] Pure domain file must not import android.*: {rel}"
                )
            if re.search(r"^\s*import\s+org\.pjsip\.", text, re.MULTILINE):
                errors.append(
                    f"[DOMAIN] Pure domain file must not import org.pjsip.*: {rel}"
                )


def check_stage5_cleanup(errors: list[str]) -> None:
    for rel in STAGE5_REMOVED_PATHS:
        if (ROOT / rel).exists():
            errors.append(f"[STAGE5] Removed legacy path must not exist: {rel}")

    converter = ROOT / "tools/ini-from-android-xml.py"
    if not converter.is_file():
        errors.append("[STAGE5] Missing transferred converter: tools/ini-from-android-xml.py")

    svc = ROOT / "app/src/main/java/com/callagent/gateway/service/GatewayService.kt"
    if svc.is_file():
        text = svc.read_text(encoding="utf-8")
        if "callagent.pro" in text:
            errors.append("[STAGE5] GatewayService.kt must not contain placeholder 'callagent.pro'")

    gradle = ROOT / "app/build.gradle.kts"
    if gradle.is_file():
        text = gradle.read_text(encoding="utf-8")
        if 'create("legacy")' in text:
            errors.append('[STAGE5] app/build.gradle.kts must not declare legacy flavor')


def check_scripts_and_git_modes(errors: list[str]) -> None:
    # R4-02 regression: push-config.sh must pipe root commands over stdin (`su -c sh`),
    # never pass multiline `su -c "..."` to `adb shell`.
    push_sh = ROOT / "tools/push-config.sh"
    if push_sh.is_file():
        text = push_sh.read_text(encoding="utf-8")
        if re.search(r'adb\s+.*shell\s+su\s+-c\s+"', text):
            errors.append(
                "[SCRIPT] tools/push-config.sh must not pass inline `su -c \"...\"` to `adb shell`; "
                "pipe script into `su -c sh` via heredoc"
            )
        if 'shell -T su <<' not in text:
            errors.append(
                '[SCRIPT] tools/push-config.sh must execute root commands via `shell -T su <<`'
            )

    # R4-07 regression: documented executable scripts must have Git index mode 100755.
    if (ROOT / ".git").exists():
        proc = subprocess.run(
            ["git", "ls-files", "-s", "--", *EXECUTABLE_SCRIPTS],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode == 0:
            modes: dict[str, str] = {}
            for line in proc.stdout.splitlines():
                parts = line.split()
                if len(parts) >= 4:
                    modes[parts[3]] = parts[0]
            for rel in EXECUTABLE_SCRIPTS:
                mode = modes.get(rel)
                if mode is None:
                    errors.append(f"[GIT-MODE] Script not tracked in git index: {rel}")
                elif mode != "100755":
                    errors.append(
                        f"[GIT-MODE] Executable script {rel} has mode {mode}, expected 100755 "
                        f"(run: git update-index --chmod=+x {rel})"
                    )


def check_native_contracts(errors: list[str]) -> None:
    build_sh = ROOT / "native/build-pjsip.sh"
    if build_sh.is_file():
        text = build_sh.read_text(encoding="utf-8")
        if EXPECTED_PJSIP_TAG not in text:
            errors.append(f"[NATIVE] build-pjsip.sh must pin PJPROJECT tag {EXPECTED_PJSIP_TAG}")
        if EXPECTED_PJSIP_COMMIT not in text:
            errors.append(
                f"[NATIVE] build-pjsip.sh must verify PJPROJECT commit {EXPECTED_PJSIP_COMMIT}"
            )
        if "arm64-v8a" not in text:
            errors.append("[NATIVE] build-pjsip.sh must target arm64-v8a")
        if "android-26" not in text:
            errors.append("[NATIVE] build-pjsip.sh must set APP_PLATFORM=android-26")

    cfg = ROOT / "native/config_site.h"
    if cfg.is_file():
        text = cfg.read_text(encoding="utf-8")
        required_macros = [
            "PJMEDIA_HAS_VIDEO 0",
            "PJ_HAS_SSL_SOCK 0",
            "PJMEDIA_HAS_SRTP 0",
            "PJMEDIA_HAS_G711_CODEC 1",
            "PJMEDIA_HAS_G722_CODEC 1",
            "PJMEDIA_HAS_L16_CODEC 0",
            "PJMEDIA_HAS_GSM_CODEC 0",
            "PJMEDIA_HAS_SPEEX_CODEC 0",
            "PJMEDIA_HAS_ILBC_CODEC 0",
            "PJMEDIA_SDP_NEG_PREFER_REMOTE_CODEC_ORDER 1",
        ]
        for macro in required_macros:
            if macro not in text:
                errors.append(f"[CONFIG] native/config_site.h missing required define: {macro}")
        if "PJMEDIA_RESAMPLE_NONE" in text and re.search(
            r"^\s*#define\s+PJMEDIA_RESAMPLE_IMP\s+PJMEDIA_RESAMPLE_NONE", text, re.MULTILINE
        ):
            errors.append("[CONFIG] Resampling MUST NOT be disabled (breaks 8kHz G.711 on 16kHz bridge)")

    # FrameQueue must never include pjlib headers
    fq = ROOT / "native/src/frame_queue.hpp"
    if fq.is_file():
        text = fq.read_text(encoding="utf-8")
        if re.search(r'#include\s*[<"]pj', text):
            errors.append("[NATIVE] frame_queue.hpp must not include pjlib/pjmedia headers")


def check_config_template(errors: list[str]) -> None:
    tpl = ROOT / "docs/gateway.ini.example"
    if not tpl.is_file():
        errors.append("[CONFIG] Missing required INI template: docs/gateway.ini.example")
        return
    text = tpl.read_text(encoding="utf-8")
    for sec in ("[sip]", "[security]", "[media]", "[gsm]", "[audio]", "[sms]", "[logging]", "[recovery]"):
        if sec not in text:
            errors.append(f"[CONFIG] docs/gateway.ini.example missing section {sec}")
    for forbidden in ("callagent.pro", "+49123123123123"):
        if forbidden in text:
            errors.append(f"[CONFIG] docs/gateway.ini.example must not contain placeholder '{forbidden}'")


def check_docs_sanity(errors: list[str]) -> None:
    placeholder_re = re.compile(r"<(?:укажи|укажите|команда|пример|ссылка)")
    for rel in (
        "AGENTS.md",
        "docs/PLAN.md",
        "docs/STATUS.md",
        "docs/ARCHITECTURE.md",
        "docs/TESTING.md",
        "docs/JOURNAL.md",
    ):
        p = ROOT / rel
        if not p.is_file():
            errors.append(f"[DOCS] Missing required doc file: {rel}")
            continue
        text = p.read_text(encoding="utf-8")
        # Ignore HTML template comments
        text_no_comments = re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)
        match = placeholder_re.search(text_no_comments)
        if match:
            errors.append(f"[DOCS] Unfilled template placeholder '{match.group(0)}' in {rel}")


def main() -> int:
    t0 = time.monotonic()
    errors: list[str] = []

    checked_count = check_file_hygiene(errors)
    check_architecture_boundaries(errors)
    check_stage5_cleanup(errors)
    check_scripts_and_git_modes(errors)
    check_native_contracts(errors)
    check_config_template(errors)
    check_docs_sanity(errors)

    elapsed_ms = (time.monotonic() - t0) * 1000.0
    if errors:
        print(f"INVARIANTS FAILED ({len(errors)} issue(s), {checked_count} files, {elapsed_ms:.0f} ms):")
        for err in errors:
            print(f"  - {err}")
        return 1

    print(f"INVARIANTS OK ({checked_count} files checked in {elapsed_ms:.0f} ms)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
