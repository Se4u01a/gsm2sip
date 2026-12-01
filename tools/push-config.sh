#!/usr/bin/env bash
# Safely push gateway.ini to an Android device with root (Magisk) using an atomic
# temp-file replacement that preserves app UID:GID, 0600 permissions, and SELinux context.
#
# Usage:
#   ./tools/push-config.sh /path/to/gateway.ini [--no-reload]
set -euo pipefail

PKG="com.callagent.gateway"
FILES_DIR="/data/user/0/${PKG}/files"
CFG_DIR="${FILES_DIR}/config"
CFG_PATH="${CFG_DIR}/gateway.ini"
STAGE_PATH="/data/local/tmp/gsm2sip_gateway.ini.stage"

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <local-gateway.ini> [--no-reload]" >&2
  exit 2
fi

LOCAL_INI="$1"
TRIGGER_RELOAD=1
if [[ "${2:-}" == "--no-reload" ]]; then
  TRIGGER_RELOAD=0
fi

if [[ ! -f "${LOCAL_INI}" ]]; then
  echo "ERROR: File not found: ${LOCAL_INI}" >&2
  exit 1
fi

command -v adb >/dev/null 2>&1 || { echo "ERROR: adb not found in PATH" >&2; exit 1; }

echo "Pushing ${LOCAL_INI} -> ${STAGE_PATH} ..."
adb push "${LOCAL_INI}" "${STAGE_PATH}" >/dev/null

echo "Installing atomically into ${CFG_PATH} (0600, app UID:GID, SELinux restorecon) ..."
adb shell su -c "set -e
if [ ! -d '${FILES_DIR}' ]; then
  echo 'ERROR: App files dir ${FILES_DIR} does not exist (launch app once first)' >&2
  rm -f '${STAGE_PATH}'
  exit 1
fi
UIDGID=\$(stat -c '%u:%g' '${FILES_DIR}')
mkdir -p '${CFG_DIR}'
chown \"\${UIDGID}\" '${CFG_DIR}'
chmod 0700 '${CFG_DIR}'
restorecon '${CFG_DIR}' 2>/dev/null || true

TMP='${CFG_DIR}/gateway.ini.tmp'
cp '${STAGE_PATH}' \"\${TMP}\"
rm -f '${STAGE_PATH}'
chown \"\${UIDGID}\" \"\${TMP}\"
chmod 0600 \"\${TMP}\"
restorecon \"\${TMP}\" 2>/dev/null || true
mv -f \"\${TMP}\" '${CFG_PATH}'
ls -laZ '${CFG_PATH}'
"

if [[ "${TRIGGER_RELOAD}" -eq 1 ]]; then
  echo "Triggering explicit reload intent (complementing FileObserver) ..."
  adb shell su -c "am start-foreground-service -n '${PKG}/.service.GatewayService' -a 'com.callagent.gateway.RELOAD_CONFIG' >/dev/null 2>&1 || am startservice -n '${PKG}/.service.GatewayService' -a 'com.callagent.gateway.RELOAD_CONFIG' >/dev/null 2>&1 || true"
fi

echo "Done. Verify reload status via: adb logcat -s GatewayService GatewayConfig"
