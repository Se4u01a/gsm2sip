#!/system/bin/sh
# service.sh — runs late in boot (after data is decrypted & mounted)
#
# Keeps the priv-app APK in sync when the user updates via 'adb install -r'.
# The updated APK goes to /data/app/ but the priv-app base in the Magisk
# overlay becomes stale.  This script copies the latest APK so the overlay
# is correct on the NEXT reboot.
#
# Also logs CAPTURE_AUDIO_OUTPUT grant status for debugging.

MODDIR="${0%/*}"
TAG="GatewayMagisk"

MOD_VER=$(grep '^version=' "$MODDIR/module.prop" 2>/dev/null | cut -d= -f2)
log -t "$TAG" "SIP-GSM Gateway Magisk Module ${MOD_VER:-unknown} — service.sh running"

PRIV_DIR="$MODDIR/system/priv-app/Gateway"
PRIV_APK="$PRIV_DIR/Gateway.apk"

# ── Sync APK ──────────────────────────────────────────
# pm path returns the currently-active APK (may be /data/app/ update)
APK_PATH=$(pm path com.callagent.gateway 2>/dev/null | head -1 | sed 's/^package://')

if [ -n "$APK_PATH" ] && [ -f "$APK_PATH" ]; then
    if [ ! -f "$PRIV_APK" ]; then
        # No priv-app APK yet — copy it
        mkdir -p "$PRIV_DIR"
        cp "$APK_PATH" "$PRIV_APK"
        chmod 644 "$PRIV_APK"
        log -t "$TAG" "Created priv-app APK from $APK_PATH (reboot needed)"
    elif ! cmp -s "$APK_PATH" "$PRIV_APK" 2>/dev/null; then
        # APK was updated via adb install — sync it
        cp "$APK_PATH" "$PRIV_APK"
        chmod 644 "$PRIV_APK"
        log -t "$TAG" "Synced updated APK from $APK_PATH (reboot needed for priv-app refresh)"
    else
        log -t "$TAG" "Priv-app APK is up to date"
    fi
else
    log -t "$TAG" "Gateway app not installed — nothing to sync"
fi

# ── Wait for PackageManager ───────────────────────────
# service.sh runs in late_start, which is still early enough that `pm` is not
# answering yet: every grant below silently did nothing on a cold boot, which
# is how RECEIVE_SMS came to be ungranted while the log claimed otherwise.
# Backgrounded so the wait does not hold up Magisk's service stage.
wait_for_pm() {
    i=0
    while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 150 ]; do
        sleep 2
        i=$((i + 1))
    done
    i=0
    while ! pm path android >/dev/null 2>&1 && [ $i -lt 30 ]; do
        sleep 2
        i=$((i + 1))
    done
}

# ── Keep the app's Magisk su policy on "allow" ────────
# The gateway is useless without root: it drives the ALSA mixer through
# tinymix to route agent audio into the GSM uplink, and grants itself
# RECORD_AUDIO via appops.  Denied, it still answers calls and bridges them
# with no audio in either direction, which is a much worse failure than not
# answering at all.
#
# A superuser prompt that nobody is there to answer — this is a headless
# gateway — writes policy=1 (deny) permanently, and that is exactly how a
# working device went silent on 2026-09-09.  Seed policy=2 (allow) on every
# boot so a stray prompt or a reinstall cannot leave it denied.
#
# Note this deliberately overrides a manual deny: on a dedicated gateway that
# is the intent.  Remove this module to take the grant away.
seed_su_policy() {
    # The uid is assigned when the app is installed, so it cannot be baked in
    # at flash time and can change across a reinstall.  Read it back instead.
    # dumpsys prints it as userId= up to Android 14 and as appId= on 15.
    SU_UID=$(stat -c %u "/data/user/0/$PKG" 2>/dev/null)
    case "$SU_UID" in
        ''|*[!0-9]*)
            SU_UID=$(dumpsys package "$PKG" 2>/dev/null | grep -m1 -oE '(userId|appId)=[0-9]+' | cut -d= -f2)
            ;;
    esac
    case "$SU_UID" in
        ''|*[!0-9]*)
            log -t "$TAG" "su policy: could not resolve uid for $PKG — not seeded"
            return
            ;;
    esac

    # REPLACE/upsert syntax varies with the schema Magisk ships, so branch on
    # whether the row exists rather than relying on a constraint being there.
    if magisk --sqlite "SELECT policy FROM policies WHERE uid=$SU_UID" 2>/dev/null | grep -q policy; then
        magisk --sqlite "UPDATE policies SET policy=2, until=0 WHERE uid=$SU_UID" >/dev/null 2>&1
    else
        magisk --sqlite "INSERT INTO policies (uid,policy,until,logging,notification) VALUES ($SU_UID,2,0,1,1)" >/dev/null 2>&1
    fi

    if magisk --sqlite "SELECT policy FROM policies WHERE uid=$SU_UID" 2>/dev/null | grep -q "policy=2"; then
        log -t "$TAG" "su policy: uid $SU_UID allowed"
    else
        log -t "$TAG" "su policy: FAILED to allow uid $SU_UID — gateway will bridge calls with no audio"
    fi
}

