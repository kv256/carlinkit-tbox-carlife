#!/system/bin/sh
# Single-owner native CarLife USB AOA supervisor for CPC200-Tbox (msm8953 / Android 9)
#
# Boot-time USB identity (why it matters): the Venza head unit's CarLife only auto-starts
# from a one-shot scan when it boots (ConnectService.handleBootReconnect); a device that
# appears later is ignored until the user opens CarLife. A phone is enumerated instantly,
# so the box must look like that phone as early as possible:
#   - Stock init would bind the Qualcomm debug composite (diag,serial_cdev,rmnet,dpl,adb)
#     at ~10 s (init.msm.usb.configfs.rc, requires sys.usb.configfs=1). We claim USB
#     (sys.usb.configfs=2) as soon as init has created the gadget functions (~9.2 s) and
#     keep it claimed, so that composite never appears in CarLife mode.
#   - The CarLife MTP identity (18d1:4ee1, ro.serialno) is published immediately and stays
#     up; MdMain starts in parallel instead of gating the USB identity.
# USB ADB mode and CarPlay mode never run this script (sd-reverse.sh branches earlier).
umask 077
PATH=/system/bin:/system/xbin:/vendor/bin
export PATH

# First thing, before any (slow, boot-contended) setup: disarm the stock configfs=1 triggers.
# init.msm.usb.configfs.rc binds the debug composite <1 s after the gadget functions exist.
setprop sys.usb.configfs 2
setprop sys.usb.config carlife

BASE=/data/adb/carlife
JAR=$BASE/carlife-md-api28.jar
RUN=/cache/carlife
LOGS=$RUN/logs
G=/config/usb_gadget/g1
UDC=7000000.dwc3
UDC_STATE=/sys/class/udc/$UDC/state
BUSYBOX=/data/adb/magisk/busybox
CARLIFE_VID=0x18d1
GUARD_UNTIL_UPTIME=120          # keep re-asserting USB ownership during boot (seconds)
AOA_WAIT_MD_MS=4000             # HU retries accessory re-enumeration 10 x 500 ms after START

mkdir -p "$RUN" "$LOGS"
chmod 700 "$RUN" "$LOGS"

LOGF=$LOGS/daemon.log
# Shell builtins only on hot paths: every fork is slow while Android is booting.
uptime_s() { read _up _idle < /proc/uptime; echo "$_up"; }
LOG_LINES=0
log() {
    LOG_LINES=$((LOG_LINES + 1))
    if [ $((LOG_LINES % 64)) -eq 0 ] && [ "$(stat -c %s "$LOGF" 2>/dev/null || echo 0)" -gt 262144 ]; then
        mv "$LOGF" "$LOGS/daemon.1.log" 2>/dev/null || true
    fi
    read _up _idle < /proc/uptime
    if [ "${_up%%.*}" -lt 60 ]; then
        printf 'boot up=%s %s\n' "$_up" "$*" >> "$LOGF"
    else
        printf '%s up=%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null)" "$_up" "$*" >> "$LOGF"
    fi
}

set_phase() {
    printf 'phase=%s\nupdated=%s\n' "$1" "$(uptime_s)" > "$RUN/status.tmp"
    chmod 600 "$RUN/status.tmp"
    mv "$RUN/status.tmp" "$RUN/status"
    log "PHASE=$1 ${2-}"
}

MD_PID=""
OBS_PID=""
KMSG_PID=""
GUARD_PID=""
BTW_PID=""
BALL_STARTED=0

stop_pid() {
    p=$1
    [ -n "$p" ] || return 0
    if [ -d "/proc/$p" ]; then
        kill -TERM "$p" 2>/dev/null || true
        i=0
        while [ -d "/proc/$p" ] && [ "$i" -lt 12 ]; do
            sleep 0.25
            i=$((i + 1))
        done
        if [ -d "/proc/$p" ]; then
            kill -KILL "$p" 2>/dev/null || true
            sleep 0.2
        fi
        wait "$p" 2>/dev/null || true
    fi
}

cleanup_all() {
    log "CLEANUP_ALL"
    unshield_strings
    stop_pid "$GUARD_PID"; GUARD_PID=""
    stop_observer
    stop_pid "$BTW_PID"; BTW_PID=""
    stop_pid "$MD_PID"; MD_PID=""
}
trap 'cleanup_all; exit 0' TERM INT

# Remove any /dev/null bind shields placed on g1/strings/0x409/* by post-fs-data.sh.
unshield_strings() {
    [ -x "$BUSYBOX" ] || return 0
    for s in serialnumber manufacturer product; do
        "$BUSYBOX" umount "$G/strings/0x409/$s" 2>/dev/null || true
    done
}

claim_usb_props() {
    setprop sys.usb.configfs 2
    # not "none": "sys.usb.config=none && sys.usb.configfs=1" unbinds the gadget if init flips
    # configfs back to 1 during boot; "carlife" matches no trigger
    setprop sys.usb.config carlife
    setprop sys.usb.state carlife
}

init_usb_hw() {
    # Ensure USB port is in peripheral mode (same GPIO38 + ssusb/mode as stock)
    if [ ! -d /sys/class/gpio/gpio38 ]; then
        echo 38 > /sys/class/gpio/export 2>/dev/null || true
        sleep 0.05
    fi
    echo out > /sys/class/gpio/gpio38/direction 2>/dev/null || true
    echo 1 > /sys/class/gpio/gpio38/value 2>/dev/null || true
    echo peripheral > /sys/devices/platform/soc/7000000.ssusb/mode 2>/dev/null || true

    # Wait for configfs gadget g1 + functions (created by init.qcom.usb.rc "on boot") and the UDC.
    # Poll fast: the stock debug composite binds <1 s after the functions appear.
    w=0
    while [ ! -d "$G/functions/mtp.gs0" ] || [ ! -d "$G/functions/accessory.gs2" ] || [ ! -e "$UDC_STATE" ]; do
        sleep 0.05
        w=$((w + 1))
        if [ $((w % 400)) -eq 0 ]; then
            log "WARN waiting for configfs gadget/UDC ($w)"
        fi
    done
    # Take exclusive control from stock init.usb.configfs.rc / init.msm.usb.configfs.rc (configfs=1 triggers)
    claim_usb_props
    : > "$RUN/usb.daemon"   # post-fs-data.sh keeper stops touching the gadget
    unshield_strings
    log "USB_CLAIMED configfs=$(getprop sys.usb.configfs) udc_state=$(cat "$UDC_STATE" 2>/dev/null)"
}

