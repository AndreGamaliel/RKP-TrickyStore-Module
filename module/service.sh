#!/system/bin/sh
MODDIR="${0%/*}"
CONFIG_DIR="/data/adb/tricky_store"
LOG_FILE="$CONFIG_DIR/rkp.log"
KEYBOX="$CONFIG_DIR/keybox.xml"
RKP_TA="$MODDIR/bin/rkp_ta"
RKP_DEX="$MODDIR/rkp_provisioner.dex"
RENEW_INTERVAL=21600 # 6 hours

cd "$MODDIR" || exit 1
mkdir -p "$CONFIG_DIR"

log_msg() {
  # Rotate log if > 64KB
  if [ -f "$LOG_FILE" ]; then
    sz=$(wc -c < "$LOG_FILE" 2>/dev/null || echo 0)
    [ "$sz" -gt 65536 ] && tail -n 100 "$LOG_FILE" > "$LOG_FILE.tmp" && mv "$LOG_FILE.tmp" "$LOG_FILE"
  fi
  printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo boot)" "$1" >> "$LOG_FILE"
}

# 1. Start TrickyStoreOSS daemon supervisor
while true; do
  ./daemon "$MODDIR" || exit 1
  sleep 2
done &

# 2. Post-boot boot-state prop re-apply + RKP auto-provisioning loop (non-blocking)
(
  # Wait for Android boot completion
  tries=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$tries" -lt 120 ]; do
    sleep 2
    tries=$((tries + 1))
  done
  sleep 5

  # Re-apply boot-state props in case vendor init overrode them late
  if [ ! -f "$CONFIG_DIR/.no_prop_spoof" ] && [ -x "$MODDIR/post-fs-data.sh" ]; then
    sh "$MODDIR/post-fs-data.sh"
  fi

  # Skip RKP daemon on non-arm64 or if binary/dex missing
  if [ ! -x "$RKP_TA" ] || [ ! -f "$RKP_DEX" ]; then
    log_msg "RKP auto: rkp_ta or rkp_provisioner.dex missing, skipping auto-provisioning."
    exit 0
  fi

  # Clear stale TA-rejected marker from previous boot
  rm -f "$CONFIG_DIR/.rkp_ta_rejected"

  # Wait briefly for network route before first check (up to 60s)
  net_tries=0
  while [ "$net_tries" -lt 30 ]; do
    if ip route get 8.8.8.8 >/dev/null 2>&1 || ip -6 route get 2001:4860:4860::8888 >/dev/null 2>&1; then
      break
    fi
    sleep 2
    net_tries=$((net_tries + 1))
  done

  while true; do
    if [ ! -f "$CONFIG_DIR/.manual_keybox" ]; then
      out=$(/system/bin/app_process64 -Djava.class.path="$RKP_DEX" "$MODDIR" RkpProvisioner auto "$RKP_TA" "$KEYBOX" 2>&1)
      rc=$?
      log_msg "auto (rc=$rc): $out"
      if [ "$rc" -eq 10 ]; then
        touch "$CONFIG_DIR/.rkp_ta_rejected"
        log_msg "TA rejected CSR (rc=10); pausing auto-provisioning until next reboot."
        exit 0
      fi
    fi
    sleep "$RENEW_INTERVAL"
  done
) &