# ── Grant runtime permissions automatically ───────────
# These normally require user approval via UI prompts.
# Granting them here avoids manual setup on a headless gateway.
PKG="com.callagent.gateway"
(
wait_for_pm
seed_su_policy
for PERM in \
    android.permission.RECORD_AUDIO \
    android.permission.READ_PHONE_STATE \
    android.permission.READ_PHONE_NUMBERS \
    android.permission.READ_CALL_LOG \
    android.permission.RECEIVE_SMS \
    android.permission.SEND_SMS \
    android.permission.ACCESS_FINE_LOCATION \
    android.permission.ACCESS_COARSE_LOCATION \
    android.permission.CALL_PHONE \
    android.permission.ANSWER_PHONE_CALLS \
    android.permission.POST_NOTIFICATIONS \
; do
    pm grant "$PKG" "$PERM" 2>/dev/null && \
        log -t "$TAG" "Granted: $PERM" || \
        log -t "$TAG" "Skip (already granted or N/A): $PERM"
done

# ── Ensure gateway is the Default Dialer on boot/install ─
# Without ROLE_DIALER, Telecom never binds GsmCallService so GSM calls cannot
# reach the gateway. Because PermissionController may be disabled below for
# cold-boot RECORD_AUDIO stability, briefly re-enable any disabled
# PermissionController, grant ROLE_DIALER (with qualification bypass for
# Android 12-15), then restore the disabled state and RECORD_AUDIO appops.
set_default_dialer() {
    _cur=$(cmd telecom get-default-dialer 2>/dev/null | tr -d '\r')
    if [ "$_cur" = "$PKG" ]; then
        log -t "$TAG" "Default dialer: already $PKG"
        return 0
    fi
    _disabled_pc=$(pm list packages -d 2>/dev/null | grep -i permissioncontroller | sed 's/^package://' | tr '\n' ' ')
    for _pc in $_disabled_pc; do
        pm enable "$_pc" >/dev/null 2>&1
    done
    cmd role set-bypassing-role-qualification true >/dev/null 2>&1 || true
    _ok=1
    for _i in 1 2 3 4 5; do
        [ -n "$_disabled_pc" ] && sleep 1
        cmd role add-role-holder --user 0 android.app.role.DIALER "$PKG" >/dev/null 2>&1
        cmd telecom set-default-dialer "$PKG" >/dev/null 2>&1
        settings put secure dialer_default_application "$PKG" >/dev/null 2>&1
        _cur=$(cmd telecom get-default-dialer 2>/dev/null | tr -d '\r')
        if [ "$_cur" = "$PKG" ]; then
            _ok=0
            break
        fi
        [ -z "$_disabled_pc" ] && sleep 1
    done
    cmd role set-bypassing-role-qualification false >/dev/null 2>&1 || true
    if [ "$(getprop ro.hardware 2>/dev/null)" != "exynos9820" ]; then
        for _pc in $_disabled_pc; do
            pm disable "$_pc" >/dev/null 2>&1
            killall "$_pc" 2>/dev/null || true
        done
    fi
    appops set --uid "$PKG" RECORD_AUDIO allow >/dev/null 2>&1
    appops set "$PKG" RECORD_AUDIO allow >/dev/null 2>&1
    if [ "$_ok" = "0" ]; then
        log -t "$TAG" "Default dialer: set to $PKG"
    else
        log -t "$TAG" "Default dialer: FAILED (current=${_cur:-unknown})"
    fi
    return $_ok
}

set_default_dialer

# ── PermissionController: hidden by Magisk overlay ────
# The module's filesystem overlay hides PermissionController's APK
# (system/priv-app/PermissionController/.replace), so Android cannot
# start it at all.  Previous approaches all failed:
#   - killall: auto-restarts in ~3s
#   - appops set --uid: overridden immediately
#   - pm disable-user: Android still started it for service binding
#   - Activity launch: can't get TOP state with screen locked
#
# With the APK hidden at the filesystem level, PermissionController
# never runs, never sets MODE_FOREGROUND, and appops stay as set.
#
# Kill any instance that might have started before module mounted.
#
# Not on the Exynos 9820: its call audio comes straight off the DSP through
# tinypcm, never through AudioRecord, so RECORD_AUDIO does not matter there.
# And PermissionController lives in an APEX on its LineageOS, out of the
# overlay's reach, so the fallback below would disable it outright — taking
# the "default phone app" dialog the gateway is set up with along with it.
if [ "$(getprop ro.hardware 2>/dev/null)" = "exynos9820" ]; then
    log -t "$TAG" "PermissionController: left alone (Exynos 9820 does not record through AudioFlinger)"
else
    killall com.google.android.permissioncontroller 2>/dev/null
    killall com.android.permissioncontroller 2>/dev/null

    # Verify PermissionController is actually gone
    if pm list packages 2>/dev/null | grep -q permissioncontroller; then
        log -t "$TAG" "WARNING: PermissionController still visible to pm!"
        # Fallback: force-disable it
        pm disable com.android.permissioncontroller 2>/dev/null
        pm disable com.google.android.permissioncontroller 2>/dev/null
    else
        log -t "$TAG" "PermissionController: hidden by Magisk overlay"
    fi
fi

# ── Force-allow RECORD_AUDIO via appops ───────────────
# With PermissionController gone, this setting persists permanently.
# Set both UID-level and package-level modes for maximum compatibility.
appops set --uid "$PKG" RECORD_AUDIO allow 2>/dev/null
appops set "$PKG" RECORD_AUDIO allow 2>/dev/null && \
    log -t "$TAG" "appops RECORD_AUDIO: forced allow (--uid + pkg)" || \
    log -t "$TAG" "appops RECORD_AUDIO: failed to set"

# Verification: wait 5 seconds and confirm the mode stuck.
(
    sleep 5
    MODE=$(appops get "$PKG" RECORD_AUDIO 2>/dev/null)
    log -t "$TAG" "appops RECORD_AUDIO verify: $MODE"
    if echo "$MODE" | grep -qi "foreground\|ignore\|deny"; then
        # Something re-revoked — kill and re-assert
        killall com.google.android.permissioncontroller 2>/dev/null
        killall com.android.permissioncontroller 2>/dev/null
        appops set --uid "$PKG" RECORD_AUDIO allow 2>/dev/null
        appops set "$PKG" RECORD_AUDIO allow 2>/dev/null
        log -t "$TAG" "appops RECORD_AUDIO: re-asserted after revert"
    fi
) &

# ── Auto-start gateway headless on boot (including fresh install) ─
# On a fresh Magisk priv-app install, Android leaves the package in
# FLAG_STOPPED so BOOT_COMPLETED is never delivered to BootReceiver and
# /data/user/0/$PKG/files does not exist until the app runs once.
# Launching MainActivity via root `am start --user 0 --ez boot_launch true`
# clears FLAG_STOPPED, lets the app natively create files/config/logs with
# exact UID:GID and SELinux MCS context, starts GatewayService in TOP state
# (granting PROCESS_CAPABILITY_FOREGROUND_MICROPHONE), and immediately moves
# the Activity to the background so automated config deploy works zero-touch.
autostart_gateway() {
    pm path "$PKG" >/dev/null 2>&1 || return 0

    _files_dir="/data/user/0/$PKG/files"
    _ini="$_files_dir/config/gateway.ini"
    if [ -d "$_files_dir" ] && [ -f "$_ini" ]; then
        _in_sip=0
        _ac=""
        while IFS= read -r _line || [ -n "$_line" ]; do
            _line=$(printf '%s' "$_line" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')
            case "$_line" in
                ''|'#'*|';'*) continue ;;
                '['*)
                    _sec=$(printf '%s' "$_line" | sed 's/[#;].*$//;s/[[:space:]]*$//' | tr '[:upper:]' '[:lower:]')
                    case "$_sec" in
                        '[sip]') _in_sip=1 ;;
                        '['*']') _in_sip=0 ;;
                    esac
                    continue
                    ;;
            esac
            if [ "$_in_sip" = "1" ]; then
                _low=$(printf '%s' "$_line" | tr '[:upper:]' '[:lower:]')
                case "$_low" in
                    autoconnect=*|autoconnect\ *|autoconnect\	*)
                        _ac=$(printf '%s' "${_low#*=}" | sed 's/[#;].*$//;s/^[[:space:]]*//;s/[[:space:]]*$//')
                        break
                        ;;
                esac
            fi
        done < "$_ini"
        case "$_ac" in
            false|0|no|off)
                log -t "$TAG" "Autostart: skipped (autoconnect=$_ac in gateway.ini)"
                return 0
                ;;
        esac
    fi

    if [ -d "$_files_dir" ] && \
       dumpsys activity services "$PKG/.service.GatewayService" 2>/dev/null | grep -q "ServiceRecord{"; then
        log -t "$TAG" "Autostart: GatewayService already running"
        return 0
    fi

    _started=1
    for _i in 1 2 3 4 5; do
        am start --user 0 -n "$PKG/.MainActivity" --ez boot_launch true >/dev/null 2>&1
        sleep 2
        if [ -d "$_files_dir" ] && \
           dumpsys activity services "$PKG/.service.GatewayService" 2>/dev/null | grep -q "ServiceRecord{"; then
            _started=0
            break
        fi
    done

    if [ "$_started" != "0" ]; then
        am start-foreground-service --user 0 -n "$PKG/.service.GatewayService" \
            -a "com.callagent.gateway.START" --ez boot_launch true >/dev/null 2>&1 \
            || am startservice --user 0 -n "$PKG/.service.GatewayService" \
            -a "com.callagent.gateway.START" --ez boot_launch true >/dev/null 2>&1
        sleep 2
        if [ -d "$_files_dir" ] && \
           dumpsys activity services "$PKG/.service.GatewayService" 2>/dev/null | grep -q "ServiceRecord{"; then
            _started=0
        fi
    fi

    # Safety net: if ActivityManager deferred app launch on early boot, ensure
    # files/ and files/config/ exist with the app's exact UID:GID so remote
    # automated config deployment never fails on missing files/.
    if [ ! -d "$_files_dir" ] && [ -d "/data/user/0/$PKG" ]; then
        _uidgid=$(stat -c '%u:%g' "/data/user/0/$PKG" 2>/dev/null)
        if [ -n "$_uidgid" ]; then
            mkdir -p "$_files_dir/config"
            chown -R "$_uidgid" "$_files_dir"
            chmod 0700 "$_files_dir" "$_files_dir/config"
            restorecon -R "$_files_dir" 2>/dev/null || true
            log -t "$TAG" "Autostart: pre-created $_files_dir ($_uidgid)"
        fi
    fi

    if [ "$_started" = "0" ]; then
        log -t "$TAG" "Autostart: GatewayService started (files/ ready)"
    else
        log -t "$TAG" "Autostart: GatewayService start unconfirmed (files_dir=$([ -d "$_files_dir" ] && echo ok || echo missing))"
    fi
    return $_started
}