# Boot-time guard: init's "on boot" may flip sys.usb.configfs back to 1 after we claimed it,
# which would let the stock debug composite bind once adbd sets sys.usb.ffs.ready=1.
start_guard() {
    (
        while read _gup _gidle < /proc/uptime && [ "${_gup%%.*}" -lt "$GUARD_UNTIL_UPTIME" ]; do
            cfs=$(getprop sys.usb.configfs)
            if [ "$cfs" != "2" ]; then
                claim_usb_props
                log "USB_GUARD_REASSERT configfs_was=$cfs usb_config=$(getprop sys.usb.config)"
            fi
            sleep 0.1
        done
    ) &
    GUARD_PID=$!
}

clear_gadget() {
    echo "" > "$G/UDC" 2>/dev/null || true
    for cfg in b.1 b.2 b.3 b.4; do
        if [ -d "$G/configs/$cfg" ]; then
            for f in "$G/configs/$cfg"/f*; do
                [ -L "$f" ] && rm -f "$f" 2>/dev/null || true
            done
        fi
    done
}

publish_mtp() {
    claim_usb_props
    unshield_strings
    serial=$(getprop ro.serialno 2>/dev/null)
    [ -n "$serial" ] || serial="12345678"
    # Gadget already published by post-fs-data.sh at ~6.5 s: keep it bound (a rebind would make the
    # head unit see a disconnect right around its boot-time scan); only re-assert the strings.
    if [ "$(cat "$G/idVendor" 2>/dev/null)" = "0x18d1" ] && [ "$(cat "$G/idProduct" 2>/dev/null)" = "0x4ee1" ] &&
       [ "$(basename "$(readlink "$G/configs/b.1/f1" 2>/dev/null)")" = "mtp.gs0" ] && [ -n "$(cat "$G/UDC" 2>/dev/null)" ]; then
        printf '%s' "$serial" > "$G/strings/0x409/serialnumber"
        printf 'CarLife' > "$G/strings/0x409/manufacturer"
        printf 'AndroidBox' > "$G/strings/0x409/product"
        set_phase USB_DISCOVERY "vid=18d1 pid=4ee1 fn=mtp.gs0 serial=$serial kept=early_gadget"
        return 0
    fi
    clear_gadget
    echo 0x18d1 > "$G/idVendor"
    echo 0x4ee1 > "$G/idProduct"
    echo 0x1001 > "$G/bcdDevice"
    echo 0x00 > "$G/bDeviceClass"
    echo 0x00 > "$G/bDeviceSubClass"
    echo 0x00 > "$G/bDeviceProtocol"
    printf '%s' "$serial" > "$G/strings/0x409/serialnumber"
    printf 'CarLife' > "$G/strings/0x409/manufacturer"
    printf 'AndroidBox' > "$G/strings/0x409/product"
    echo 0xc0 > "$G/configs/b.1/bmAttributes"
    printf 'mtp' > "$G/configs/b.1/strings/0x409/configuration"
    ln -s "$G/functions/mtp.gs0" "$G/configs/b.1/f1"
    echo "$UDC" > "$G/UDC"
    set_phase USB_DISCOVERY "vid=18d1 pid=4ee1 fn=mtp.gs0 serial=$serial"
}

switch_to_accessory() {
    clear_gadget
    echo 0x18d1 > "$G/idVendor"
    echo 0x2d00 > "$G/idProduct"
    echo 0xc0 > "$G/configs/b.1/bmAttributes"
    printf 'accessory' > "$G/configs/b.1/strings/0x409/configuration"
    ln -s "$G/functions/accessory.gs2" "$G/configs/b.1/f1"
    echo "$UDC" > "$G/UDC"
    set_phase ACCESSORY_CONNECTED "vid=18d1 pid=2d00 fn=accessory.gs2"
}

start_md() {
    stop_pid "$MD_PID"; MD_PID=""
    rm -f "$RUN/md.boot-state" "$RUN"/.md.boot-state.*
    MD_NONCE=$(tr -d '-' < /proc/sys/kernel/random/uuid)
    : > "$LOGS/md.stderr"
    chmod 600 "$LOGS/md.stderr"
    video_fps=$(getprop persist.tbox.carlife.fps 2>/dev/null)
    case "$video_fps" in
        15|30|60)
            settings put global carlife_video_config "v1:auto:$video_fps" >/dev/null 2>&1 || true
            ;;
        *)
            video_fps=30
            ;;
    esac
    CLASSPATH="$JAR" /system/bin/app_process /system/bin org.carlife.hulab.MdMain \
        --transport native-usb \
        --seconds 0 \
        --display-width 0 \
        --display-height 0 \
        --source-display 0 \
        --video-source mediacodec \
        --video-path egl \
        --encoder OMX.qcom.video.encoder.avc \
        --csd-source buffer \
        --video-mode auto \
        --video-fps "$video_fps" \
        --audio-source split \
        --native-services on \
        --touch-profile recognized \
        --log-dir "$LOGS" \
        --boot-native true \
        --boot-state-file "$RUN/md.boot-state" \
        --boot-nonce "$MD_NONCE" \
        > /dev/null 2>> "$LOGS/md.stderr" &
    MD_PID=$!
    MD_READY_LOGGED=0
    MD_CMD_LOGGED=0
    log "MD_STARTED pid=$MD_PID fps=$video_fps nonce=$MD_NONCE"
}

md_flag() {
    [ -f "$RUN/md.boot-state" ] && grep -q "^$1=true$" "$RUN/md.boot-state"
}

