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

# Script goes to the root shell via stdin with PTY disabled (-T):
# "adb shell" drops local quoting for multiline 'su -c "..."', and PTY allocation
# can hang or mangle stdin/EOF when piping commands into Magisk su.
echo "Installing atomically into ${CFG_PATH} (0600, app UID:GID, SELinux restorecon) ..."
run_adb shell -T su <<'EOF'
set -e
PKG="com.callagent.gateway"
APP_DIR="/data/user/0/${PKG}"
FILES_DIR="${APP_DIR}/files"
CFG_DIR="${FILES_DIR}/config"
CFG_PATH="${CFG_DIR}/gateway.ini"
STAGE_PATH="/data/local/tmp/gsm2sip_gateway.ini.stage"

if [ ! -d "${APP_DIR}" ]; then
  echo "ERROR: App data dir ${APP_DIR} does not exist (package ${PKG} is not installed)" >&2
  rm -f "${STAGE_PATH}"
  exit 1
fi

if [ ! -d "${FILES_DIR}" ]; then
  echo "App files dir ${FILES_DIR} missing — launching ${PKG} headless to initialize ..." >&2
  am start --user 0 -n "${PKG}/.MainActivity" --ez boot_launch true >/dev/null 2>&1 || true
  for _i in 1 2 3 4 5; do
    [ -d "${FILES_DIR}" ] && break
    sleep 1
  done
  if [ ! -d "${FILES_DIR}" ]; then
    UIDGID=$(stat -c '%u:%g' "${APP_DIR}")
    mkdir -p "${FILES_DIR}"
    chown "${UIDGID}" "${FILES_DIR}"
    chmod 0700 "${FILES_DIR}"
    restorecon "${FILES_DIR}" 2>/dev/null || true
  fi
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
  run_adb shell -T su <<'EOF' || echo "WARN: reload intent failed" >&2
PKG="com.callagent.gateway"
if dumpsys activity services "${PKG}/.service.GatewayService" 2>/dev/null | grep -q "ServiceRecord{"; then
  am start-foreground-service --user 0 -n "${PKG}/.service.GatewayService" -a "com.callagent.gateway.RELOAD_CONFIG" >/dev/null 2>&1 \
    || am startservice --user 0 -n "${PKG}/.service.GatewayService" -a "com.callagent.gateway.RELOAD_CONFIG" >/dev/null 2>&1
else
  am start --user 0 -n "${PKG}/.MainActivity" --ez boot_launch true >/dev/null 2>&1 \
    || am start-foreground-service --user 0 -n "${PKG}/.service.GatewayService" -a "com.callagent.gateway.START" --ez boot_launch true >/dev/null 2>&1
fi
EOF
fi

echo "Done. Verify reload status via: adb logcat -s GatewayService GatewayConfig"