autostart_gateway

# ── No outgoing SMS rate limit ────────────────────────
# SmsUsageMonitor stops an app that is not the default SMS app after 30
# messages in 30 minutes and asks the user to confirm — a dialog nobody is
# there to answer on a gateway.  It reads these two globals before falling
# back to the framework defaults, so setting them lifts the cap.
settings put global sms_outgoing_check_interval_ms 1000 2>/dev/null && \
    log -t "$TAG" "Outgoing SMS rate limit lifted" || \
    log -t "$TAG" "Could not lift outgoing SMS rate limit"
settings put global sms_outgoing_check_max_count 1000000 2>/dev/null

# ── Keep SMS traffic silent ───────────────────────────
# The gateway forwards messages; it does not need the device to announce them,
# and nobody is looking at this screen.  The default SMS app stays what it is -
# it stores the messages and its copy is a useful independent record - but it
# is not allowed to notify.
#
# The package is asked for, not assumed.  This used to be hardcoded to Google
# Messages, so on a LineageOS build - which ships the AOSP app,
# com.android.messaging - `pm path` failed on the first line and the whole
# function silently did nothing, while the log still said it had run.
#
# Both levers are pulled because which one works depends on the release:
# POST_NOTIFICATIONS is the permission from Android 13 on, and the
# POST_NOTIFICATION appop is what actually gates the shade before that.
MSGS="com.google.android.apps.messaging"
silence_messages() {
    _silenced=1
    _default=$(settings get secure sms_default_application 2>/dev/null | tr -d '\r')
    case "$_default" in null|'') _default="" ;; esac
    for _pkg in $_default com.google.android.apps.messaging com.android.messaging; do
        [ -n "$_pkg" ] || continue
        pm path "$_pkg" >/dev/null 2>&1 || continue
        pm revoke "$_pkg" android.permission.POST_NOTIFICATIONS 2>/dev/null
        appops set --uid "$_pkg" POST_NOTIFICATION ignore 2>/dev/null
        appops set "$_pkg" POST_NOTIFICATION ignore 2>/dev/null
        MSGS="$_pkg"
        _silenced=0
    done
    return $_silenced
}