# Non-blocking progress notes so the boot timeline shows when MdMain became usable.
note_md_progress() {
    if [ "$MD_CMD_LOGGED" = "0" ] && md_flag command_ready; then
        MD_CMD_LOGGED=1
        log "MD_COMMAND_READY pid=$MD_PID"
    fi
    if [ "$MD_READY_LOGGED" = "0" ] && md_flag media_ready; then
        MD_READY_LOGGED=1
        log "MD_MEDIA_READY pid=$MD_PID"
    fi
}

BUSYBOX=/data/adb/magisk/busybox

# AOA ACCESSORY=START watcher. Native busybox uevent listens within milliseconds (the Java
# UEventWatch needs ~1.5 s of app_process start-up at boot); Java stays as the fallback.
start_observer() {
    stop_observer
    rm -f "$RUN/aoa.marker" "$RUN/.aoa.marker.tmp"
    : > "$LOGS/uevents.log"
    : > "$LOGS/uevents.err"
    chmod 600 "$LOGS/uevents.log" "$LOGS/uevents.err"
    if [ -x "$BUSYBOX" ] && "$BUSYBOX" --list 2>/dev/null | grep -qx uevent; then
        AOA_MARKER="$RUN/aoa.marker" "$BUSYBOX" uevent /system/bin/sh -c '
            [ "$ACCESSORY" = "START" ] || exit 0
            printf "UEVENT uptime_s=%s DEVPATH=%s ACCESSORY=%s SEQNUM=%s\n" "$(cut -d" " -f1 /proc/uptime)" "$DEVPATH" "$ACCESSORY" "$SEQNUM" > "$AOA_MARKER.tmp"
            mv "$AOA_MARKER.tmp" "$AOA_MARKER"
        ' > "$LOGS/uevents.log" 2> "$LOGS/uevents.err" &
        OBS_PID=$!
        OBS_KIND=busybox
    else
        CLASSPATH="$JAR" /system/bin/app_process /system/bin org.carlife.hulab.UEventWatch \
            "$RUN/aoa.marker" 0 > "$LOGS/uevents.log" 2> "$LOGS/uevents.err" &
        OBS_PID=$!
        OBS_KIND=java
    fi
    start_kmsg_watch
}

# AOA START from the kernel log. On this kernel ACCESSORY=START is raised by deferred work that
# re-reads the USB state; the head unit resets the bus 10-16 ms after START, so when the work
# runs late (busy CPU at boot) it only sees "disconnected" and the uevent is never sent. Car
# boot log: all 10 HU boot-reconnect attempts (13.2-19.7 s) were lost this way. The setup
# request itself is printed synchronously ("40.35 v0000 i0000 l0" / "mtp_ctrlrequest:1421"),
# and /dev/kmsg keeps records until read, so this watcher cannot miss it.
# A tag written to the kernel log marks where new records start (kmsg is read from the oldest).
start_kmsg_watch() {
    stop_pid "$KMSG_PID"; KMSG_PID=""
    [ -x "$BUSYBOX" ] && [ -r /dev/kmsg ] || return 0
    # busybox awk cannot read /dev/kmsg itself (EINVAL); cat reads one record per read().
    # A FIFO (not a pipe) so both processes are known and killed on stop.
    fifo="$RUN/kmsg.fifo"
    rm -f "$fifo"
    mkfifo -m 600 "$fifo" 2>/dev/null || return 0
    # The first watcher of a boot also takes START requests logged before it started: the gadget is
    # up from ~6.5 s (post-fs-data.sh), so the HU may send AOA before this daemon runs (~9.3 s).
    # /dev/kmsg only holds this boot's records.
    kmsg_from_boot=0
    read _ku _ki < /proc/uptime
    if [ -z "$KMSG_BOOT_DONE" ] && [ "${_ku%%.*}" -lt 60 ]; then kmsg_from_boot=1; fi
    KMSG_BOOT_DONE=1
    (
        c=""; k=""
        trap 'kill $c $k 2>/dev/null; exit 0' TERM INT
        while :; do
            read _ku _ki < /proc/uptime
            tag="carlife-aoa-watch pid=$$ up=$_ku"
            echo "$tag" > /dev/kmsg 2>/dev/null
            "$BUSYBOX" awk -v tag="$tag" -v armed="$kmsg_from_boot" -v marker="$RUN/aoa.marker" '
                !armed { if (index($0, tag)) armed = 1; next }
                /40\.35 v[0-9a-f]+ i[0-9a-f]+ l[0-9]/ || index($0, "mtp_ctrlrequest:1421") {
                    split($0, h, ";"); split(h[1], f, ",")
                    tmp = marker ".kmsg.tmp"
                    printf "KMSG uptime_s=%.3f AOA_START_REQUEST\n", f[3] / 1000000 > tmp
                    close(tmp)
                    system("mv " tmp " " marker)
                }' < "$fifo" &
            c=$!
            cat /dev/kmsg > "$fifo" &
            k=$!
            wait "$c"
            # awk ends when cat hits a read error (EPIPE after ring-buffer overrun): reopen, fresh tag
            kill $k 2>/dev/null; wait "$k" 2>/dev/null
            c=""; k=""
            kmsg_from_boot=0
            sleep 0.2
        done
    ) &
    KMSG_PID=$!
}

stop_observer() {
    stop_pid "$OBS_PID"; OBS_PID=""
    stop_pid "$KMSG_PID"; KMSG_PID=""
}

wait_observer_ready() {
    i=0
    while [ "$i" -lt 100 ]; do
        if [ ! -d "/proc/$OBS_PID" ]; then
            log "OBSERVER_DIED_EARLY pid=$OBS_PID"
            return 1
        fi
        if [ "$OBS_KIND" = "busybox" ] && [ "$i" -ge 1 ]; then
            # netlink socket is bound before busybox enters its receive loop
            log "OBSERVER_READY kind=busybox pid=$OBS_PID kmsg_pid=${KMSG_PID:-none}"
            return 0
        fi
        if grep -q '^READY ' "$LOGS/uevents.log" 2>/dev/null; then
            log "OBSERVER_READY kind=java pid=$OBS_PID kmsg_pid=${KMSG_PID:-none}"
            return 0
        fi
        sleep 0.05
        i=$((i + 1))
    done
    log "OBSERVER_READY_TIMEOUT"
    return 1
}

