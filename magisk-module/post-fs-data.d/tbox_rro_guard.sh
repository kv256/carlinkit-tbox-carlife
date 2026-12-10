#!/system/bin/sh
# Global out-of-module guard installed to /data/adb/post-fs-data.d/tbox_rro_guard.sh.
# Runs on every boot (even if tbox_carlife/disable exists) before zygote starts, preventing
# Android 9 AssetManager.loadStaticRuntimeOverlays() bootloops from stale overlays.list entries.

OVL_LIST=/data/resource-cache/overlays.list
MOD_DIR=/data/adb/modules/tbox_carlife

# Remove any legacy root-owned stamp inside system-owned /data/resource-cache
[ -e /data/resource-cache/.tbox_ovl.sha ] && rm -f /data/resource-cache/.tbox_ovl.sha 2>/dev/null

# Boot-completion marker for tbox_vd_input.sh's one-shot re-enable: .boot_pending is cleared at
# boot_completed, so finding it here means the previous boot never finished (bootloop, or power
# cut during boot). Only then may a "disable" file be undone; a disable the user sets from the
# Magisk app happens on a boot that completed and is left alone.
BOOT_STATE=/cache/carlife
SLOG=$BOOT_STATE/logs/service.log
MOD_DISABLE=$MOD_DIR/disable
REENABLE_STAMP=$BOOT_STATE/.reenable_tried
MAGISK=/data/adb/magisk/magisk
mkdir -p "$BOOT_STATE/logs" 2>/dev/null

# Prevent false Magisk Safe Mode on car ignition power dips (UVLO / SMPL / cold KPD power-on).
# Magisk 31+ increments settings.bootloop on every post-fs-data and triggers Safe Mode when
# bootloop > 1 (2 consecutive incomplete boots). On a battery-less car box, ignition cranking
# routinely cuts USB power ~8-9 s into boot (PMIC Power-off: UVLO / Power-on: SMPL or KPD),
# which would otherwise disable all modules and skip service.d (black viewport + muted BT!).
# Only reset bootloop on hardware power loss (never on PS_HOLD software reboots / crash loops).
if [ -x "$MAGISK" ]; then
    _pmic=$(dmesg 2>/dev/null | grep -E "PMIC@SID0.*Power-(on|off) reason")
    if echo "$_pmic" | grep -qE "UVLO|SMPL|Triggered from KPD" && ! echo "$_pmic" | grep -q "PS_HOLD"; then
        "$MAGISK" --sqlite "UPDATE settings SET value=0 WHERE key='bootloop';" >/dev/null 2>&1 || true
    fi
fi

BOOT_FAILED=0
if [ -f "$BOOT_STATE/.boot_pending" ]; then
    BOOT_FAILED=1
    : > "$BOOT_STATE/.boot_failed" 2>/dev/null
fi
: > "$BOOT_STATE/.boot_pending" 2>/dev/null

# Bounded one-shot same-boot recovery: if Safe Mode or an incomplete boot created tbox_carlife/disable,
# undo it HERE (before Magisk mounts modules!) so the very next boot recovers CarLife + BT unmute
# immediately instead of losing an entire second drive. User-initiated disables happen on a completed
# boot (no .boot_pending) and are left untouched.
if [ -f "$MOD_DISABLE" ] && [ "$BOOT_FAILED" = "1" ] && [ ! -f "$REENABLE_STAMP" ]; then
    _carlife=$("$MAGISK" resetprop -p persist.tbox.carlife 2>/dev/null)
    if [ "$_carlife" = "1" ]; then
        rm -f "$OVL_LIST" /data/resource-cache/vendor@overlay@*@idmap /data/resource-cache/.tbox_ovl.sha "$BOOT_STATE/.tbox_ovl.sha" 2>/dev/null
        rm -f "$MOD_DISABLE" 2>/dev/null
        : > "$REENABLE_STAMP" 2>/dev/null
        echo "$(date '+%m-%d %H:%M:%S' 2>/dev/null) MODULE_REENABLED in post-fs-data after incomplete boot (one-shot)" >> "$SLOG" 2>/dev/null
    fi
fi

[ -f "$OVL_LIST" ] || exit 0

MOD_ACTIVE=0
if [ -d "$MOD_DIR" ] && [ ! -e "$MOD_DIR/disable" ] && [ ! -e "$MOD_DIR/remove" ]; then
    MOD_ACTIVE=1
fi

STALE=0
while IFS= read -r line; do
    set -- $line
    apk=$1
    [ -n "$apk" ] || continue
    case "$apk" in
        *TboxNoNavBarOverlay.apk)
            if [ "$MOD_ACTIVE" != "1" ] || [ ! -f "$MOD_DIR/system$apk" ]; then
                STALE=1
                break
            fi
            ;;
    esac
    if [ -f "$apk" ]; then
        continue
    fi
    if [ "$MOD_ACTIVE" = "1" ] && [ -f "$MOD_DIR/system$apk" ]; then
        continue
    fi
    STALE=1
    break
done < "$OVL_LIST"

if [ "$STALE" = "1" ]; then
    rm -f "$OVL_LIST" /data/resource-cache/vendor@overlay@*@idmap /data/resource-cache/.tbox_ovl.sha 2>/dev/null
fi

exit 0