silence_messages && log -t "$TAG" "Silenced notifications: $MSGS"

# Again once roles have settled.  On a fresh module install or cold boot,
# RoleService may re-evaluate roles (putting POST_NOTIFICATIONS back on the
# SMS app or resetting ROLE_DIALER during package scan), so re-assert both
# and ensure GatewayService is up.
(
    sleep 45
    set_default_dialer
    autostart_gateway
    silence_messages && log -t "$TAG" "Silenced notifications (second pass): $MSGS"
) &
) &

# ── Ensure tinymix is available ────────────────────────
# tinymix is needed to control ABOX/ALSA mixer for incall_music injection.
# /system/bin/tinymix via Magisk overlay can hit SELinux "Permission denied"
# on some devices, so we install to /data/local/tmp/ which has a permissive
# context.  The app prefers /data/local/tmp/ in its discovery order.
# tinymix is bundled once per ABI: the ALSA control ioctls encode the size of
# structs holding `long`, so an ARM64 build and an armeabi-v7a build speak
# different ioctl ABIs and neither works on the other's kernel.
DEVICE_ABI=$(getprop ro.product.cpu.abi 2>/dev/null)
case "$DEVICE_ABI" in
    arm64*|aarch64*) TINYMIX_SRC="$MODDIR/tinymix" ;;
    arm*)            TINYMIX_SRC="$MODDIR/tinymix32" ;;
    *)               TINYMIX_SRC="" ;;