sync_bt_a2dp_priority() {
    m=$(getprop persist.tbox.carlife.audio.media 2>/dev/null)
    n=$(getprop persist.tbox.carlife.audio.navi 2>/dev/null)
    if [ "$m" = "bt" ] || [ "$n" = "bt" ]; then
        return 0
    fi
    # Keep QCOM-BTD HFP intact while preventing Venza A2DP 6-second reconnect loops when media+navi use USB.
    for kv in $(settings list global 2>/dev/null | grep '^bluetooth_a2dp_sink_priority_'); do
        k=${kv%%=*}
        v=${kv#*=}
        if [ -n "$k" ] && [ "$v" != "0" ]; then
            settings put global "$k" 0 >/dev/null 2>&1 || true
            log "BT_A2DP_PRIORITY_ZEROED key=$k prev=$v"
        fi
    done
}

# settings(1) needs system_server; run it once boot completes without blocking USB bring-up.
sync_bt_a2dp_priority_when_booted() {
    (
        i=0
        while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 1200 ]; do
            sleep 0.25
            i=$((i + 1))
        done
        sync_bt_a2dp_priority
    ) &
}

# ---------------------------------------------------------------------------------------------
# Phone <-> box Bluetooth profiles. sdsdk816 is the goc Bluetooth stack (own chip on /dev/ttyHS0,
# shown to phones as "AutoKit-TBox") and always reconnects the last phone with calls + music,
# which takes the phone's hands-free link away from the head unit. persist.tbox.carlife.bt.phone:
#   all   (default) calls + music, as stock
#   media music only, so the phone's calls stay on the head unit's own Bluetooth (an iPhone has
#         no per-device profile switch; the head unit is set to connect calls only)
# Commands are the documented AT# set of /system/config.ini, written to sdsdk816's command pty
# (com.carsyso.bluetooth owns its reading side, so this only writes):
#   SE  disconnect the phone (there is no calls-only disconnect: it drops everything)
#   DCn connect music only     SCn add calls to an existing link     CC<addr> calls + music
#   (n = 1-based record in /data/goc/bt_conf.ini; DC1 = addr0 verified on iPhone)
# State is read from sdsdk816's own logcat lines; nothing is done while a call is up (MG4/5/6).
PROP_BT_PHONE=persist.tbox.carlife.bt.phone
GOC_TTY=/dev/goc_serial
GOC_CONF=/data/goc/bt_conf.ini
# Current HFP state (MG value) for MdMain's HU phone keys (GocPhone.java): answer/reject/end.
HFP_STATE_FILE=$RUN/bt.hfp
# Bluetooth music state for MdMain (GocMusic.java): "<MU> <previous MU> <uptime s of the change>
# <number of play starts>", MU 1 not connected, 3 connected, 4 playing. The phone's own report
# (send_ind::MU / MA / MB, from its AVRCP play status) is not enough: YouTube on an iPhone reports
# "paused" while it keeps playing (ads, lost Now Playing info), so a phone that is streaming A2DP
# counts as playing too. sdsdk816 logs its H5 UART receive rate every second: an SBC stream is
# ~28 KB/s, control traffic a few bytes, and the phone suspends the stream ~3 s after a real pause.
MUSIC_STATE_FILE=$RUN/bt.music
BT_RX_STREAM=15000      # UART bytes/s that only an A2DP stream reaches (SCO voice is ~8 KB/s)
BT_OUT_OK=100000        # sdsdk816 "a2dp 5s" PCM bytes/s when it plays the stream (44.1 kHz: 176400)

goc_cmd() { printf 'AT#%s\r\n' "$1" > "$GOC_TTY" 2>/dev/null; }

goc_index() {
    grep -i -m 1 "^addr[0-9]*=$1\$" "$GOC_CONF" 2>/dev/null | sed 's/^addr\([0-9]*\)=.*/\1/' |
        while read -r n; do echo $((n + 1)); done
}

goc_last_addr() { sed -n '/^\[LASTDEV\]/,/^\[/s/^addr=//p' "$GOC_CONF" 2>/dev/null | head -n 1; }

bt_phone_mode() { [ "$(getprop "$PROP_BT_PHONE" 2>/dev/null)" = "media" ] && echo media || echo all; }

# Snapshot of sdsdk816's threads (tid:name:state:wchan:syscall) while the phone streams but no
# audio comes out, to find where its player thread waits.
bt_stall_dump() {
    for _n in 1 2; do
        _s=""
        for _p in $(pidof sdsdk816); do
            for _t in /proc/$_p/task/*; do
                _c=$(cat "$_t/comm" 2>/dev/null)
                _st=$(cut -d' ' -f3 "$_t/stat" 2>/dev/null)
                _w=$(cat "$_t/wchan" 2>/dev/null)
                _sc=$(cut -d' ' -f1 "$_t/syscall" 2>/dev/null)
                _s="$_s ${_t##*/}:$_c:$_st:$_w:$_sc"
            done
        done
        log "BT_A2DP_STALL_THREADS #$_n$_s"
        [ "$_n" = 2 ] || sleep 1
    done
}

