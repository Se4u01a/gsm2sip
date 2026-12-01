#!/usr/bin/env bash
# Safely push gateway.ini to an Android device with root (Magisk) using an atomic
# temp-file replacement that preserves app UID:GID, 0600 permissions, and SELinux context.
#
# Usage:
#   ./tools/push-config.sh /path/to/gateway.ini [--no-reload] [--serial <adb-serial>]
set -euo pipefail

STAGE_PATH="/data/local/tmp/gsm2sip_gateway.ini.stage"
CFG_PATH="/data/user/0/com.callagent.gateway/files/config/gateway.ini"

LOCAL_INI=""
TRIGGER_RELOAD=1
ADB_SERIAL=""

usage() {
  echo "Usage: $0 <local-gateway.ini> [--no-reload] [--serial <adb-serial>]" >&2
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-reload)
      TRIGGER_RELOAD=0
      shift
      ;;
    --serial|-s)
      if [[ $# -lt 2 || -z "$2" ]]; then
        echo "ERROR: $1 requires an adb serial argument" >&2
        usage
        exit 2
      fi
      ADB_SERIAL="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "ERROR: Unknown option: $1" >&2
      usage
      exit 2
      ;;
    *)
      if [[ -z "${LOCAL_INI}" ]]; then
        LOCAL_INI="$1"
        shift
      else
        echo "ERROR: Unexpected extra argument: $1" >&2
        usage
        exit 2
      fi
      ;;
  esac
done

if [[ -z "${LOCAL_INI}" ]]; then
  usage
  exit 2
fi

if [[ ! -f "${LOCAL_INI}" ]]; then
  echo "ERROR: File not found: ${LOCAL_INI}" >&2
  exit 1
fi

command -v adb >/dev/null 2>&1 || { echo "ERROR: adb not found in PATH" >&2; exit 1; }

run_adb() {
  if [[ -n "${ADB_SERIAL}" ]]; then
    adb -s "${ADB_SERIAL}" "$@"
  else
    adb "$@"
  fi
}

echo "Pushing ${LOCAL_INI} -> ${STAGE_PATH} ..."
run_adb push "${LOCAL_INI}" "${STAGE_PATH}" >/dev/null

# Pipe the entire installation script into a single root shell (`su -c sh`) over stdin.
# Passing a multiline `su -c "..."` argument to `adb shell` loses local shell quoting when
# `adb shell` concatenates arguments for `/system/bin/sh -c`, causing lines after the first
# newline to run unprivileged as `shell`.
echo "Installing atomically into ${CFG_PATH} (0600, app UID:GID, SELinux restorecon) ..."
run_adb shell "su -c sh" <<'EOF'
set -e
PKG="com.callagent.gateway"
FILES_DIR="/data/user/0/${PKG}/files"
CFG_DIR="${FILES_DIR}/config"
CFG_PATH="${CFG_DIR}/gateway.ini"
STAGE_PATH="/data/local/tmp/gsm2sip_gateway.ini.stage"

if [ ! -d "${FILES_DIR}" ]; then
  echo "ERROR: App files dir ${FILES_DIR} does not exist (launch app once first)" >&2
  rm -f "${STAGE_PATH}"
  exit 1
fi

UIDGID=$(stat -c '%u:%g' "${FILES_DIR}")
mkdir -p "${CFG_DIR}"
chown "${UIDGID}" "${CFG_DIR}"
chmod 0700 "${CFG_DIR}"
restorecon "${CFG_DIR}" 2>/dev/null || true

TMP="${CFG_DIR}/gateway.ini.tmp"
cp "${STAGE_PATH}" "${TMP}"
rm -f "${STAGE_PATH}"
chown "${UIDGID}" "${TMP}"
chmod 0600 "${TMP}"
restorecon "${TMP}" 2>/dev/null || true
mv -f "${TMP}" "${CFG_PATH}"
ls -laZ "${CFG_PATH}"
EOF

if [[ "${TRIGGER_RELOAD}" -eq 1 ]]; then
  echo "Triggering explicit reload intent (complementing FileObserver) ..."
  run_adb shell "su -c sh" <<'EOF'
PKG="com.callagent.gateway"
am start-foreground-service -n "${PKG}/.service.GatewayService" -a "com.callagent.gateway.RELOAD_CONFIG" >/dev/null 2>&1 \
  || am startservice -n "${PKG}/.service.GatewayService" -a "com.callagent.gateway.RELOAD_CONFIG" >/dev/null 2>&1 \
  || true
EOF
fi

echo "Done. Verify reload status via: adb logcat -s GatewayService GatewayConfig"