esac
if [ -n "$TINYMIX_SRC" ] && [ -f "$TINYMIX_SRC" ]; then
    cp "$TINYMIX_SRC" /data/local/tmp/tinymix
    chmod 755 /data/local/tmp/tinymix
    chown root:root /data/local/tmp/tinymix
    log -t "$TAG" "tinymix: installed $DEVICE_ABI binary to /data/local/tmp/tinymix"
else
    log -t "$TAG" "tinymix: no bundled build for ABI=$DEVICE_ABI"
fi
TINYMIX_FOUND=false
for TPATH in /data/local/tmp/tinymix /vendor/bin/tinymix /system/bin/tinymix /system/xbin/tinymix; do
    if [ -x "$TPATH" ]; then
        TINYMIX_FOUND=true
        log -t "$TAG" "tinymix: using $TPATH"
        break
    fi
done
if [ "$TINYMIX_FOUND" = "false" ]; then
    log -t "$TAG" "tinymix: NOT FOUND — ABOX mixer controls will not work"
fi

# ── Ensure tinycap is available ───────────────────────
# tinycap is needed to probe ALSA capture PCMs for modem downlink audio.
# Same deployment strategy as tinymix: /data/local/tmp/ for SELinux compat.
# The bundled tinycap is an ARM64 C build with no source in this tree, so on a
# 32-bit device fall back to the ROM's own — LineageOS ships tinyplay/tinycap/
# tinypcminfo on the msm8960 devices, and the app only ever looks for tinycap
# at the /data/local/tmp path.
TINYCAP_SRC=""
case "$DEVICE_ABI" in
    arm64*|aarch64*) [ -f "$MODDIR/tinycap" ] && TINYCAP_SRC="$MODDIR/tinycap" ;;
    *)               [ -x /system/bin/tinycap ] && TINYCAP_SRC=/system/bin/tinycap ;;