start_bt_profile_watch() {
    stop_pid "$BTW_PID"; BTW_PID=""
    fifo="$RUN/btwatch.fifo"
    rm -f "$fifo" "$HFP_STATE_FILE" "$MUSIC_STATE_FILE"   # /cache survives reboots: no stale state
    mkfifo -m 600 "$fifo" 2>/dev/null || return 0
    (
        k=""
        trap '[ -n "$k" ] && kill $k 2>/dev/null; exit 0' TERM INT
        read _bu _bi < /proc/uptime
        tag="carlife-btwatch pid=$$ up=$_bu"
        logcat -v brief -s sd:D carlife-btwatch:I > "$fifo" 2>/dev/null &
        k=$!
        # logcat replays its buffer first; this line marks where live events start
        /system/bin/log -t carlife-btwatch "$tag"
        armed=0 hfst=1 av=0 addr="" mode="" checked=-10 tries=0 tries_since=0 unmute_at=-10 unmute_log=-100 hf_pub=""
        mu=1 mu_prev=1 mu_pub="" mu_starts=0
        # avrcp_media: 1 only when AVRCP confirms real media playback (pure AVRCP send_ind::MB
        # without av status:5, advancing Song Total | Pos, or the 1 s AVRCP playback timer);
        # stays 0 on raw AVDTP-only audio like phone notification chimes.
        avrcp_media=0 avrcp_pub="" media_starts=0 avrcp_pos=-1 mb_pending=0 mb_at=-100
        _cr=$(printf '\r')
        # rep: the phone's reported state; stream: it is sending A2DP audio (rx_n seconds in a row
        # at stream rate, the last at uptime rx_at); out_at: last time sdsdk816 played it
        rep=1 stream=0 stream_was=0 rx_n=0 rx_at=-100 rx_last=0 tx_last=0 out_at=0 stall_at=0 arming=0
        pause_cmd_at=-100 player_start_at=-100
        dip_hi_tx=0 heal_at=-200 heal_tries=0 bt_reniced_pid=""
        while IFS= read -r line; do
            want_unmute=0
            read _bu _bi < /proc/uptime
            now=${_bu%%.*}
            # Resolve deferred send_ind::MB: AVDTP START immediately logs "av status:5" on the
            # same thread; pure AVRCP PLAYING logs no "av status:5".
            # Require actual A2DP UART audio (rx_at within 3s) so AVRCP echoes while the phone
            # streams over AirPlay/AirPods/speaker (uart recv ~70 B/s) never count as BT media.
            if [ "$mb_pending" = 1 ]; then
                case "$line" in
                    *"av status:5"*) mb_pending=0 ;;
                    *"uart recv: "*|*"uart send: "*|*"[command:]"*|*"ON_MUSIC_UNMUTE"*|*"send_ind::OK"*)
                        [ $((now - mb_at)) -ge 1 ] && { mb_pending=0; [ "$rep" = 4 ] && [ $((now - rx_at)) -le 3 ] && avrcp_media=1; } ;;
                    *)
                        _msg=${line#*: }
                        _msg=${_msg%"$_cr"}
                        if [ -n "$_msg" ]; then
                            mb_pending=0
                            [ "$rep" = 4 ] && [ $((now - rx_at)) -le 3 ] && avrcp_media=1
                        fi ;;
                esac
            fi
            case "$line" in
                # replayed history ends here: its last music state is not a fresh change
                # (and may lack it altogether): ask for the A2DP state, answered with send_ind::MU
                *"$tag"*) armed=1; arming=1; rx_n=0; dip_hi_tx=0; pause_cmd_at=-100; mb_pending=0; goc_cmd MV ;;
                *"send_ind::MX0"*) a=${line#*send_ind::MX0}; addr=$(echo "$a" | cut -c1-12) ;;
                *"hf connectted addr:["*) a=${line#*addr:[}; addr=$(echo "${a%%]*}" | tr -d ':') ;;
                *"send_ind::MG"*) a=${line#*send_ind::MG}; hfst=${a%%[!0-9]*} ;;
                *"send_ind::IA"*) hfst=1 ;;
                *"avrcp connected"*|*"a2dp_set_configuration: codec sbc"*) av=1 ;;
                *"send_ind::MU"*)
                    a=${line#*send_ind::MU}; a=${a%%[!0-9]*}
                    if [ -n "$a" ]; then
                        rep=$a
                        if [ "$rep" = 4 ]; then
                            pause_cmd_at=-100
                        else
                            avrcp_media=0; avrcp_pos=-1; mb_pending=0
                        fi
                    fi ;;
                # IND_MUSIC_PLAYING / IND_MUSIC_STOPPED, sometimes sent without an MU line
                *"send_ind::MA"*|*"send_ind::MB"*)
                    a=${line#*send_ind::M}; r=${a#?}
                    case "$r" in
                        [A-Za-z0-9]*) ;;
                        *)
                            if [ "${a%"$r"}" = B ]; then
                                rep=4; pause_cmd_at=-100; mb_pending=1; mb_at=$now
                            else
                                rep=3; avrcp_media=0; avrcp_pos=-1; mb_pending=0
                            fi ;;
                    esac ;;
                # sdsdk816 only arms the 1 s AVRCP time-polling timer on AVRCP play_status == PLAYING (1);
                # ignore stale ticks/responses during the 2 s round-trip after ON_PAUSE_MUSIC, and require
                # actual BT A2DP UART audio (rx_at within 3s) so AirPlay/AirPods AVRCP echoes never trigger.
                *"get avrcp player time pen second"*)
                    [ $((now - pause_cmd_at)) -gt 2 ] && [ $((now - rx_at)) -le 3 ] && { avrcp_media=1; mb_pending=0; } ;;
                *"Song Total | Pos: "*)
                    a=${line#*Pos: }
                    _tot=${a%% |*}
                    _pos=${a#*| }; _pos=${_pos%% *}
                    case "$_tot$_pos" in ''|*[!0-9]*) _tot=0; _pos=0 ;; esac
                    if [ "$rep" = 4 ] && [ "$_tot" -gt 0 ] && [ $((now - pause_cmd_at)) -gt 2 ] && [ $((now - rx_at)) -le 3 ]; then
                        [ "$avrcp_pos" -ge 0 ] && [ "$_pos" -gt "$avrcp_pos" ] && { avrcp_media=1; mb_pending=0; }
                        avrcp_pos=$_pos
                    fi ;;
                *"ON_PAUSE_MUSIC"*) pause_cmd_at=$now; rx_n=0; avrcp_media=0; avrcp_pos=-1; mb_pending=0 ;;
                *"audio_pause a2dp"*|*"a2dp_player_stop(): succ"*|*"avrcp disconnect"*) rx_n=0; dip_hi_tx=0; avrcp_media=0; avrcp_pos=-1; mb_pending=0 ;;
                *"gap connect event: 0"*) hfst=1; av=0; rep=1; rx_n=0; dip_hi_tx=0; pause_cmd_at=-100; avrcp_media=0; avrcp_pos=-1; mb_pending=0 ;;
                *"uart send: "*)
                    a=${line##*send: }; a=${a%% *}; a=${a#"${a%%[!0]*}"}
                    case "$a" in ''|*[!0-9]*) a=0 ;; esac
                    tx_last=$a ;;
                *"uart recv: "*)
                    a=${line##*recv: }; a=${a%% *}; a=${a#"${a%%[!0]*}"}
                    case "$a" in ''|*[!0-9]*) a=0 ;; esac
                    rx_last=$a
                    if [ "$a" -ge "$BT_RX_STREAM" ]; then
                        rx_n=$((rx_n + 1)); rx_at=$now
                    else
                        rx_n=0
                        [ $((now - rx_at)) -gt 3 ] && { avrcp_media=0; avrcp_pos=-1; }
                    fi ;;
                *"a2dp 5s: "*)
                    a=${line##*5s: }; a=${a%% *}
                    case "$a" in ''|*[!0-9]*) a=0 ;; esac
                    if [ "$a" -ge "$BT_OUT_OK" ]; then
                        out_at=$now
                        if [ "$armed" = 1 ] && [ "$stall_at" != 0 ]; then
                            log "BT_A2DP_STALL_END dur=$((now - stall_at))s out=$a"
                            stall_at=0
                        fi
                    elif [ "$stall_at" != 0 ]; then
                        log "BT_A2DP_STALL out=$a byte/s"
                    fi
                    if [ "$armed" = 1 ] && [ "$stall_at" = 0 ] && [ "$a" -lt 165000 ] && [ $((now - player_start_at)) -ge 10 ] && [ $((now - rx_at)) -le 6 ]; then
                        log "BT_A2DP_DIP out=$a rx=$rx_last tx=$tx_last"
                        # Degraded ACL link (e.g. failed Master->Slave role switch / 3-slot 2-DH3
                        # fragmentation) sends ~2x smaller packets (uart send >= 850 byte/s instead
                        # of ~625 byte/s) and drops ~10% of audio continuously even at close range.
                        if [ "$tx_last" -ge 850 ] && [ "$rx_last" -ge "$BT_RX_STREAM" ]; then
                            dip_hi_tx=$((dip_hi_tx + 1))
                        else
                            dip_hi_tx=0
                        fi
                    elif [ "$a" -ge 165000 ]; then
                        dip_hi_tx=0
                    fi ;;
                # Music-only: com.carsyso.bluetooth (XQBluetooth) mutes Bluetooth music (AT#VA) when
                # the calls link drops and only unmutes for a phone it sees as connected (calls
                # link), so the phone's stream arrives but sdsdk816 drops it ("A2dp mute!!!!").
                *"a2dp_player_start(int, int, int): start succ"*)
                    want_unmute=1; player_start_at=$now
                    for _p in $(pidof sdsdk816 2>/dev/null); do
                        case " $bt_reniced_pid " in
                            *" $_p "*) ;;
                            *) "$BUSYBOX" renice -n -10 "$_p" 2>/dev/null || true; bt_reniced_pid="$bt_reniced_pid $_p" ;;
                        esac
                    done ;;
                *"A2dp mute!!!!"*) want_unmute=1 ;;
            esac
            [ "$armed" = 1 ] || continue
            # streaming: 3+ s at stream rate, the last within 3 s (a lower rate resets rx_n);
            # never during a call (MG4/5/6), whose SCO audio also crosses the UART, and not during
            # the phone's ~5 s silent A2DP tail right after an explicit AT#MB pause.
            stream=0
            case "$hfst" in 4|5|6) ;; *)
                [ "$rep" != 1 ] && [ "$rx_n" -ge 3 ] && [ $((now - rx_at)) -le 3 ] &&
                    [ $((now - pause_cmd_at)) -gt 6 ] && stream=1 ;;
            esac
            # Only report BT music PLAYING (n=4) when BT A2DP is actually streaming (or just
            # opened a2dp_player_start within 3s); ignore AVRCP-only PLAYING echoes while the phone
            # streams audio over AirPlay / AirPods / phone speaker (uart recv ~70 B/s), otherwise
            # MdMain.arbitrateMusic() sends AT#MB over Bluetooth and pauses the AirPlay playback!
            if [ "$rep" = 1 ]; then
                n=1
            elif [ "$stream" = 1 ] || { [ "$rep" = 4 ] && { [ $((now - rx_at)) -le 3 ] || [ $((now - player_start_at)) -le 3 ]; }; }; then
                n=4
            elif [ "$rep" = 4 ]; then
                n=3
            else
                n=$rep
            fi
            [ "$n" != "$mu" ] && { mu_prev=$mu; mu=$n; }
            # replayed history ends at the arm line: its last state is not a fresh change
            [ "$arming" = 1 ] && { mu_prev=$mu; arming=0; }
            if [ "$stream" = 1 ]; then
                [ "$stream_was" = 1 ] || out_at=$now   # sdsdk816 logs its rate every 5 s
                if [ "$stall_at" = 0 ] && [ $((now - out_at)) -ge 7 ]; then
                    stall_at=$now
                    log "BT_A2DP_STALL no audio out for $((now - out_at))s while the phone streams"
                    bt_stall_dump &
                fi
            elif [ "$stall_at" != 0 ]; then
                log "BT_A2DP_STALL_END dur=$((now - stall_at))s (stream stopped)"
                stall_at=0
            fi
            stream_was=$stream
            if [ "$hfst" != "$hf_pub" ]; then
                echo "$hfst" > "$HFP_STATE_FILE.tmp" 2>/dev/null && mv -f "$HFP_STATE_FILE.tmp" "$HFP_STATE_FILE"
                hf_pub=$hfst
            fi
            if [ "$mu" != "$mu_pub" ] || [ "$avrcp_media" != "$avrcp_pub" ]; then
                read _mu _mi < /proc/uptime
                [ "$mu" = 4 ] && [ -n "$mu_pub" ] && [ "$mu_pub" != 4 ] && mu_starts=$((mu_starts + 1))
                [ "$avrcp_media" = 1 ] && [ -n "$avrcp_pub" ] && [ "$avrcp_pub" != 1 ] && media_starts=$((media_starts + 1))
                echo "$mu $mu_prev $_mu $mu_starts $avrcp_media $media_starts" > "$MUSIC_STATE_FILE.tmp" 2>/dev/null && mv -f "$MUSIC_STATE_FILE.tmp" "$MUSIC_STATE_FILE"
                [ -n "$mu_pub" ] && log "BT_MUSIC ${mu_pub} -> $mu (reported=$rep streaming=$stream avrcp=$avrcp_media)"
                mu_pub=$mu
                avrcp_pub=$avrcp_media
            fi
            prev=$mode
            if [ $((now - checked)) -ge 2 ]; then
                checked=$now
                mode=$(bt_phone_mode)
                [ -n "$prev" ] && [ "$prev" != "$mode" ] && log "BT_PHONE_MODE $prev -> $mode"
            fi
            [ -n "$addr" ] || addr=$(goc_last_addr)
            if [ "$want_unmute" = 1 ] && [ "$mode" = "media" ] && [ "$hfst" != "3" ] && [ $((now - unmute_at)) -ge 4 ]; then
                unmute_at=$now
                goc_cmd VB
                if [ $((now - unmute_log)) -ge 60 ]; then
                    unmute_log=$now
                    log "BT_PHONE_MUSIC_UNMUTED (music-only; Bluetooth app had muted it)"
                fi
            fi
            if [ "$mode" = "media" ] && [ "$hfst" = "3" ]; then
                # at most 3 attempts per 10 min, in case a phone insists on reconnecting calls
                [ $((now - tries_since)) -gt 600 ] && { tries_since=$now; tries=0; }
                idx=$(goc_index "$addr")
                if [ "$tries" -lt 3 ] && [ -n "$idx" ]; then
                    tries=$((tries + 1))
                    log "BT_PHONE_MEDIA_ONLY addr=$addr idx=$idx try=$tries (dropping calls, reconnecting music)"
                    goc_cmd SE
                    sleep 3
                    goc_cmd "DC$idx"
                    hfst=1
                elif [ "$tries" = "3" ]; then
                    tries=4
                    log "BT_PHONE_MEDIA_ONLY_GAVE_UP addr=$addr (phone keeps reconnecting calls)"
                fi
            elif [ "$prev" = "media" ] && [ "$mode" = "all" ] && [ "$hfst" = "1" ] && [ -n "$addr" ]; then
                idx=$(goc_index "$addr")
                if [ "$av" = "1" ] && [ -n "$idx" ]; then
                    log "BT_PHONE_ALL addr=$addr idx=$idx (adding calls)"
                    goc_cmd "SC$idx"
                else
                    log "BT_PHONE_ALL addr=$addr (reconnecting calls + music)"
                    goc_cmd "CC$addr"
                fi
                tries=0
            fi
            # Auto-heal a degraded ACL link (3 consecutive 5s dips with fragmented uart send >= 850):
            # tear down and reconnect A2DP so the phone can negotiate a clean 5-slot (2-DH5) link.
            if [ "$dip_hi_tx" -ge 3 ] && [ "$heal_tries" -lt 2 ] && [ $((now - heal_at)) -ge 120 ] && [ -n "$addr" ]; then
                case "$hfst" in
                    4|5|6) ;;
                    *)
                        idx=$(goc_index "$addr")
                        if [ -n "$idx" ] || [ "$mode" != "media" ]; then
                            dip_hi_tx=0
                            heal_at=$now
                            heal_tries=$((heal_tries + 1))
                            log "BT_A2DP_DEGRADED_LINK try=$heal_tries rx=$rx_last tx=$tx_last (reconnecting A2DP)"
                            goc_cmd SE
                            sleep 2
                            if [ "$mode" = "media" ] && [ -n "$idx" ]; then
                                goc_cmd "DC$idx"
                            else
                                goc_cmd "CC$addr"
                            fi
                            ( sleep 4; goc_cmd VB; goc_cmd MS ) &
                        fi ;;
                esac
            fi
        done < "$fifo"
    ) &
    BTW_PID=$!
}

