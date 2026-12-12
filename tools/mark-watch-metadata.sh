#!/usr/bin/env bash
# Mark a bonded Bluetooth device as a watch, so that Android Telecom stops
# auto-routing call audio to it.
#
# Why this is needed:
#   CallAudioRouteController defaults a call to "the most recently active BT
#   route (except a watch)" and BluetoothRouteManager.isWatch() decides what a
#   watch is. It accepts two signals:
#     1. BluetoothClass == WEARABLE_WRIST_WATCH (0x0740). TicWatch Pro 5
#        advertises 0x1F00 (MISC) and the stack rewrites DevClass from the
#        remote device on every reconnect, so editing bt_config.conf is lost.
#     2. Metadata key METADATA_DEVICE_TYPE == "watch", stored in the
#        device_type column of the metadata table in
#        /data/user_de/0/com.android.bluetooth/databases/bluetooth_db
#
# Order matters: the Bluetooth process keeps its model in memory and writes it
# back over any database edit that happens while it is alive. So the script
# disables Bluetooth, kills the process, updates the row, then enables
# Bluetooth again.
#
# Requires: rooted phone (Magisk) and /system/bin/sqlite3 on the device.
#
# Usage:
#   tools/mark-watch-metadata.sh <BT_MAC> [--serial 192.168.2.22:37009]
#   tools/mark-watch-metadata.sh <BT_MAC> --serial ... --clear
#
# Re-run after re-pairing the watch or after a ROM update.
set -euo pipefail

ADBCMD=adb
MAC=""
CLEAR=0

usage() {
    sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
    exit 2
}

while [ $# -gt 0 ]; do
    case "$1" in
        --serial) ADBCMD="adb -s $2"; shift 2 ;;
        --clear) CLEAR=1; shift ;;
        -h|--help) usage ;;
        -*) echo "unknown option: $1" >&2; usage ;;
        *) MAC="$1"; shift ;;
    esac
done

[ -n "$MAC" ] || usage

MAC_UPPER=$(printf '%s' "$MAC" | tr 'a-f' 'A-F')
DB_PATH=/data/user_de/0/com.android.bluetooth/databases/bluetooth_db

if [ "$CLEAR" = 1 ]; then
    VALUE="NULL"
else
    # x'7761746368' is exactly the five bytes of "watch": a string literal in
    # sqlite3 would append a NUL byte and the comparison in isWatch() fails.
    VALUE="x'7761746368'"
fi

TMP_SCRIPT=$(mktemp)
trap 'rm -f "$TMP_SCRIPT"' EXIT

cat > "$TMP_SCRIPT" <<EOF
#!/system/bin/sh
DB=$DB_PATH
cmd bluetooth_manager disable
sleep 4
kill -9 \$(pidof com.android.bluetooth) 2>/dev/null
sleep 3
sqlite3 "\$DB" "UPDATE metadata SET device_type=$VALUE WHERE address='$MAC_UPPER';"
echo "database:"
sqlite3 "\$DB" "select address, typeof(device_type), hex(device_type) from metadata where address='$MAC_UPPER';"
cmd bluetooth_manager enable
sleep 10
echo "runtime:"
dumpsys bluetooth_manager | grep -o 'device_type=[^|]*' | sort | uniq -c
EOF

$ADBCMD push "$TMP_SCRIPT" /data/local/tmp/mark_watch.sh >/dev/null
$ADBCMD shell su -c 'sh /data/local/tmp/mark_watch.sh'
$ADBCMD shell rm -f /data/local/tmp/mark_watch.sh