esac
if [ -n "$TINYCAP_SRC" ]; then
    cp "$TINYCAP_SRC" /data/local/tmp/tinycap
    chmod 755 /data/local/tmp/tinycap
    chown root:root /data/local/tmp/tinycap
    log -t "$TAG" "tinycap: installed $TINYCAP_SRC to /data/local/tmp/tinycap"
else
    log -t "$TAG" "tinycap: none available for ABI=$DEVICE_ABI — PCM probe will be skipped"
fi

# ── Ensure tinypcm is available ───────────────────────
# tinypcm streams raw PCM between the app and ALSA devices the audio HAL does
# not expose — the Exynos 9820's ABOX call path is reached that way.  One per
# ABI for the same ioctl reason as tinymix.
case "$DEVICE_ABI" in
    arm64*|aarch64*) TINYPCM_SRC="$MODDIR/tinypcm" ;;
    arm*)            TINYPCM_SRC="$MODDIR/tinypcm32" ;;
    *)               TINYPCM_SRC="" ;;
esac
if [ -n "$TINYPCM_SRC" ] && [ -f "$TINYPCM_SRC" ]; then
    cp "$TINYPCM_SRC" /data/local/tmp/tinypcm
    chmod 755 /data/local/tmp/tinypcm
    chown root:root /data/local/tmp/tinypcm
    log -t "$TAG" "tinypcm: installed $DEVICE_ABI binary to /data/local/tmp/tinypcm"
else
    log -t "$TAG" "tinypcm: no bundled build for ABI=$DEVICE_ABI"
fi

# ── ABOX DMA positions (Exynos 9820) ──────────────────
# The ABOX firmware reports no period positions for the DMAs the gateway's
# call path uses (RDMA8 into the uplink, WDMA5/6 out of it), so a PCM on them
# never moves.  abox_pos.ko reads the positions off the DMA status registers
# and reports them in the firmware's place.  Built against the LineageOS S10e
# kernel; it checks the vendor driver's layout at load and refuses a kernel it
# does not match, so loading it is safe — the app falls back to the HAL then.
# Loaded here so a refusal shows in the boot log, and again by the app if a
# reboot was skipped.
# ro.hardware, not ro.board.platform: LineageOS sets the latter to
# "universal9820" on the S10e.
if [ "$(getprop ro.hardware 2>/dev/null)" = "exynos9820" ] && [ -f "$MODDIR/abox_pos.ko" ]; then
    cp "$MODDIR/abox_pos.ko" /data/local/tmp/abox_pos.ko
    chmod 644 /data/local/tmp/abox_pos.ko
    if [ -d /sys/module/abox_pos ]; then
        log -t "$TAG" "abox_pos: already loaded"
    elif OUT=$(insmod /data/local/tmp/abox_pos.ko rdma=0x100 wdma=0x60 2>&1); then
        log -t "$TAG" "abox_pos: loaded"
    else
        log -t "$TAG" "abox_pos: NOT loaded ($OUT; dmesg has the reason) — no gateway audio path"
    fi
fi

# ── Log ALSA card info for diagnostics ────────────────
ALSA_CARDS=$(cat /proc/asound/cards 2>/dev/null)
if [ -n "$ALSA_CARDS" ]; then
    log -t "$TAG" "ALSA cards: $ALSA_CARDS"
fi

# ── Log privileged permission status ──────────────────
PERM_DUMP=$(dumpsys package "$PKG" 2>/dev/null)
for PERM in CAPTURE_AUDIO_OUTPUT MODIFY_PHONE_STATE READ_PRIVILEGED_PHONE_STATE CALL_PRIVILEGED; do
    if echo "$PERM_DUMP" | grep -q "$PERM.*granted=true"; then
        log -t "$TAG" "$PERM: GRANTED"
    else
        log -t "$TAG" "$PERM: NOT GRANTED — check priv-app install, reboot may be needed"
    fi
done

# Log install location for debugging
log -t "$TAG" "APK path: $APK_PATH"
log -t "$TAG" "Priv-app: $(ls -la $PRIV_APK 2>/dev/null || echo 'missing')"