# Persist boot-time dwc3 EP0 control trace & kernel USB log at up=~45 s so x7_Log rotation
# never loses car-boot USB diagnostics; turns ftrace completely off afterward (0% overhead).
capture_boot_usb_trace() {
    read _cu _ci < /proc/uptime
    [ "${_cu%%.*}" -lt 60 ] || return 0
    (
        while read _cu _ci < /proc/uptime && [ "${_cu%%.*}" -lt 45 ]; do
            sleep 1
        done
        TR=/sys/kernel/debug/tracing
        if [ -d "$TR/events/dwc3" ]; then
            echo 0 > "$TR/tracing_on" 2>/dev/null
            for n in 3 2 1; do
                prev=$((n - 1))
                src="$LOGS/boot_usb_trace.log"
                [ "$prev" -gt 0 ] && src="$LOGS/boot_usb_trace.$prev.log"
                [ -f "$src" ] && mv "$src" "$LOGS/boot_usb_trace.$n.log" 2>/dev/null || true
            done
            {
                echo "=== boot_usb_trace saved_at=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null) up=$(uptime_s) udc=$(cat "$UDC_STATE" 2>/dev/null) vid=$(cat "$G/idVendor" 2>/dev/null) pid=$(cat "$G/idProduct" 2>/dev/null) serial=$(cat "$G/strings/0x409/serialnumber" 2>/dev/null) ==="
                cat "$TR/trace" 2>/dev/null
            } > "$LOGS/boot_usb_trace.log"
            chmod 600 "$LOGS/boot_usb_trace.log" 2>/dev/null || true
            for ev in dwc3/dwc3_ctrl_req dwc3/dwc3_ep0 dwc3/dwc3_gadget \
                      gadget/usb_gadget_connect gadget/usb_gadget_disconnect gadget/usb_ep_set_halt; do
                [ -e "$TR/events/$ev/enable" ] && echo 0 > "$TR/events/$ev/enable" 2>/dev/null
            done
            echo > "$TR/trace" 2>/dev/null
        fi
        for n in 3 2 1; do
            prev=$((n - 1))
            src="$LOGS/boot_usb_kmsg.log"
            [ "$prev" -gt 0 ] && src="$LOGS/boot_usb_kmsg.$prev.log"
            [ -f "$src" ] && mv "$src" "$LOGS/boot_usb_kmsg.$n.log" 2>/dev/null || true
        done
        {
            echo "=== boot_usb_kmsg saved_at=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null) up=$(uptime_s) ==="
            dmesg 2>/dev/null | grep -iE 'dwc3|gadget|mtp|accessory|40\.35|c0\.33|40\.34|usb|carlife-aoa' | grep -v 'avc: denied' | head -n 300
        } > "$LOGS/boot_usb_kmsg.log"
        chmod 600 "$LOGS/boot_usb_kmsg.log" 2>/dev/null || true
        log "BOOT_USB_TRACE_SAVED trace_bytes=$(stat -c %s "$LOGS/boot_usb_trace.log" 2>/dev/null || echo 0) kmsg_bytes=$(stat -c %s "$LOGS/boot_usb_kmsg.log" 2>/dev/null || echo 0)"
    ) &
}

start_guard
# Order matters for boot latency: claim USB -> native AOA watcher -> CarLife identity -> MdMain.
start_observer
init_usb_hw
log "=== CARLIFE DAEMON BOOT pid=$$ ==="
capture_boot_usb_trace
sync_bt_a2dp_priority_when_booted
start_bt_profile_watch

GEN=0
while true; do
    GEN=$((GEN + 1))
    log "=== CYCLE gen=$GEN ==="
    [ -n "$OBS_PID" ] && [ -d "/proc/$OBS_PID" ] || start_observer
    if ! wait_observer_ready; then
        stop_observer
        sleep 1
        continue
    fi

    publish_mtp
    [ -n "$MD_PID" ] && [ -d "/proc/$MD_PID" ] || start_md

    # Wait for AOA START from the CarLife head unit (ACCESSORY=START uevent or kernel log).
    # The USB identity stays up throughout: MdMain restarts never touch the gadget.
    got_aoa=0
    while true; do
        note_md_progress
        if [ -f "$RUN/aoa.marker" ]; then
            log "AOA_START_MATCHED $(cat "$RUN/aoa.marker" 2>/dev/null)"
            got_aoa=1
            break
        fi
        if [ ! -d "/proc/$OBS_PID" ]; then
            if [ -f "$RUN/aoa.marker" ]; then
                log "AOA_START_MATCHED_ON_EXIT $(cat "$RUN/aoa.marker" 2>/dev/null)"
                got_aoa=1
            else
                log "OBSERVER_EXITED_WITHOUT_MARKER"
            fi
            break
        fi
        if [ ! -d "/proc/$MD_PID" ]; then
            log "MD_DIED_IN_DISCOVERY pid=$MD_PID (restarting, USB identity kept)"
            start_md
        fi
        vid=$(cat "$G/idVendor" 2>/dev/null)
        if [ "$vid" != "$CARLIFE_VID" ]; then
            log "USB_IDENTITY_LOST idVendor=$vid (republishing)"
            publish_mtp
        fi
        sleep 0.1
    done

    if [ "$got_aoa" != "1" ]; then
        stop_observer
        clear_gadget
        sleep 1
        continue
    fi

    # MdMain must hold /dev/usb_accessory (command_ready) before the HU starts bulk I/O; the HU
    # waits ~5 s for the accessory re-enumeration, so wait for MdMain at most AOA_WAIT_MD_MS.
    waited=0
    while ! md_flag command_ready && [ "$waited" -lt "$AOA_WAIT_MD_MS" ]; do
        if [ ! -d "/proc/$MD_PID" ]; then
            log "MD_DIED_BEFORE_ACCESSORY pid=$MD_PID (restarting)"
            start_md
        fi
        sleep 0.05
        waited=$((waited + 50))
    done
    note_md_progress
    log "AOA_SWITCH md_command_ready=$(md_flag command_ready && echo true || echo false) md_media_ready=$(md_flag media_ready && echo true || echo false) waited_ms=$waited"
    switch_to_accessory
    # Stop the watchers only after switching: stop_pid needs >=0.25 s per process, and the HU
    # repeats the AOA handshake every ~0.7 s if the accessory has not appeared yet.
    stop_observer
    # Keep Bluetooth A2DP/HFP audio daemon (sdsdk816) at audio priority so app launches don't cause BT underruns.
    for sp in $(pidof sdsdk816 2>/dev/null); do
        renice -n -16 -p "$sp" 2>/dev/null || true
        for tid in /proc/"$sp"/task/*; do
            t="${tid##*/}"
            renice -n -16 -p "$t" 2>/dev/null || true
        done
    done

    # Monitor active accessory session for MD exit or physical USB detach
    detach_ticks=0
    while true; do
        note_md_progress
        if [ ! -d "/proc/$MD_PID" ]; then
            log "MD_SESSION_EXITED gen=$GEN"
            break
        fi
        st=$(cat "$UDC_STATE" 2>/dev/null || echo unknown)
        if [ "$st" = "configured" ] && [ "$BALL_STARTED" = "0" ]; then
            BALL_STARTED=1
            am startservice --user 0 -n com.sd.ball/.WindowService -a com.sd.intent.action.WindowService >/dev/null 2>&1 || true
        fi
        if [ "$st" = "not attached" ]; then
            detach_ticks=$((detach_ticks + 1))
            if [ "$detach_ticks" -ge 8 ]; then
                log "USB_PHYSICAL_DETACH gen=$GEN"
                break
            fi
        else
            detach_ticks=0
        fi
        sleep 0.25
    done

    stop_pid "$MD_PID"; MD_PID=""
    clear_gadget
    sleep 0.5
done
